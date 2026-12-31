package io.nebula.web.interceptor;

import io.nebula.web.performance.PerformanceMonitor;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 性能监控拦截器
 * 
 * @author nebula
 */
public class PerformanceMonitorInterceptor implements AsyncHandlerInterceptor {
    
    private static final String MEASUREMENT = PerformanceMonitorInterceptor.class.getName() + ".measurement";
    
    private final PerformanceMonitor performanceMonitor;
    private final String[] ignorePaths;
    
    public PerformanceMonitorInterceptor(PerformanceMonitor performanceMonitor, String[] ignorePaths) {
        this.performanceMonitor = performanceMonitor;
        this.ignorePaths = ignorePaths != null ? ignorePaths : new String[0];
    }
    
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (request.getDispatcherType() == DispatcherType.REQUEST
                && request.getAttribute(MEASUREMENT) == null && !shouldIgnore(request)) {
            request.setAttribute(MEASUREMENT, new Measurement(request, response));
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        DispatcherType type = request.getDispatcherType();
        if ((type == DispatcherType.REQUEST || type == DispatcherType.ASYNC)
                && request.getAttribute(MEASUREMENT) instanceof Measurement measurement) {
            measurement.finish(ex);
        }
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // 首次分派在此注册。后续异步周期由 onStartAsync 重新注册。
        if (request.getDispatcherType() == DispatcherType.REQUEST && request.isAsyncStarted()
                && request.getAttribute(MEASUREMENT) instanceof Measurement measurement) {
            try {
                request.getAsyncContext().addListener(measurement);
            } catch (IllegalStateException completed) {
                measurement.finish(null);
            }
        }
    }

    // 异步请求可能重新分派，也可能直接结束。两条路径只结算一次。
    private final class Measurement implements AsyncListener {
        private final HttpServletRequest request;
        private final HttpServletResponse response;
        private final long start;
        private final AtomicBoolean finished = new AtomicBoolean();

        Measurement(HttpServletRequest request, HttpServletResponse response) {
            this.request = request;
            this.response = response;
            this.start = performanceMonitor.recordRequestStart(request);
        }

        void finish(Throwable error) {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            if (error == null) {
                performanceMonitor.recordRequestComplete(request, response, start);
            } else {
                performanceMonitor.recordRequestError(request, error, start);
            }
        }

        @Override
        public void onComplete(AsyncEvent event) {
            finish(null);
        }

        @Override
        public void onError(AsyncEvent event) {
            finish(event.getThrowable());
        }

        @Override
        public void onTimeout(AsyncEvent event) {
            finish(new TimeoutException("异步请求超时"));
        }

        @Override
        public void onStartAsync(AsyncEvent event) {
            event.getAsyncContext().addListener(this);
        }
    }

    private boolean shouldIgnore(HttpServletRequest request) {
        String requestUri = request.getRequestURI().substring(request.getContextPath().length());

        for (String ignorePath : ignorePaths) {
            if (StringUtils.hasText(ignorePath)) {
                // 简单的通配符匹配
                if (ignorePath.endsWith("/**")) {
                    String prefix = ignorePath.substring(0, ignorePath.length() - 3);
                    if (requestUri.equals(prefix) || requestUri.startsWith(prefix + "/")) {
                        return true;
                    }
                } else if (ignorePath.endsWith("/*")) {
                    String prefix = ignorePath.substring(0, ignorePath.length() - 1);
                    if (requestUri.startsWith(prefix)) {
                        String remaining = requestUri.substring(prefix.length());
                        if (!remaining.isEmpty() && !remaining.contains("/")) {
                            return true;
                        }
                    }
                } else if (requestUri.equals(ignorePath)) {
                    return true;
                }
            }
        }
        
        return false;
    }
}
