package io.nebula.web.interceptor;

import io.nebula.web.autoconfigure.WebProperties;
import io.nebula.web.cache.CacheKeyGenerator;
import io.nebula.web.cache.CachedResponse;
import io.nebula.web.cache.ResponseCache;
import io.nebula.web.cache.ResponseCacheable;
import io.nebula.web.filter.ResponseCapture;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.util.WebUtils;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 仅在控制器显式声明响应可共享、请求无身份凭据且内容完整时缓存。 */
public class ResponseCacheInterceptor implements AsyncHandlerInterceptor {

    private static final Logger logger = LoggerFactory.getLogger(ResponseCacheInterceptor.class);
    // 默认缓存键仅区分这三种请求头，其余 Vary 维度无法保证正确回放。
    private static final Set<String> VARY_HEADERS = Set.of("accept", "accept-language", "accept-encoding");
    private static final Set<String> CONDITIONAL_HEADERS = Set.of(
            "If-Match", "If-None-Match", "If-Modified-Since", "If-Unmodified-Since", "If-Range");
    private static final String CACHE_KEY_ATTRIBUTE = ResponseCacheInterceptor.class.getName() + ".key";

    private final ResponseCache responseCache;
    private final CacheKeyGenerator keyGenerator;
    private final WebProperties.Cache config;

    public ResponseCacheInterceptor(ResponseCache responseCache, CacheKeyGenerator keyGenerator,
                                    WebProperties.Cache config) {
        this.responseCache = responseCache;
        this.keyGenerator = keyGenerator;
        this.config = config;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!config.isEnabled() || config.getMaxResponseBodyBytes() <= 0
                || response.isCommitted() || !isCacheable(request, handler)) {
            return true;
        }
        String key;
        CachedResponse cached;
        try {
            key = keyGenerator.generateKey(request);
            cached = responseCache.get(key);
        } catch (RuntimeException e) {
            logger.warn("Failed to read response cache: {}", e.getMessage());
            return true;
        }
        if (cached != null && cached.getSize() <= config.getMaxResponseBodyBytes()) {
            writeCachedResponse(response, cached);
            return false;
        }
        response.setHeader("X-Cache", "MISS");
        ResponseCapture capture = ResponseCapture.find(response);
        if (capture != null) {
            request.setAttribute(CACHE_KEY_ATTRIBUTE, key);
            capture.enableCache(config.getMaxResponseBodyBytes());
        }
        return true;
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        request.removeAttribute(CACHE_KEY_ATTRIBUTE);
        ResponseCapture capture = ResponseCapture.find(response);
        if (capture != null) {
            capture.discard();
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        if (!(request.getAttribute(CACHE_KEY_ATTRIBUTE) instanceof String key)) {
            return;
        }
        request.removeAttribute(CACHE_KEY_ATTRIBUTE);
        if (ex != null || request.isAsyncStarted() || request.getDispatcherType() != DispatcherType.REQUEST
                || request.getAttribute(DispatcherServlet.EXCEPTION_ATTRIBUTE) != null
                || request.getAttribute(WebUtils.ERROR_EXCEPTION_ATTRIBUTE) != null) {
            return;
        }
        ResponseCapture capture = ResponseCapture.find(response);
        if (capture != null) {
            capture.whenComplete(() -> storeResponse(key, capture));
        }
    }

    private void storeResponse(String key, ResponseCapture response) {
        try {
            if (response.getStatus() < 200 || response.getStatus() >= 300 || response.getStatus() == 206
                    || response.containsHeader("Content-Range") || response.containsHeader("Set-Cookie")
                    || forbidsCaching(response.getHeaders("Cache-Control")) || hasUnsupportedVary(response)) {
                return;
            }
            byte[] body = response.completeBody();
            if (body == null) {
                return;
            }
            Map<String, String> headers = new HashMap<>();
            for (String name : response.getHeaderNames()) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.startsWith("x-cache") && !lower.equals("transfer-encoding")
                        && !lower.equals("connection") && !lower.equals("date")) {
                    // CachedResponse 每个头只保存一个值，不能完整回放时跳过缓存。
                    if (response.getHeaders(name).size() > 1) {
                        return;
                    }
                    headers.put(name, response.getHeader(name));
                }
            }
            CachedResponse cached = new CachedResponse(response.getStatus(), headers, body,
                    response.getContentType(), response.getCharacterEncoding());
            responseCache.put(key, cached, config.getDefaultTtl());
        } catch (RuntimeException e) {
            logger.warn("Failed to cache response for key: {}, error: {}", key, e.getMessage());
        }
    }

    boolean isCacheable(HttpServletRequest request, Object handler) {
        return handler instanceof HandlerMethod method && method.getMethodAnnotation(ResponseCacheable.class) != null
                && !ResponseCapture.isStreaming(method)
                && request.getDispatcherType() == DispatcherType.REQUEST && !request.isAsyncStarted()
                && "GET".equalsIgnoreCase(request.getMethod())
                && request.getHeader("Range") == null
                && CONDITIONAL_HEADERS.stream().noneMatch(name -> request.getHeader(name) != null)
                && request.getHeader("Authorization") == null && request.getHeader("Cookie") == null
                && !forbidsCaching(Collections.list(request.getHeaders("Cache-Control")));
    }

    private boolean hasUnsupportedVary(HttpServletResponse response) {
        for (String value : response.getHeaders("Vary")) {
            for (String name : value.split(",")) {
                if (!VARY_HEADERS.contains(name.trim().toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean forbidsCaching(Iterable<String> headers) {
        for (String value : headers) {
            String control = value.toLowerCase(Locale.ROOT);
            if (control.contains("no-cache") || control.contains("no-store") || control.contains("private")) {
                return true;
            }
        }
        return false;
    }

    private void writeCachedResponse(HttpServletResponse response, CachedResponse cached) throws IOException {
        response.setStatus(cached.getStatus());
        if (cached.getHeaders() != null) {
            cached.getHeaders().forEach(response::setHeader);
        }
        if (cached.getContentType() != null) {
            response.setContentType(cached.getContentType());
        }
        if (cached.getCharacterEncoding() != null
                && !cached.getCharacterEncoding().equalsIgnoreCase(response.getCharacterEncoding())) {
            response.setCharacterEncoding(cached.getCharacterEncoding());
        }
        response.setHeader("X-Cache", "HIT");
        response.setHeader("X-Cache-Time", String.valueOf(cached.getCreatedTime()));
        if (cached.getSize() > 0) {
            response.getOutputStream().write(cached.getBody());
            response.getOutputStream().flush();
        }
    }
}
