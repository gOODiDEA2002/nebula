package io.nebula.web.autoconfigure;

import io.nebula.web.interceptor.PerformanceMonitorInterceptor;
import io.nebula.web.performance.DefaultPerformanceMonitor;
import io.nebula.web.performance.PerformanceMetrics;
import io.nebula.web.performance.PerformanceMonitor;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PerformanceMvcTest {
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WebAutoConfiguration.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean("applicationConfigurer", WebMvcConfigurer.class, () -> new WebMvcConfigurer() {});

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Mvc {}

    @RestController
    static class Endpoints {
        @GetMapping("/products/{id}")
        String product() { return "ok"; }

        @GetMapping("/async/{id}")
        Callable<String> async() { return () -> "ok"; }

        @GetMapping("/error-case")
        String fail() { throw new IllegalStateException("test-error"); }

        @GetMapping("/actuator/test")
        String ignored() { return "ignored"; }
    }

    @Test
    void countsMvcTemplatesOnceIncludingAsyncErrorsAndExclusions() {
        runner.withPropertyValues("nebula.web.performance.enabled=true")
                .withUserConfiguration(Mvc.class).withBean(Endpoints.class).run(context -> {
                    assertThat(context).hasBean("performanceWebMvcConfigurer").hasBean("nebulaWebMvcConfigurer");
                    var mvc = MockMvcBuilders.webAppContextSetup(context).build();
                    var metrics = context.getBean(PerformanceMonitor.class).getMetrics();
                    for (int i = 0; i < 1000; i++) {
                        mvc.perform(get("/products/" + i)).andExpect(status().isOk());
                    }
                    assertThat(metrics.getPathCounts()).containsExactlyEntriesOf(Map.of("/products/{id}", 1000L));
                    var result = mvc.perform(get("/async/1")).andExpect(request().asyncStarted()).andReturn();
                    mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
                    mvc.perform(get("/service/actuator/test").contextPath("/service")).andExpect(status().isOk());
                    mvc.perform(get("/error-case")).andExpect(status().isInternalServerError())
                            .andExpect(resultMvc -> assertThat(resultMvc.getResolvedException()).hasMessage("test-error"));
                    assertThat(metrics.getTotalRequests()).isEqualTo(1002);
                    assertThat(metrics.getActiveRequests()).isZero();
                    assertThat(metrics.getSuccessfulRequests()).isEqualTo(1001);
                    assertThat(metrics.getFailedRequests()).isOne();
                    assertThat(metrics.getPathCounts()).containsEntry("/async/{id}", 1L)
                            .containsEntry("/error-case", 1L).hasSize(3);
                });
    }

    @Test
    void nestedAsyncTimeoutAndErrorRedispatchCompleteExactlyOnce() throws Exception {
        var monitor = new DefaultPerformanceMonitor(1000);
        var interceptor = new PerformanceMonitorInterceptor(monitor, null);
        var request = new MockHttpServletRequest("GET", "/events/1");
        var response = new MockHttpServletResponse();
        var handler = new Object();
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/events/{id}");
        request.setAsyncSupported(true);
        interceptor.preHandle(request, response, handler);
        var first = (MockAsyncContext) request.startAsync(request, response);
        interceptor.afterConcurrentHandlingStarted(request, response, handler);
        assertThat(first.getListeners()).hasSize(1);
        request.setDispatcherType(DispatcherType.ASYNC);
        interceptor.preHandle(request, response, handler);
        var next = (MockAsyncContext) request.startAsync(request, response);
        interceptor.afterConcurrentHandlingStarted(request, response, handler);
        assertThat(next.getListeners()).hasSize(1);
        var listener = next.getListeners().getFirst();
        listener.onTimeout(new AsyncEvent(next));
        request.setDispatcherType(DispatcherType.ERROR);
        interceptor.preHandle(request, response, handler);
        interceptor.afterCompletion(request, response, handler, new IllegalStateException("error dispatch"));
        listener.onComplete(new AsyncEvent(next));
        var metrics = monitor.getMetrics();
        assertThat(metrics.getActiveRequests()).isZero();
        assertThat(metrics.getTotalRequests()).isOne();
        assertThat(metrics.getFailedRequests()).isOne();
        assertThat(metrics.getSuccessfulRequests()).isZero();
        assertThat(metrics.getPathCounts()).containsExactlyEntriesOf(Map.of("/events/{id}", 1L));
    }

    @Test
    void onlyExplicitEnablementInstallsMonitoringAndHonorsApplicationOverrides() {
        runner.run(context -> assertThat(context).doesNotHaveBean(PerformanceMonitor.class)
                .doesNotHaveBean("performanceWebMvcConfigurer"));
        var enabled = runner.withPropertyValues("nebula.web.performance.enabled=true");
        var custom = new DefaultPerformanceMonitor(20);
        enabled.withBean("myMonitor", PerformanceMonitor.class, () -> custom).run(context -> {
            assertThat(context).hasSingleBean(PerformanceMonitor.class).hasBean("performanceWebMvcConfigurer");
            assertThat(context.getBean(PerformanceMonitor.class)).isSameAs(custom);
        });
        var configurer = new WebMvcConfigurer() {};
        enabled.withBean("performanceWebMvcConfigurer", WebMvcConfigurer.class, () -> configurer)
                .run(context -> assertThat(context.getBean("performanceWebMvcConfigurer")).isSameAs(configurer));
    }

    @Test
    void rawUrisNeverBecomeKeysAndConcurrentAdmissionStaysBounded() {
        runner.withPropertyValues("nebula.web.performance.enabled=true", "nebula.web.performance.max-path-count=4")
                .run(context -> {
                    var monitor = context.getBean(PerformanceMonitor.class);
                    var metrics = monitor.getMetrics();
                    IntStream.range(0, 1000).parallel().forEach(i -> record(monitor, "/items/" + i, null));
                    assertThat(metrics.getPathCounts()).containsExactlyEntriesOf(Map.of("UNKNOWN", 1000L));
                    record(monitor, "/stable", "/stable");
                    IntStream.range(0, 2000).parallel().forEach(i -> record(monitor, "/test", "/test/" + i));
                    record(monitor, "/stable", "/stable");
                    assertThat(metrics.getPathCounts()).hasSize(4).containsEntry("OTHER", 1999L)
                            .containsEntry("/stable", 2L).containsEntry("UNKNOWN", 1000L);
                    assertThat(metrics.getTotalRequests()).isEqualTo(3002);
                    assertThat(metrics.getActiveRequests()).isZero();
                    monitor.resetMetrics();
                    assertThat(metrics.getPathCounts()).isEmpty();
                    record(monitor, "/fresh", "/fresh");
                    assertThat(metrics.getPathCounts()).containsOnlyKeys("/fresh");
                });
    }

    @Test
    void requestFinishingAfterResetCannotChangeNewCounts() {
        var monitor = new DefaultPerformanceMonitor(1000);
        var old = new MockHttpServletRequest("GET", "/old");
        long t1 = monitor.recordRequestStart(old);
        monitor.resetMetrics();
        var current = new MockHttpServletRequest("GET", "/new");
        long t2 = monitor.recordRequestStart(current);
        monitor.recordRequestError(old, new IllegalStateException(), t1);
        assertThat(monitor.getMetrics().getActiveRequests()).isOne();
        assertThat(monitor.getMetrics().getFailedRequests()).isZero();
        monitor.recordRequestComplete(current, new MockHttpServletResponse(), t2);
        assertThat(monitor.getMetrics().getActiveRequests()).isZero();
        assertThat(monitor.getMetrics().getSuccessfulRequests()).isOne();
    }

    @Test
    void rejectsInvalidCapacityAndReservesBothOverflowKeysAtMinimum() {
        assertThatIllegalArgumentException().isThrownBy(() -> new PerformanceMetrics(1));
        var minimum = new PerformanceMetrics(2);
        minimum.incrementPathCount(null);
        minimum.incrementPathCount("/a");
        minimum.incrementPathCount("/b");
        assertThat(minimum.getPathCounts()).containsExactlyInAnyOrderEntriesOf(Map.of("UNKNOWN", 1L, "OTHER", 2L));
    }

    @Test
    void metricsLimitAppliesToDirectCallersToo() {
        var metrics = new PerformanceMetrics();
        for (int i = 0; i < 4000; i++) {
            metrics.incrementPathCount("/" + i);
        }
        metrics.incrementPathCount("UNKNOWN");
        assertThat(metrics.getPathCounts()).hasSize(1024).containsEntry("OTHER", 2978L);
        assertThat(metrics.getPathCounts().values().stream().mapToLong(Long::longValue).sum()).isEqualTo(4001);
    }

    private void record(PerformanceMonitor monitor, String uri, String pattern) {
        var request = new MockHttpServletRequest("GET", uri);
        if (pattern != null) {
            request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
        }
        long start = monitor.recordRequestStart(request);
        monitor.recordRequestComplete(request, new MockHttpServletResponse(), start);
    }
}
