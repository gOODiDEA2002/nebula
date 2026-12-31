package io.nebula.web.filter;

import io.nebula.web.autoconfigure.WebProperties;
import io.nebula.web.cache.DefaultCacheKeyGenerator;
import io.nebula.web.cache.MemoryResponseCache;
import io.nebula.web.cache.ResponseCacheable;
import io.nebula.web.interceptor.PerformanceMonitorInterceptor;
import io.nebula.web.interceptor.ResponseCacheInterceptor;
import io.nebula.web.performance.DefaultPerformanceMonitor;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ForwardedHeaderFilter;
import org.springframework.web.method.HandlerMethod;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class ResponseIsolationTest {
    private final DefaultCacheKeyGenerator keys = new DefaultCacheKeyGenerator("test:");
    private final WebProperties.Cache config = new WebProperties.Cache();
    private final DefaultPerformanceMonitor metrics = new DefaultPerformanceMonitor(1000, 64);
    private final AtomicInteger calls = new AtomicInteger();
    private String base;

    @Test
    void preservesQueryAndHeaderBoundaries() {
        var a = new MockHttpServletRequest("GET", "/");
        var b = new MockHttpServletRequest("GET", "/");
        a.addParameter("中&文", "=", "");
        b.addParameter("中&文", "", "=");
        assertThat(keys.generateKey(a)).isNotEqualTo(keys.generateKey(b));
        b.setParameter("中&文", new String[]{"=", ""});
        a.addHeader("Accept", "text/plain");
        b.addHeader("ACCEPT", "text/plain");
        assertThat(keys.generateKey(a)).isEqualTo(keys.generateKey(b));
        a.addHeader("Accept", "text/xml");
        assertThat(keys.generateKey(a)).isNotEqualTo(keys.generateKey(b));
        b.addHeader("Accept", "text/xml");
        b.addParameter("empty", "");
        assertThat(keys.generateKey(a)).isNotEqualTo(keys.generateKey(b));
        a.addParameter("empty", "");
        assertThat(keys.generateKey(a)).startsWith("test:v3:").isEqualTo(keys.generateKey(b));
    }

    @Test
    void effectiveOriginIncludesSchemeAndPortButNotRawForwardingHeaders() throws Exception {
        var request = new MockHttpServletRequest("GET", "/");
        request.setServerName("Api.Example");
        String plain = keys.generateKey(request);
        request.setServerName("api.example");
        request.setScheme("HTTP");
        assertThat(keys.generateKey(request)).isEqualTo(plain);
        request.setScheme("https");
        assertThat(keys.generateKey(request)).isNotEqualTo(plain);
        request.setScheme("http");
        request.setServerPort(8080);
        assertThat(keys.generateKey(request)).isNotEqualTo(plain);
        request.setServerPort(80);
        request.addHeader("Forwarded", "proto=https;host=other.example:8443");
        assertThat(keys.generateKey(request)).isEqualTo(plain);
        new ForwardedHeaderFilter().doFilter(request, new MockHttpServletResponse(), (wrapped, response) -> {
            var external = new MockHttpServletRequest("GET", "/");
            external.setScheme("https");
            external.setServerName("other.example");
            external.setServerPort(8443);
            assertThat(keys.generateKey((HttpServletRequest) wrapped))
                    .isEqualTo(keys.generateKey(external)).isNotEqualTo(plain);
        });
        request.setServerPort(0);
        assertThat(keys.generateKey(request)).isNull();
        request.setServerPort(80);
        request.setServerName(" ");
        assertThat(keys.generateKey(request)).isNull();
    }

    private String raw(String host, String path) throws IOException {
        try (var socket = new Socket("127.0.0.1", URI.create(base).getPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("GET /app/" + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nConnection: close\r\n\r\n").getBytes(UTF_8));
            return new String(socket.getInputStream().readAllBytes(), UTF_8);
        }
    }

    @Test
    void tomcatSeparatesHosts(@TempDir Path dir) throws Exception {
        serve(dir, () -> {
            for (String host : List.of("a.local", "b.local")) {
                assertThat(raw(host, "authority")).contains("X-Cache: MISS").endsWith(host);
            }
            for (String host : List.of("a.local", "b.local")) {
                assertThat(raw(host, "authority")).contains("X-Cache: HIT").endsWith(host);
            }
            assertThat(calls).hasValue(2);
        });
    }

    @Test
    void tomcatRespectsResponseFreshness(@TempDir Path dir) throws Exception {
        serve(dir, () -> {
            for (String path : List.of("stale", "shared-stale")) {
                assertThat(raw("a.local", path)).contains("X-Cache: MISS");
                assertThat(raw("a.local", path)).contains("X-Cache: MISS");
            }
            assertThat(raw("a.local", "fresh")).contains("X-Cache: MISS");
            String hit = raw("a.local", "fresh");
            assertThat(hit).contains("X-Cache: HIT");
            String age = hit.lines().filter(line -> line.startsWith("Age: ")).findFirst().orElseThrow();
            assertThat(Long.parseLong(age.substring(5))).isGreaterThanOrEqualTo(7);
            assertThat(calls).hasValue(5);
        });
    }

    @ResponseCacheable
    public void endpoint() {}

    private record Reply(int status, String body, String tag, String cache) {}

    private Reply request(String path, String... condition) throws IOException {
        var c = (HttpURLConnection) URI.create(base + path).toURL().openConnection(Proxy.NO_PROXY);
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        if (condition.length == 2) {
            c.setRequestProperty(condition[0], condition[1]);
        }
        try {
            int status = c.getResponseCode();
            var input = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = input == null ? "" : new String(input.readAllBytes(), UTF_8);
            return new Reply(status, body, c.getHeaderField("ETag"), c.getHeaderField("X-Cache"));
        } finally {
            c.disconnect();
        }
    }

    @Test
    void distinctQueriesCannotShareResponses(@TempDir Path dir) throws Exception {
        serve(dir, () -> {
            String first = "/list?q=abc%26sort%3Dasc";
            String other = "/list?q=abc&sort=asc";
            assertThat(request(first).cache()).isEqualTo("MISS");
            assertThat(request(other)).isEqualTo(new Reply(200, "abc|asc", "\"v1\"", "MISS"));
            assertThat(request(first)).isEqualTo(new Reply(200, "abc&sort=asc|null", "\"v1\"", "HIT"));
            assertThat(request("/list?sort=asc&q=abc").cache()).isEqualTo("HIT");
        });
    }

    @Test
    void conditionalRequestsAlwaysReachOrigin(@TempDir Path dir) throws Exception {
        serve(dir, () -> {
            int i = 0;
            for (String name : List.of("If-Match", "If-Modified-Since", "If-Unmodified-Since",
                    "If-Range", "If-None-Match", "If-None-Match")) {
                String path = "/list?q=" + ++i;
                String value = i == 6 || i == 1 ? "\"v2\"" : "\"v1\"";
                config.setEnabled(false);
                var origin = request(path, name, value);
                assertThat(origin.status()).isEqualTo(i == 1 ? 412 : i == 5 ? 304 : 200);
                config.setEnabled(true);
                assertThat(request(path, name, value)).isEqualTo(origin);
                assertThat(request(path).cache()).isEqualTo("MISS");
                assertThat(request(path, name, value)).isEqualTo(origin);
                assertThat(request(path).cache()).isEqualTo("HIT");
            }
        });
    }

    @Test
    void ignoresOnlyOneNonEmptySegment(@TempDir Path dir) throws Exception {
        serve(dir, () -> {
            for (String path : List.of("/files/a", "/exact", "/tree", "/tree/a/b")) {
                assertThat(request(path).status()).isEqualTo(200);
            }
            assertThat(metrics.getMetrics().getTotalRequests()).isZero();
            for (String path : List.of("/files", "/files/", "/filesXYZ", "/files/a/", "/files/a/b", "/exact/x")) {
                assertThat(request(path).status()).isEqualTo(200);
            }
            assertThat(metrics.getMetrics().getTotalRequests()).isEqualTo(6);
        });
    }

    @Test
    void rootWildcardStillRequiresOneSegment() {
        var monitor = new PerformanceMonitorInterceptor(metrics, new String[]{"/*"});
        for (String path : List.of("/", "/one", "/one/two")) {
            var req = new MockHttpServletRequest("GET", path);
            var res = new org.springframework.mock.web.MockHttpServletResponse();
            monitor.preHandle(req, res, this);
            monitor.afterCompletion(req, res, this, null);
        }
        assertThat(metrics.getMetrics().getTotalRequests()).isEqualTo(2);
    }

    @FunctionalInterface
    private interface Checks { void run() throws IOException; }

    private void serve(Path dir, Checks checks) throws Exception {
        var tomcat = new Tomcat();
        tomcat.setBaseDir(dir.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        var context = tomcat.addContext("/app", dir.toString());
        config.setEnabled(true);
        var store = new MemoryResponseCache(20);
        var cache = new ResponseCacheInterceptor(store, keys, config);
        var monitor = new PerformanceMonitorInterceptor(metrics, new String[]{"/files/*", "/exact", "/tree/**"});
        var handler = new HandlerMethod(this, getClass().getMethod("endpoint"));
        var filter = new FilterDef();
        filter.setFilter(new ResponseCacheFilter(config));
        filter.setFilterName("cache");
        context.addFilterDef(filter);
        var mapping = new FilterMap();
        mapping.setFilterName("cache");
        mapping.addURLPattern("/*");
        context.addFilterMap(mapping);
        Tomcat.addServlet(context, "origin", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
                monitor.preHandle(req, res, handler);
                try {
                    if (cache.preHandle(req, res, handler)) {
                        calls.incrementAndGet();
                        res.setHeader("ETag", "\"v1\"");
                        if ("\"v2\"".equals(req.getHeader("If-Match"))) {
                            res.setStatus(412);
                        } else if ("\"v1\"".equals(req.getHeader("If-None-Match"))) {
                            res.setStatus(304);
                        } else {
                            switch (req.getServletPath()) {
                                case "/stale" -> res.setHeader("Cache-Control", "max-age=0, must-revalidate");
                                case "/shared-stale" -> res.setHeader("Cache-Control", "max-age=60, s-maxage=0");
                                case "/fresh" -> {
                                    res.setHeader("Cache-Control", "max-age=60");
                                    res.setHeader("Age", "7");
                                }
                            }
                            if ("/authority".equals(req.getServletPath())) {
                                res.setContentLength(req.getServerName().length());
                                res.getWriter().write(req.getServerName());
                            } else {
                                res.getWriter().write(req.getParameter("q") + "|" + req.getParameter("sort"));
                            }
                        }
                        cache.afterCompletion(req, res, handler, null);
                    }
                } catch (Exception e) {
                    throw new IOException(e);
                } finally {
                    monitor.afterCompletion(req, res, handler, null);
                }
            }
        });
        context.addServletMappingDecoded("/", "origin");
        try {
            tomcat.start();
            base = "http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "/app";
            checks.run();
        } finally {
            store.shutdown();
            try {
                tomcat.stop();
            } finally {
                tomcat.destroy();
            }
        }
    }
}
