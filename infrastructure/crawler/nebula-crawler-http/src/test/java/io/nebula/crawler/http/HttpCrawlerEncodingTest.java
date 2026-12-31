package io.nebula.crawler.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.nebula.crawler.core.CrawlerRequest;
import io.nebula.crawler.core.CrawlerResponse;
import io.nebula.crawler.core.HttpMethod;
import io.nebula.crawler.http.config.HttpCrawlerProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class HttpCrawlerEncodingTest {
    private final AtomicReference<String> acceptEncoding = new AtomicReference<>();
    private HttpServer server;
    private HttpCrawlerEngine engine;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::reply);
        server.start();
        var config = new HttpCrawlerProperties();
        config.setDefaultQps(1000);
        engine = new HttpCrawlerEngine(config, null);
    }

    @AfterEach
    void stop() {
        engine.shutdown();
        server.stop(0);
    }

    @Test
    void transparentGzipAndExplicitCompressionDecodeExactlyOnce() {
        var plain = engine.crawl(request("plain"));
        assertThat(plain.getContent()).isEqualTo("Hello Nebula");
        var gzip = engine.crawl(request("gzip"));
        assertThat(gzip.getContent()).isEqualTo(plain.getContent());
        assertThat(acceptEncoding).hasValue("gzip");
        for (String encoding : List.of("gzip", "deflate")) {
            var response = engine.crawl(request(encoding).addHeader("Accept-Encoding", "gzip, deflate"));
            assertThat(acceptEncoding).hasValue("gzip, deflate");
            assertThat(response.isSuccess()).isTrue();
            assertThat(response.getContent()).isEqualTo(plain.getContent());
            assertThat(response.getHeaders().keySet()).noneMatch(k ->
                    k.equalsIgnoreCase("Content-Encoding") || k.equalsIgnoreCase("Content-Length"));
        }
        assertThat(engine.crawl(request("latin").addHeader("Accept-Encoding", "gzip")).getContent())
                .isEqualTo("café");
        assertThat(engine.crawl(request("bom").addHeader("Accept-Encoding", "gzip")).getContent())
                .isEqualTo("中文");
        assertThat(engine.crawl(request("redirect")).getContent()).isEqualTo("Hello Nebula");
    }

    @Test
    void emptyResponsesAndIdentityDoNotRequireInflation() {
        var identity = engine.crawl(request("plain").addHeader("Accept-Encoding", "identity"));
        assertThat(identity.getContent()).isEqualTo("Hello Nebula");
        assertThat(acceptEncoding).hasValue("identity");
        var head = request("gzip");
        head.setMethod(HttpMethod.HEAD);
        for (var req : List.of(head, request("empty"), request("no-content"), request("chunked-empty"),
                request("chunked-empty").addHeader("Accept-Encoding", "gzip"))) {
            var response = engine.crawl(req);
            assertThat(response.isSuccess()).isTrue();
            assertThat(response.getContent()).isEmpty();
        }
    }

    @Test
    void unsupportedOrBrokenContentCannotSucceedEvenWithHttp200() {
        for (String path : List.of("unknown", "multi", "split", "corrupt", "short", "chunked-short", "broken-deflate")) {
            var response = engine.crawl(request(path));
            assertThat(response.isSuccess()).as(path).isFalse();
            assertThat(response.getContent()).isNull();
            assertThat(response.getException()).isNotNull();
        }
        var partial = request("short").addHeader("Range", "bytes=0-9");
        assertThat(engine.crawlAsync(partial).join().isSuccess()).isFalse();
        assertThat(engine.crawlBatch(List.of(request("gzip"), request("unknown"))))
                .extracting(CrawlerResponse::isSuccess).containsExactly(true, false);
    }

    @Test
    void concatenatedStreamsMustBeCompleteAndDictionariesAreNotImplicit() {
        for (boolean explicit : List.of(false, true)) {
            for (String path : List.of("double", "second-header", "second-short", "bad-crc", "dict",
                    "deflate-extra", "gzip-extra")) {
                var req = request(path);
                if (explicit) req.addHeader("Accept-Encoding", "gzip, deflate");
                var result = engine.crawl(req);
                if (path.equals("double")) {
                    assertThat(result.getContent()).isEqualTo("Hello NebulaHello Nebula");
                } else {
                    assertThat(result.isSuccess()).as(path).isFalse();
                    assertThat(result.getContent()).isNull();
                }
            }
        }
    }

    private CrawlerRequest request(String path) {
        return CrawlerRequest.builder().url("http://127.0.0.1:" + server.getAddress().getPort() + "/" + path)
                .retryCount(0).build();
    }

    private void reply(HttpExchange exchange) throws IOException {
        try (exchange) {
            var req = exchange.getRequestHeaders();
            acceptEncoding.set(req.getFirst("Accept-Encoding"));
            String path = exchange.getRequestURI().getPath().substring(1);
            var headers = exchange.getResponseHeaders();
            if ("redirect".equals(path)) {
                headers.set("Location", "/gzip");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            headers.set("Content-Type", "text/plain; charset=" + ("latin".equals(path) ? "ISO-8859-1" : "UTF-8"));
            byte[] payload = switch (path) {
                case "latin" -> "café".getBytes(StandardCharsets.ISO_8859_1);
                case "bom" -> "中文".getBytes(StandardCharsets.UTF_16);
                default -> "Hello Nebula".getBytes(StandardCharsets.UTF_8);
            };
            if (!path.equals("plain")) {
                String encoding = switch (path) {
                    case "unknown" -> "br";
                    case "multi" -> "gzip, deflate";
                    case "deflate", "broken-deflate", "dict", "deflate-extra" -> "deflate";
                    default -> "gzip";
                };
                if ("split".equals(path)) {
                    headers.add("Content-Encoding", "br");
                }
                headers.add("Content-Encoding", encoding);
                if ("HEAD".equals(exchange.getRequestMethod()) || path.equals("empty") || path.equals("no-content")) {
                    exchange.sendResponseHeaders(path.equals("no-content") ? 204 : 200, -1);
                    return;
                }
                if (path.equals("chunked-empty")) {
                    exchange.sendResponseHeaders(200, 0);
                    return;
                }
                var bytes = new ByteArrayOutputStream();
                try (var compressed = encoding.equals("deflate")
                        ? new DeflaterOutputStream(bytes) : new GZIPOutputStream(bytes)) {
                    compressed.write(payload);
                }
                if (!path.equals("corrupt")) {
                    payload = bytes.toByteArray();
                }
                if (path.startsWith("second-") || path.equals("double")) {
                    int n = path.equals("second-header") ? 7 : path.equals("second-short") ? payload.length - 2 : payload.length;
                    bytes.write(payload, 0, n);
                    payload = bytes.toByteArray();
                } else if (path.equals("dict")) {
                    var compressor = new java.util.zip.Deflater();
                    compressor.setDictionary(payload);
                    bytes.reset();
                    try (var out = new DeflaterOutputStream(bytes, compressor)) {
                        out.write(payload);
                    } finally {
                        compressor.end();
                    }
                    payload = bytes.toByteArray();
                } else if (path.equals("bad-crc")) {
                    payload[payload.length - 8] ^= 1;
                } else if (path.endsWith("-extra")) {
                    bytes.write(42);
                    payload = bytes.toByteArray();
                }
                if (path.equals("short") || path.equals("chunked-short") || path.equals("broken-deflate")) {
                    payload = Arrays.copyOf(payload, 10);
                }
            }
            exchange.sendResponseHeaders(req.containsKey("Range") ? 206 : 200,
                    path.equals("chunked-short") ? 0 : payload.length);
            exchange.getResponseBody().write(payload);
        }
    }
}
