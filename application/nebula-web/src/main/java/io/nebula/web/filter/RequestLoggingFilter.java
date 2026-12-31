package io.nebula.web.filter;

import io.nebula.web.autoconfigure.WebProperties;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.util.ContentCachingRequestWrapper;

import java.io.IOException;
import java.util.Locale;

/** 只有需要记录正文时才采集请求和响应的有限前缀。 */
public class RequestLoggingFilter implements Filter {

    private static final AntPathMatcher PATHS = new AntPathMatcher();
    private final WebProperties.RequestLogging config;

    public RequestLoggingFilter(WebProperties.RequestLogging config) {
        this.config = config;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (config.isEnabled() && request instanceof HttpServletRequest http
                && response instanceof HttpServletResponse client
                && http.getDispatcherType() == DispatcherType.REQUEST
                && !ignored(http.getRequestURI(), config)) {
            if (config.isIncludeRequestBody() && config.getMaxRequestBodyLength() > 0
                    && isText(http.getContentType()) && http.getHeader("Content-Encoding") == null) {
                request = new RequestPreview(http, byteLimit(config.getMaxRequestBodyLength()));
            }
            if (config.isIncludeResponseBody() && config.getMaxResponseBodyLength() > 0) {
                ResponseCapture capture = ResponseCapture.find(client);
                if (capture == null) {
                    capture = new ResponseCapture(client);
                    response = capture;
                }
                capture.enablePreview(byteLimit(config.getMaxResponseBodyLength()));
            }
        }
        chain.doFilter(request, response);
    }

    /** 只读取本过滤器限定过大小的请求副本，避免误取其他过滤器的完整正文。 */
    public static final class RequestPreview extends ContentCachingRequestWrapper {
        private RequestPreview(HttpServletRequest request, int limit) {
            super(request, limit);
        }
    }

    // 每个 Unicode 字符最多 4 个 UTF-8 字节，额外一个字符用于判定截断。
    private static int byteLimit(int characters) {
        return (int) Math.min(Integer.MAX_VALUE, 4L * (characters + 1L));
    }

    static boolean isText(String contentType) {
        if (contentType == null) {
            return false;
        }
        String type = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return (type.startsWith("text/") && !type.equals("text/event-stream"))
                || type.equals("application/json") || type.endsWith("+json")
                || type.equals("application/xml") || type.endsWith("+xml")
                || type.equals("application/javascript");
    }

    public static boolean ignored(String uri, WebProperties.RequestLogging config) {
        if (config.getIgnorePaths() != null) {
            for (String pattern : config.getIgnorePaths()) {
                if (PATHS.match(pattern, uri)) {
                    return true;
                }
            }
        }
        return false;
    }
}
