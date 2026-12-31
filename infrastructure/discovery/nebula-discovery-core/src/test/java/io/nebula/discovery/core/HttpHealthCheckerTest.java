package io.nebula.discovery.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(12)
class HttpHealthCheckerTest {
    private HttpServer server;
    private ServiceInstance node;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                String path = exchange.getRequestURI().getPath();
                entered.countDown();
                if (path.equals("/wait")) finish.await(5, TimeUnit.SECONDS);
                if (path.equals("/302")) exchange.getResponseHeaders().set("Location", "/health");
                int code = path.matches("/[0-9]+") ? Integer.parseInt(path.substring(1)) : 200;
                exchange.sendResponseHeaders(code, path.equals("/body") ? 0 : -1);
                if (path.equals("/body")) {
                    exchange.getResponseBody().write(1);
                    exchange.getResponseBody().flush();
                    finish.await(5, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        node = ServiceInstance.builder().ip("127.0.0.1").port(server.getAddress().getPort()).build();
    }

    @AfterEach
    void stop() {
        finish.countDown();
        server.stop(0);
    }

    @Test
    void usesStatusForSyncAndAsyncAndDoesNotFollowRedirects() throws Exception {
        var defaults = new HttpHealthChecker(null, 0);
        assertThat(defaults.getTimeout()).isEqualTo(5000);
        assertThat(defaults.check(node).isHealthy()).isTrue();
        for (int status : new int[]{204, 302, 503}) {
            var checker = new HttpHealthChecker("/" + status + "?check=1", 2000);
            var result = checker.checkAsync(node).get(4, TimeUnit.SECONDS);
            assertThat(result.isHealthy()).isEqualTo(status == 204);
            assertThat(result.getMessage()).contains(String.valueOf(status));
            assertThat(result.getResponseTime()).isNotNegative();
            assertThat(result.getException()).isNull();
        }
        assertThat(requests).containsExactly("GET /health", "GET /204?check=1", "GET /302?check=1", "GET /503?check=1");
    }

    @Test
    void returnsAfterHeadersWithoutWaitingForBody() throws Exception {
        var result = new HttpHealthChecker("/body", 3000).checkAsync(node).get(2, TimeUnit.SECONDS);
        assertThat(result.isHealthy()).isTrue();
        assertThat(requests).containsExactly("GET /body");
    }

    @Test
    void timesOutBeforeHeadersAndRetainsCause() {
        var result = new HttpHealthChecker("/wait", 250).check(node);
        assertThat(result.isHealthy()).isFalse();
        assertThat(result.getException()).isInstanceOf(HttpTimeoutException.class);
    }

    @Test
    void retainsConnectionFailures() {
        server.stop(0);
        var result = new HttpHealthChecker("/health", 2000).check(node);
        assertThat(result.isHealthy()).isFalse();
        assertThat(result.getException()).isInstanceOf(ConnectException.class);
    }

    @Test
    void interruptedRequestRestoresThreadFlag() throws Exception {
        AtomicBoolean interrupted = new AtomicBoolean();
        var result = new AtomicReference<HealthCheckResult>();
        Thread worker = Thread.ofPlatform().daemon().start(() -> {
            result.set(new HttpHealthChecker("/wait", 3000).check(node));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        worker.interrupt();
        worker.join(2000);
        assertThat(interrupted).isTrue();
        assertThat(result.get().getException()).isInstanceOf(InterruptedException.class);
        assertThat(result.get().isHealthy()).isFalse();
    }

    @Test
    void rejectsInvalidTargetsWithoutAnHttpRequest() {
        for (String path : List.of("//127.0.0.1", "http://localhost", "/check#anchor", "relative")) {
            assertThat(new HttpHealthChecker(path, 500).check(node).isHealthy()).isFalse();
        }
        var checker = new HttpHealthChecker(null, 500);
        node.setProtocol("tcp");
        assertThat(checker.check(node).isHealthy()).isFalse();
        node.setProtocol("https");
        node.setPort(65536);
        assertThat(checker.check(node).isHealthy()).isFalse();
        assertThat(requests).isEmpty();
    }
}
