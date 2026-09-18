package io.nebula.examples.agent;

import com.sun.net.httpserver.HttpServer;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.CancellationSignal;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.core.model.*;
import io.nebula.examples.agent.port.*;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeepSeekHttpModelGatewayTest {
    @Test
    void sharedEncoderMetersUtf8EnvelopeAndMapsToolCallsAndUsage() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        byte[][] captured = new byte[1][];
        HttpServer server = server(exchange -> {
            requests.incrementAndGet(); captured[0] = exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, """
                    {"id":"r1","model":"deepseek-flash","choices":[{"finish_reason":"tool_calls","message":{"content":"","tool_calls":[{"id":"call-1","type":"function","function":{"name":"read_document","arguments":"{\\"path\\":\\"integration-guide.md\\"}"}}]}}],"usage":{"prompt_tokens":31,"completion_tokens":7,"total_tokens":38}}
                    """);
        });
        try {
            var encoder = new OpenAiCompatibleRequestEncoder("deepseek-flash");
            var request = request();
            var meter = new HttpModelInputMeter(encoder);
            assertThat(meter.tokenUpperBound(request)).isEqualTo(encoder.encode(request).length + 256L);
            assertThat(encoder.encode(request).length).isGreaterThan(ProtocolJson.write(Map.of("x", "中文")).length());
            var response = send(gateway(server, Duration.ofSeconds(2), encoder), request, meter.tokenUpperBound(request));
            assertThat(requests).hasValue(1);
            assertThat(response.getToolCalls()).singleElement().satisfies(call -> {
                assertThat(call.getId()).isEqualTo("call-1"); assertThat(call.getName()).isEqualTo("read_document");
            });
            assertThat(response.getUsage().getTotalTokens()).isEqualTo(38);
            Map<String, Object> body = ProtocolJson.readObject(new String(captured[0], StandardCharsets.UTF_8));
            assertThat(body).containsEntry("model", "deepseek-flash").containsEntry("stream", false);
            assertThat(body.get("thinking")).isEqualTo(Map.of("type", "disabled"));
            assertThat(body).doesNotContainKey("response_format");
            var finalRequest = ChatRequest.builder().messages(List.of(ChatMessage.user("返回 JSON 终稿")))
                    .maxTokens(256).build();
            assertThat(ProtocolJson.readObject(new String(encoder.encode(finalRequest), StandardCharsets.UTF_8)))
                    .containsEntry("response_format", Map.of("type", "json_object"))
                    .doesNotContainKey("tools");
            assertThat(String.valueOf(body.get("messages"))).contains("tool_call_id", "中文", "read_document");
        } finally { server.stop(0); }
    }

    @Test
    void unauthorizedInvalidJsonAndTimeoutEachSendExactlyOnceWithoutRetry() throws Exception {
        assertFailure(401, "{}", Duration.ofSeconds(1), "MODEL_HTTP_401");
        assertFailure(200, "not-json", Duration.ofSeconds(1), "MODEL_RESPONSE_INVALID");
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            try { Thread.sleep(200); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            respond(exchange, 200, "{}");
        });
        try {
            var encoder = new OpenAiCompatibleRequestEncoder("deepseek-flash");
            assertThatThrownBy(() -> send(gateway(server, Duration.ofMillis(30), encoder), request(), 100_000))
                    .isInstanceOf(java.net.http.HttpTimeoutException.class);
            assertThat(requests).hasValue(1);
        } finally { server.stop(0); }
    }

    private static void assertFailure(int status, String body, Duration timeout, String message) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> { requests.incrementAndGet(); respond(exchange, status, body); });
        try {
            var encoder = new OpenAiCompatibleRequestEncoder("deepseek-flash");
            assertThatThrownBy(() -> send(gateway(server, timeout, encoder), request(), 100_000)).hasMessage(message);
            assertThat(requests).hasValue(1);
        } finally { server.stop(0); }
    }

    private static ChatRequest request() {
        var call = new ToolCall("prior-call", "read_document", "{\"path\":\"integration-guide.md\",\"note\":\"中文\"}");
        return ChatRequest.builder().model("deepseek-flash").maxTokens(256).messages(List.of(
                ChatMessage.system("只使用工具证据"), ChatMessage.user("查询中文资料"),
                ChatMessage.assistantToolCalls("", List.of(call)), ChatMessage.toolResponse("prior-call", "read_document", "{\"content\":\"中文\"}")))
                .tools(List.of(new ToolDefinition("read_document", "读取文档", Map.of("type", "object"))))
                .toolChoice("auto").build();
    }

    private static DeepSeekHttpModelGateway gateway(HttpServer server, Duration timeout, OpenAiCompatibleRequestEncoder encoder) {
        return new DeepSeekHttpModelGateway(HttpClient.newHttpClient(), URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions"),
                "test-key", timeout, encoder);
    }

    private static ChatResponse send(DeepSeekHttpModelGateway gateway, ChatRequest request, long upper) throws Exception {
        var identity = new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope", Set.of(), Set.of());
        var budget = new ExecutionBudget(new ExecutionBudget.Limits(4, 4, 4, 500_000, 200_000),
                new ExecutionBudget.Deadlines(5_000, 7_000, 10_000, 1), new AtomicLong()::get);
        try (var root = new AgentExecutionContext(identity, budget, new CancellationSignal(), Clock.systemUTC(), "trace");
             var permit = budget.model(ExecutionBudget.Purpose.EXECUTION, upper);
             var child = root.forModel(permit, new CancellationSignal())) {
            return gateway.nextTurn(request, child);
        }
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", handler); server.start(); return server;
    }
    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes); exchange.close();
    }
}
