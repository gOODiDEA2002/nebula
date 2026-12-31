package io.nebula.websocket.spring.cluster;

import io.nebula.messaging.redis.RedisMessageManager;
import io.nebula.websocket.core.WebSocketMessageService;
import io.nebula.websocket.core.cluster.ClusterMessageBroker;
import io.nebula.websocket.core.message.WebSocketMessage;
import io.nebula.websocket.spring.config.WebSocketAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class WebSocketClusterIntegrationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String prefix = "test:" + UUID.randomUUID() + ":";

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(WebSocketAutoConfiguration.class)
    static class Node {
        @Bean
        HandshakeInterceptor testSessionAttributes() {
            return new HandshakeInterceptor() {
                @Override
                public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                               WebSocketHandler handler, Map<String, Object> attributes) {
                    attributes.put("userId", request.getHeaders().getFirst("X-Test-User"));
                    if (request.getHeaders().containsHeader("X-Test-Subscribe")) {
                        attributes.put("subscribed_topics", List.of("t:1"));
                    }
                    return true;
                }

                @Override
                public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                           WebSocketHandler handler, Exception exception) {}
            };
        }
    }

    private ServletWebServerApplicationContext node(boolean clustered) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(Node.class)
                .web(WebApplicationType.SERVLET).registerShutdownHook(false)
                .run("--server.address=127.0.0.1", "--server.port=0",
                        "--spring.data.redis.host=127.0.0.1",
                        "--spring.data.redis.port=" + System.getenv("NEBULA_TEST_REDIS_PORT"),
                        "--nebula.messaging.redis.enabled=" + clustered,
                        "--nebula.messaging.redis.channel-prefix=" + prefix,
                        "--nebula.websocket.cluster.enabled=" + clustered,
                        "--nebula.websocket.cluster.channel-prefix=ws:");
    }

    @Test
    void twoNodesDeliverEachMessageOnceToOnlyTheSelectedConnections() throws Exception {
        try (var first = node(true); var second = node(true); var http = HttpClient.newHttpClient();
             var local = new Client(http, first, "u:1", true);
             var remote = new Client(http, second, "u:1", false);
             var another = new Client(http, second, "u:1", true);
             var other = new Client(http, second, "u:2", false)) {
            var service = first.getBean(WebSocketMessageService.class);
            var sender = first.getBean(RedisMessageManager.class);
            var receiver = second.getBean(RedisMessageManager.class);

            assertThat(service.sendToUser("u:2", message("remote"))).isZero();
            other.expect("remote");
            assertThat(service.sendToUser("u:1", message("user"))).isOne();
            local.expect("user");
            remote.expect("user");
            another.expect("user");
            assertThat(service.sendToTopic("t:1", message("topic"))).isOne();
            local.expect("topic");
            another.expect("topic");
            assertThat(service.broadcast(message("broadcast"))).isOne();
            for (var client : List.of(local, remote, another, other)) {
                client.expect("broadcast");
            }

            await().atMost(TIMEOUT).until(() -> receiver.getPubsubConsumer().getStats().getSuccessCount() == 4);
            assertThat(sender.getPubsubProducer().getStats().getSentCount()).isEqualTo(4);
            assertThat(receiver.getPubsubProducer().getStats().getSentCount()).isZero();
            var redis = first.getBean(StringRedisTemplate.class);
            redis.convertAndSend(prefix + "ws:broadcast", "invalid");
            sender.publish("other:broadcast", message("wrong-prefix"));
            await().atMost(TIMEOUT).until(() -> receiver.getPubsubConsumer().getStats().getFailedCount() == 1);

            var container = second.getBean("redisMessageListenerContainer", RedisMessageListenerContainer.class);
            container.stop();
            service.sendToUser("u:2", message("offline"));
            container.start();
            await().atMost(TIMEOUT).until(container::isListening);
            service.sendToUser("u:2", message("reconnected"));
            other.expect("reconnected");
            for (var client : List.of(local, remote, another, other)) {
                client.expectNoMore();
            }
        }
    }

    @Test
    void disabledClusterKeepsLocalDeliveryWithoutRedisBeans() throws Exception {
        try (var app = node(false); var http = HttpClient.newHttpClient();
             var client = new Client(http, app, "u:1", false)) {
            assertThat(app.getBeansOfType(RedisMessageManager.class)).isEmpty();
            assertThat(app.getBean(ClusterMessageBroker.class).isAvailable()).isFalse();
            assertThat(app.getBean(WebSocketMessageService.class).broadcast(message("local"))).isOne();
            client.expect("local");
            client.expectNoMore();
        }
    }

    private static WebSocketMessage<String> message(String id) {
        return WebSocketMessage.<String>builder().id(id).type("test")
                .headers(Map.of("trace", id)).payload("payload-" + id).build();
    }

    private static class Client implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder parts = new StringBuilder();
        private final WebSocket socket;

        Client(HttpClient http, ServletWebServerApplicationContext node, String user, boolean subscribe)
                throws Exception {
            var builder = http.newWebSocketBuilder().connectTimeout(TIMEOUT).header("X-Test-User", user);
            if (subscribe) {
                builder.header("X-Test-Subscribe", "true");
            }
            URI uri = URI.create("ws://127.0.0.1:" + node.getWebServer().getPort() + "/ws");
            socket = builder.buildAsync(uri, this).get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(next().getType()).isEqualTo("connected");
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            parts.append(data);
            if (last) {
                messages.add(parts.toString());
                parts.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        WebSocketMessage<?> next() throws Exception {
            String text = messages.poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(text).as("WebSocket frame").isNotNull();
            return JSON.readValue(text, WebSocketMessage.class);
        }

        void expect(String id) throws Exception {
            var message = next();
            assertThat(message.getId()).isEqualTo(id);
            assertThat(message.getPayload()).isEqualTo("payload-" + id);
            assertThat(message.getHeaders()).containsOnly(Map.entry("trace", id));
        }

        void expectNoMore() throws InterruptedException {
            assertThat(messages.poll(150, TimeUnit.MILLISECONDS)).isNull();
        }

        @Override
        public void close() {
            socket.abort();
        }
    }
}
