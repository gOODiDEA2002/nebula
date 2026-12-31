package io.nebula.web.filter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.nebula.web.autoconfigure.WebAutoConfiguration;
import io.nebula.web.autoconfigure.WebProperties;
import io.nebula.web.cache.DefaultCacheKeyGenerator;
import io.nebula.web.cache.MemoryResponseCache;
import io.nebula.web.cache.ResponseCacheable;
import io.nebula.web.interceptor.ResponseCacheInterceptor;
import io.nebula.web.interceptor.RequestLoggingInterceptor;
import io.nebula.web.util.ClientIpResolver;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ResponsePipelineTest {
    private final WebProperties.RequestLogging logging = new WebProperties.RequestLogging();
    private final WebProperties.Cache cache = new WebProperties.Cache();
    private final MemoryResponseCache store = new MemoryResponseCache(10);
    private final Endpoints endpoints = new Endpoints();

    @AfterEach
    void close() {
        store.shutdown();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void unannotatedFlushReachesClientBeforeChainReturns(boolean log, boolean cached) throws Exception {
        logging.setEnabled(log);
        cache.setEnabled(cached);
        var request = new MockHttpServletRequest("GET", "/plain");
        var client = new MockHttpServletResponse();
        byte[] bytes = new byte[2 * 1024 * 1024];
        new RequestLoggingFilter(logging).doFilter(request, client, (req, res) ->
                new ResponseCacheFilter(cache).doFilter(req, res, (r, response) -> {
                    assertThat(r).isSameAs(request);
                    if (!cached) {
                        assertThat(response).isSameAs(client);
                    }
                    response.getOutputStream().write(bytes);
                    response.flushBuffer();
                    assertThat(client.getContentAsByteArray()).hasSize(bytes.length);
                }));
        assertThat(client.getContentAsByteArray()).isEqualTo(bytes);
    }

    private MockMvc mvc(Filter... afterCache) {
        logging.setEnabled(true);
        logging.setIncludeResponseBody(true);
        cache.setEnabled(true);
        return MockMvcBuilders.standaloneSetup(endpoints)
                .addFilters(new RequestLoggingFilter(logging), new ResponseCacheFilter(cache))
                .addFilters(afterCache)
                .addInterceptors(new RequestLoggingInterceptor(logging, new ClientIpResolver(new String[0])),
                        new ResponseCacheInterceptor(store, new DefaultCacheKeyGenerator("test:"), cache))
                .build();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Mvc {}

    @Test
    void autoConfigurationRespectsTheByteLimitAndPreservesFilterOrder() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WebAutoConfiguration.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withUserConfiguration(Mvc.class)
                .withBean(Endpoints.class)
                .withPropertyValues("nebula.web.cache.enabled=true",
                        "nebula.web.cache.max-response-body-bytes=2",
                        "nebula.web.request-logging.enabled=true",
                        "nebula.web.request-logging.include-response-body=true")
                .run(context -> {
                    var log = context.getBean("requestLoggingFilter", FilterRegistrationBean.class);
                    var cached = context.getBean("responseCacheFilter", FilterRegistrationBean.class);
                    assertThat(log.getOrder()).isLessThan(cached.getOrder());
                    var mvc = MockMvcBuilders.webAppContextSetup(context)
                            .addFilters(log.getFilter(), cached.getFilter()).build();
                    mvc.perform(get("/data")).andExpect(header().string("X-Cache", "MISS"));
                    mvc.perform(get("/data")).andExpect(header().string("X-Cache", "HIT"));
                    for (int i = 0; i < 2; i++) {
                        mvc.perform(get("/data").param("length", "3"))
                                .andExpect(header().string("X-Cache", "MISS"))
                                .andExpect(content().string("aaa"));
                    }
                    assertThat(context.getBean(Endpoints.class).calls).hasValue(3);
                });
    }

    @Test
    void onlyCompleteBodiesUpTo64KiBAreReplayedOnce() throws Exception {
        MockMvc mvc = mvc();
        for (int length : new int[]{65536, 65537}) {
            for (int i = 0; i < 2; i++) {
                mvc.perform(get("/data").param("length", String.valueOf(length)))
                        .andExpect(header().string("X-Cache", length == 65536 && i == 1 ? "HIT" : "MISS"))
                        .andExpect(header().string("X-Value", "test"))
                        .andExpect(content().string("a".repeat(length)));
            }
        }
        assertThat(endpoints.calls).hasValue(3);
        assertThat(store.size()).isOne();
    }

    @Test
    void resourceBodyWithoutContentDispositionIsNotLoggedOrCached() throws Exception {
        MockMvc mvc = mvc();
        var messages = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(RequestLoggingInterceptor.class);
        messages.start();
        logger.addAppender(messages);
        try {
            for (int i = 0; i < 2; i++) {
                mvc.perform(get("/file")).andExpect(content().string("file contents"))
                        .andExpect(header().doesNotExist("X-Cache"));
            }
            assertThat(messages.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(message -> assertThat(message).contains("/file"))
                    .allSatisfy(message -> assertThat(message).doesNotContain("file contents"));
        } finally {
            logger.detachAppender(messages);
            messages.stop();
        }
        assertThat(endpoints.calls).hasValue(2);
        assertThat(store.size()).isZero();
    }

    @Test
    void replayPreservesExplicitEncodingWithoutContentType() throws Exception {
        MockMvc mvc = mvc();
        for (String expected : new String[]{"MISS", "HIT"}) {
            mvc.perform(get("/encoding")).andExpect(header().string("X-Cache", expected))
                    .andExpect(content().encoding("UTF-8")).andExpect(content().string("你好"));
        }
        assertThat(endpoints.calls).hasValue(1);
    }

    @Test
    void characterWriterResetDoesNotLeakDiscardedContent() throws Exception {
        MockMvc mvc = mvc();
        for (String expected : new String[]{"MISS", "HIT"}) {
            mvc.perform(get("/writer")).andExpect(header().string("X-Cache", expected))
                    .andExpect(content().string("你好"));
        }
        assertThat(endpoints.calls).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Cookie", "Authorization", "Range", "Cache-Control"})
    void requestOptOutBypassesBothReadAndWrite(String name) throws Exception {
        MockMvc mvc = mvc();
        mvc.perform(get("/data")).andExpect(header().string("X-Cache", "MISS"));
        mvc.perform(get("/data").header(name, "No-Cache")).andExpect(header().doesNotExist("X-Cache"));
        mvc.perform(get("/data")).andExpect(header().string("X-Cache", "HIT"));
        assertThat(endpoints.calls).hasValue(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"private", "No-Store", "no-cache", "Set-Cookie", "partial", "stream", "download", "error",
            "length-mismatch", "vary-all", "vary-tenant"})
    void unsafeResponsesAreNotStored(String mode) throws Exception {
        MockMvc mvc = mvc();
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/data").param("mode", mode)).andExpect(content().string("aa"));
        }
        assertThat(endpoints.calls).hasValue(2);
        assertThat(store.size()).isZero();
    }

    @Test
    void asyncRedispatchNeverStoresTheResponse() throws Exception {
        MockMvc mvc = mvc();
        var result = mvc.perform(get("/async")).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(content().string("later"));
        assertThat(store.size()).isZero();
    }

    @Test
    void cacheWaitsForDownstreamFiltersToSucceed() throws Exception {
        MockMvc mvc = mvc((request, response, chain) -> {
            chain.doFilter(request, response);
            throw new ServletException("downstream failed");
        });
        assertThatThrownBy(() -> mvc.perform(get("/data"))).isInstanceOf(ServletException.class);
        assertThat(store.size()).isZero();
    }

    @Test
    void cacheRejectsCookieSetAfterControllerReturns() throws Exception {
        MockMvc mvc = mvc((request, response, chain) -> {
            chain.doFilter(request, response);
            ((HttpServletResponse) response).addHeader("Set-Cookie", "sid=private");
        });
        mvc.perform(get("/late")).andExpect(header().string("Set-Cookie", "sid=private"));
        assertThat(store.size()).isZero();
    }

    @RestController
    static class Endpoints {
        final AtomicInteger calls = new AtomicInteger();

        @GetMapping("/file")
        @ResponseCacheable
        ResponseEntity<Resource> file() {
            calls.incrementAndGet();
            var file = new ByteArrayResource("file contents".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(file);
        }

        @GetMapping("/encoding")
        @ResponseCacheable
        void encoding(HttpServletResponse response) throws IOException {
            calls.incrementAndGet();
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write("你好");
        }

        @GetMapping("/writer")
        @ResponseCacheable
        void writer(HttpServletResponse response) throws IOException {
            calls.incrementAndGet();
            response.setContentType("text/plain;charset=UTF-8");
            var out = response.getWriter();
            out.write("discard");
            response.resetBuffer();
            out.write("你好");
            out.flush();
        }

        @GetMapping("/late")
        @ResponseCacheable
        void late(HttpServletResponse response) throws IOException {
            response.setContentType("text/plain");
            response.getOutputStream().write('a');
        }

        @GetMapping("/async")
        @ResponseCacheable
        Callable<String> async() {
            return () -> "later";
        }

        @GetMapping("/data")
        @ResponseCacheable
        void data(HttpServletResponse response,
                  @RequestParam(name = "length", required = false) Integer length,
                  @RequestParam(name = "mode", required = false) String mode) throws IOException {
            calls.incrementAndGet();
            response.setHeader("X-Value", "test");
            response.setContentType("application/json");
            if (mode != null) {
                switch (mode) {
                    case "Set-Cookie" -> response.setHeader("Set-Cookie", "sid=one");
                    case "partial" -> response.setStatus(206);
                    case "length-mismatch" -> response.setContentLength(100);
                    case "vary-all" -> response.setHeader("Vary", "*");
                    case "vary-tenant" -> response.setHeader("Vary", "Accept, X-Tenant");
                    case "stream" -> response.setContentType("text/event-stream");
                    case "download" -> response.setHeader("Content-Disposition", "attachment; filename=test");
                    case "error" -> response.setStatus(500);
                    default -> {
                        response.addHeader("Cache-Control", "max-age=100");
                        response.addHeader("Cache-Control", mode);
                    }
                }
            }
            response.getOutputStream().write("a".repeat(length == null ? 2 : length).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            response.flushBuffer();
        }
    }
}
