package io.nebula.web.interceptor;

import io.nebula.web.autoconfigure.WebProperties;
import io.nebula.web.filter.RequestLoggingFilter;
import io.nebula.web.filter.ResponseCapture;
import io.nebula.web.util.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.util.WebUtils;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;

/**
 * 请求日志拦截器
 * 记录 HTTP 请求和响应的详细信息
 */
public class RequestLoggingInterceptor implements AsyncHandlerInterceptor {
    
    private static final Logger logger = LoggerFactory.getLogger(RequestLoggingInterceptor.class);
    private static final String START_TIME_ATTRIBUTE = "REQUEST_START_TIME";
    
    private final WebProperties.RequestLogging config;
    private final ClientIpResolver clientIpResolver;
    
    public RequestLoggingInterceptor(WebProperties.RequestLogging config, ClientIpResolver clientIpResolver) {
        this.config = config;
        this.clientIpResolver = clientIpResolver;
    }
    
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!config.isEnabled() || RequestLoggingFilter.ignored(request.getRequestURI(), config)) {
            return true;
        }
        
        if (config.isIncludeResponseBody() && ResponseCapture.isStreaming(handler)) {
            ResponseCapture capture = ResponseCapture.find(response);
            if (capture != null) {
                capture.discard();
            }
        }
        request.setAttribute(START_TIME_ATTRIBUTE, System.currentTimeMillis());
        return true;
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        ResponseCapture capture = ResponseCapture.find(response);
        if (capture != null) {
            capture.discard();
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, 
                              Object handler, Exception ex) {
        if (!config.isEnabled() || RequestLoggingFilter.ignored(request.getRequestURI(), config)) {
            return;
        }
        
        Long startTime = (Long) request.getAttribute(START_TIME_ATTRIBUTE);
        if (startTime == null) {
            return;
        }
        
        long duration = System.currentTimeMillis() - startTime;
        
        try {
            logRequest(request, response, duration, ex);
        } catch (Exception e) {
            logger.warn("Failed to log request: {}", e.getMessage());
        }
    }
    
    /**
     * 记录请求信息
     */
    private void logRequest(HttpServletRequest request, HttpServletResponse response, 
                           long duration, Exception ex) {
        
        StringBuilder logMessage = new StringBuilder();
        logMessage.append("\n=== HTTP Request Log ===\n");
        
        // 基本信息
        logMessage.append(String.format("Method: %s\n", request.getMethod()));
        logMessage.append(String.format("URI: %s\n", request.getRequestURI()));
        logMessage.append(String.format("Query: %s\n", request.getQueryString()));
        logMessage.append(String.format("Remote IP: %s\n", getClientIpAddress(request)));
        logMessage.append(String.format("User Agent: %s\n", request.getHeader("User-Agent")));
        logMessage.append(String.format("Duration: %d ms\n", duration));
        logMessage.append(String.format("Status: %d\n", response.getStatus()));
        
        // 请求头
        if (config.isIncludeHeaders()) {
            logMessage.append("Request Headers:\n");
            Map<String, String> headers = getRequestHeaders(request);
            headers.forEach((name, value) -> 
                logMessage.append(String.format("  %s: %s\n", name, value)));
        }
        
        // 请求体
        if (config.isIncludeRequestBody()) {
            String requestBody = getRequestBody(request);
            if (StringUtils.hasText(requestBody)) {
                logMessage.append("Request Body:\n");
                logMessage.append(requestBody).append("\n");
            }
        }
        
        // 响应体
        if (config.isIncludeResponseBody()) {
            String responseBody = getResponseBody(response);
            if (StringUtils.hasText(responseBody)) {
                logMessage.append("Response Body:\n");
                logMessage.append(responseBody).append("\n");
            }
        }
        
        // 异常信息
        if (ex != null) {
            logMessage.append(String.format("Exception: %s\n", ex.getMessage()));
        }
        
        logMessage.append("=== End HTTP Request Log ===");
        
        // 根据状态码和异常情况选择日志级别
        if (ex != null || response.getStatus() >= 500) {
            logger.error(logMessage.toString());
        } else if (response.getStatus() >= 400) {
            logger.warn(logMessage.toString());
        } else if (duration > 1000) {
            logger.warn("[SLOW REQUEST] {}", logMessage.toString());
        } else {
            logger.info(logMessage.toString());
        }
    }
    
    /**
     * 获取客户端IP地址（可信代理感知，未配置可信代理时不读转发头）
     */
    private String getClientIpAddress(HttpServletRequest request) {
        return clientIpResolver.resolve(request);
    }
    
    /**
     * 获取请求头
     */
    private Map<String, String> getRequestHeaders(HttpServletRequest request) {
        Map<String, String> headers = new HashMap<>();
        Enumeration<String> headerNames = request.getHeaderNames();
        
        while (headerNames.hasMoreElements()) {
            String headerName = headerNames.nextElement();
            String headerValue = request.getHeader(headerName);
            
            // 敏感信息脱敏
            if (isSensitiveHeader(headerName)) {
                headerValue = maskSensitiveValue(headerValue);
            }
            
            headers.put(headerName, headerValue);
        }
        
        return headers;
    }
    
    private String getRequestBody(HttpServletRequest request) {
        var wrapper = WebUtils.getNativeRequest(request, RequestLoggingFilter.RequestPreview.class);
        return wrapper == null ? null : preview(wrapper.getContentAsByteArray(),
                wrapper.getCharacterEncoding(), config.getMaxRequestBodyLength());
    }

    private String getResponseBody(HttpServletResponse response) {
        ResponseCapture capture = ResponseCapture.find(response);
        return capture == null ? null : preview(capture.preview(),
                response.getCharacterEncoding(), config.getMaxResponseBodyLength());
    }

    private String preview(byte[] content, String encoding, int maxLength) {
        if (content == null || content.length == 0 || maxLength <= 0) {
            return null;
        }
        Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
        String body = new String(content, charset);
        if (body.codePointCount(0, body.length()) <= maxLength) {
            return body;
        }
        return body.substring(0, body.offsetByCodePoints(0, maxLength)) + "... [truncated]";
    }

    /**
     * 判断是否为敏感请求头
     */
    private boolean isSensitiveHeader(String headerName) {
        String lowerName = headerName.toLowerCase();
        return lowerName.contains("authorization") || 
               lowerName.contains("cookie") || 
               lowerName.contains("token") ||
               lowerName.contains("password");
    }
    
    /**
     * 脱敏敏感值
     */
    private String maskSensitiveValue(String value) {
        if (!StringUtils.hasText(value)) {
            return value;
        }
        
        if (value.length() <= 4) {
            return "****";
        }
        
        return value.substring(0, 2) + "****" + value.substring(value.length() - 2);
    }
}
