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

import java.io.IOException;

/** 控制器尚未匹配，先透传。缓存拦截器确认未命中后才启用副本。 */
public class ResponseCacheFilter implements Filter {

    private final WebProperties.Cache config;

    public ResponseCacheFilter(WebProperties.Cache config) {
        this.config = config;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!config.isEnabled() || !(request instanceof HttpServletRequest http)
                || !(response instanceof HttpServletResponse client)
                || http.getDispatcherType() != DispatcherType.REQUEST || !"GET".equalsIgnoreCase(http.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        ResponseCapture capture = ResponseCapture.find(client);
        if (capture == null) {
            capture = new ResponseCapture(client);
            response = capture;
        }
        chain.doFilter(request, response);
        // MVC 的 afterCompletion 早于下游过滤器返回，待整条链正常结束后再检查最终响应。
        if (!http.isAsyncStarted()) {
            capture.finish();
        }
    }
}
