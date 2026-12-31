package io.nebula.web.interceptor;

import io.nebula.web.autoconfigure.WebProperties;
import io.nebula.web.cache.CacheKeyGenerator;
import io.nebula.web.cache.CachedResponse;
import io.nebula.web.cache.DefaultCacheKeyGenerator;
import io.nebula.web.cache.MemoryResponseCache;
import io.nebula.web.cache.ResponseCacheable;
import io.nebula.web.filter.ResponseCacheFilter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class ResponseFreshnessTest {
    private static final long NOW = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();

    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void prefersSharedLifetimeAndSubtractsAgeAndResponseDelayBeforeRoundingDown() {
        response.setHeader("Cache-Control", "s-MaXaGe=\"30\", max-age=0, must-revalidate");
        response.setDateHeader("Expires", NOW - 10_000);
        response.setHeader("Age", "7");
        assertThat(ResponseFreshness.calculate(response, 40, NOW - 1234, NOW))
                .isEqualTo(new ResponseFreshness(21, 8234));
        response.setDateHeader("Date", NOW - 10_000);
        assertThat(ResponseFreshness.calculate(response, 40, NOW - 1234, NOW))
                .isEqualTo(new ResponseFreshness(20, 10_000));
        assertThat(ResponseFreshness.calculate(response, 8, NOW, NOW))
                .isEqualTo(new ResponseFreshness(8, 10_000));
        response.setHeader("Cache-Control", "max-age=10, proxy-revalidate");
        assertThat(ResponseFreshness.calculate(response, 40, NOW, NOW)).isNull();
    }

    @Test
    void defaultTtlAndExpiresApplyInAbsenceOfMaxAge() {
        response.setHeader("Cache-Control", "x-private=1, ext=\"a,no-cache,b\", public");
        assertThat(ResponseFreshness.calculate(response, 10, NOW, NOW)).isEqualTo(new ResponseFreshness(10, 0));
        response.setDateHeader("Expires", NOW + 9000);
        assertThat(ResponseFreshness.calculate(response, 10, NOW, NOW)).isEqualTo(new ResponseFreshness(9, 0));
        response.setDateHeader("Date", NOW - 2000);
        response.setHeader("Age", "6");
        assertThat(ResponseFreshness.calculate(response, 10, NOW, NOW)).isEqualTo(new ResponseFreshness(5, 6000));
        response.setHeader("Expires", "0");
        assertThat(ResponseFreshness.calculate(response, 10, NOW, NOW)).isNull();
        response.setHeader("Cache-Control", "max-age=7");
        assertThat(ResponseFreshness.calculate(response, 10, NOW - 1, NOW)).isNull();
        assertThat(ResponseFreshness.calculate(response, 10, NOW, NOW)).isEqualTo(new ResponseFreshness(1, 6000));
        response.setHeader("Date", "invalid");
        assertThat(ResponseFreshness.calculate(response, 10, NOW, NOW)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-cache=\"A, B\"", "private", "No-Store", "max-age", "s-maxage=-1", "max-age=+2",
            "max-age=1, MAX-AGE=3", "s-maxage=1, s-maxage=2", "max-age=abc", "max-age=9223372036854775807",
            "s-maxage=9999999999999999999999", "ext=\"unterminated, no-cache"})
    void unsafeOrAmbiguousResponseDirectivesPreventStorage(String directive) {
        response.setHeader("Cache-Control", directive);
        assertThat(ResponseFreshness.calculate(response, 60, NOW, NOW)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-1", "abc", "2.2", "9223372036854775", "9223372036854775807"})
    void invalidAgePreventsStorage(String age) {
        response.setHeader("Age", age);
        assertThat(ResponseFreshness.calculate(response, 60, NOW, NOW)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-age=0", "Max-Age=50", "min-fresh=10", "max-stale", "no-cache", "must-revalidate"})
    void constrainedRequestsBypassCache(String directive) {
        var request = new MockHttpServletRequest("GET", "/");
        request.addHeader("Cache-Control", "x-no-cache, ext=\"a,private,b\"");
        assertThat(ResponseFreshness.bypass(request)).isFalse();
        request.addHeader("Cache-Control", directive);
        assertThat(ResponseFreshness.bypass(request)).isTrue();
    }

    @ResponseCacheable
    public void endpoint() {}

    @Test
    void replayAgeIncludesOriginDelayAndResidenceWithoutChangingStoredAge() throws Exception {
        var time = new AtomicLong(NOW);
        var cache = new MemoryResponseCache(10);
        var config = new WebProperties.Cache();
        config.setEnabled(true);
        var interceptor = new ResponseCacheInterceptor(cache, new DefaultCacheKeyGenerator("test:"), config, time::get);
        var handler = new HandlerMethod(this, getClass().getMethod("endpoint"));
        try {
            var request = new MockHttpServletRequest("GET", "/");
            new ResponseCacheFilter(config).doFilter(request, response, (req, res) -> {
                var client = (HttpServletResponse) res;
                try {
                    assertThat(interceptor.preHandle(request, client, handler)).isTrue();
                    client.setHeader("Age", "2");
                    client.setHeader("Cache-Control", "max-age=60");
                    client.getOutputStream().write(42);
                    time.addAndGet(750);
                    interceptor.afterCompletion(request, client, handler, null);
                } catch (Exception failure) {
                    throw new ServletException(failure);
                }
            });
            for (int i = 0; i < 2; i++) {
                time.set(NOW + 1000 + i * 1000L);
                var replay = new MockHttpServletResponse();
                assertThat(interceptor.preHandle(request, replay, handler)).isFalse();
                assertThat(replay.getHeaders("Age")).containsExactly(Integer.toString(i + 3));
            }
            // 实际后端尚未过期，但到达写入前确定的期限后不应继续回放。
            time.set(NOW + 750 + 57_000);
            var expired = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(request, expired, handler)).isTrue();
            assertThat(expired.getHeader("X-Cache")).isEqualTo("MISS");
            request.setServerPort(0);
            var missing = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(request, missing, handler)).isTrue();
            assertThat(missing.containsHeader("X-Cache")).isFalse();
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void varyMustBeCoveredByTheActualKeyOnWriteAndReplay() throws Exception {
        var cache = new MemoryResponseCache(10);
        var config = new WebProperties.Cache();
        config.setEnabled(true);
        var handler = new HandlerMethod(this, getClass().getMethod("endpoint"));
        var partial = new DefaultCacheKeyGenerator("partial", new String[]{"Accept"});
        var full = new DefaultCacheKeyGenerator("full");
        class Declared extends DefaultCacheKeyGenerator {
            Declared() { super("declared"); }
            public String generateKey(jakarta.servlet.http.HttpServletRequest request) {
                return super.generateKey(request);
            }
            public boolean includesHeader(String name) { return super.includesHeader(name); }
        }
        var explicit = new Declared();
        var inherited = new Declared() {
            public String generateKey(jakarta.servlet.http.HttpServletRequest request) { return "no-language"; }
        };
        var legacy = new DefaultCacheKeyGenerator("legacy") {
            public String generateKey(jakarta.servlet.http.HttpServletRequest request) { return "uri"; }
        };
        var unchanged = new DefaultCacheKeyGenerator("unchanged") {};
        CacheKeyGenerator custom = request -> "fixed";
        class Independent implements CacheKeyGenerator {
            public String generateKey(jakarta.servlet.http.HttpServletRequest request) {
                return "custom-" + full.generateKey(request);
            }
            public boolean includesHeader(String name) { return full.includesHeader(name); }
        }
        var declared = new Independent();
        var stale = new Independent() {
            public String generateKey(jakarta.servlet.http.HttpServletRequest request) { return "wrong"; }
        };
        try {
            for (var keys : java.util.List.of(full, partial, custom, declared, explicit, unchanged, legacy, inherited, stale)) {
                var interceptor = new ResponseCacheInterceptor(cache, keys, config);
                for (String lang : new String[]{"en", "fr", "en"}) {
                    var request = new MockHttpServletRequest("GET", "/");
                    request.addHeader("Accept-Language", lang);
                    var client = new MockHttpServletResponse();
                    new ResponseCacheFilter(config).doFilter(request, client, (req, res) -> {
                        var out = (HttpServletResponse) res;
                        try {
                            if (interceptor.preHandle(request, out, handler)) {
                                out.setHeader("Vary", "Accept");
                                out.addHeader("Vary", "ACCEPT-language, Accept-Encoding");
                                out.getOutputStream().print(lang);
                                interceptor.afterCompletion(request, out, handler, null);
                            }
                        } catch (Exception e) {
                            throw new ServletException(e);
                        }
                    });
                    assertThat(client.getContentAsString()).isEqualTo(lang);
                    assertThat(cache.exists(keys.generateKey(request))).isEqualTo(keys == full || keys == declared
                            || keys == explicit || keys == unchanged);
                }
            }
            var request = new MockHttpServletRequest("GET", "/");
            cache.put("wrong", new CachedResponse(200, java.util.Map.of("Vary", "Accept-Language"),
                    new byte[]{1}, null, null), 60);
            assertThat(new ResponseCacheInterceptor(cache, stale, config)
                    .preHandle(request, new MockHttpServletResponse(), handler)).isTrue();
            assertThat(cache.exists("wrong")).isFalse();
            String key = partial.generateKey(request);
            for (String vary : new String[]{"Accept-Language", "Accept,", "*", "X-Tenant"}) {
                var old = new CachedResponse(200, java.util.Map.of("vArY", vary), new byte[]{1}, null, null);
                cache.put(key, old, 60);
                assertThat(new ResponseCacheInterceptor(cache, partial, config)
                        .preHandle(request, new MockHttpServletResponse(), handler)).isTrue();
                assertThat(cache.exists(key)).isFalse();
            }
        } finally {
            cache.shutdown();
        }
    }

    @Test
    void pragmaUsesAllLinesAndStandaloneDirectivesOnlyWithoutCacheControl() {
        var request = new MockHttpServletRequest("GET", "/");
        request.addHeader("Pragma", "x-no-cache, ext=\"x,no-cache,y\"");
        assertThat(ResponseFreshness.bypass(request)).isFalse();
        request.addHeader("Pragma", "foo, No-Cache ");
        assertThat(ResponseFreshness.bypass(request)).isTrue();
        request.addHeader("Cache-Control", "public");
        assertThat(ResponseFreshness.bypass(request)).isFalse();
        var repeated = new MockHttpServletRequest("GET", "/");
        repeated.addHeader("Pragma", "foo");
        repeated.addHeader("Pragma", "no-cache");
        assertThat(ResponseFreshness.bypass(repeated)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void proxyWithConstantKeyCannotReplayOrStoreLanguageVariants(boolean classProxy) throws Exception {
        var factory = new org.springframework.aop.framework.ProxyFactory(new DefaultCacheKeyGenerator("test:"));
        factory.setProxyTargetClass(classProxy);
        factory.addAdvice((org.aopalliance.intercept.MethodInterceptor) call ->
                call.getMethod().getName().equals("generateKey") ? "same" : call.proceed());
        var config = new WebProperties.Cache();
        config.setEnabled(true);
        var cache = new MemoryResponseCache(10);
        try {
            var interceptor = new ResponseCacheInterceptor(cache, (CacheKeyGenerator) factory.getProxy(), config);
            var handler = new HandlerMethod(this, getClass().getMethod("endpoint"));
            cache.put("same", new CachedResponse(200, java.util.Map.of("Vary", "Accept-Language"),
                    new byte[]{1}, null, null), 60);
            for (String lang : new String[]{"zh", "en", "fr"}) {
                var request = new MockHttpServletRequest("GET", "/");
                request.addHeader("Accept-Language", lang);
                var client = new MockHttpServletResponse();
                new ResponseCacheFilter(config).doFilter(request, client, (req, res) -> {
                    try {
                        var out = (HttpServletResponse) res;
                        assertThat(interceptor.preHandle(request, out, handler)).isTrue();
                        out.setHeader("Vary", "Accept-Language");
                        out.getOutputStream().print(lang);
                        interceptor.afterCompletion(request, out, handler, null);
                    } catch (Exception e) {
                        throw new ServletException(e);
                    }
                });
                assertThat(client.getContentAsString()).isEqualTo(lang);
                assertThat(client.getHeader("X-Cache")).isNotEqualTo("HIT");
                assertThat(cache.get("same")).isNull();
            }
        } finally {
            cache.shutdown();
        }
    }
}
