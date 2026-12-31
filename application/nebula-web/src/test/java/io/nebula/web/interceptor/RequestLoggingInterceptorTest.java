package io.nebula.web.interceptor;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.nebula.web.autoconfigure.WebProperties;
import io.nebula.web.util.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 请求日志拦截器测试
 */
@ExtendWith(MockitoExtension.class)
class RequestLoggingInterceptorTest {
    
    @Mock
    private HttpServletRequest request;
    
    @Mock
    private HttpServletResponse response;
    
    private RequestLoggingInterceptor loggingInterceptor;
    private WebProperties.RequestLogging loggingConfig;
    /** 默认不配置可信代理: 一律使用 remoteAddr, 不读转发头 */
    private ClientIpResolver clientIpResolver;
    
    @BeforeEach
    void setUp() {
        loggingConfig = new WebProperties.RequestLogging();
        loggingConfig.setEnabled(true);
        loggingConfig.setIncludeHeaders(true);
        loggingConfig.setIncludeRequestBody(true);
        loggingConfig.setIncludeResponseBody(true);
        loggingConfig.setIgnorePaths(new String[]{"/health", "/metrics"});
        loggingConfig.setMaxRequestBodyLength(1024);
        loggingConfig.setMaxResponseBodyLength(1024);
        
        clientIpResolver = new ClientIpResolver(new String[0]);
        loggingInterceptor = new RequestLoggingInterceptor(loggingConfig, clientIpResolver);
        
        // Mock基本请求信息
        lenient().when(request.getMethod()).thenReturn("GET");
        lenient().when(request.getRequestURI()).thenReturn("/api/test");
        lenient().when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        lenient().when(request.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    }
    
    @Test
    void testLogRequest() throws Exception {
        // 准备测试数据
        lenient().when(request.getQueryString()).thenReturn("param=value");
        lenient().when(request.getHeader("User-Agent")).thenReturn("Test Agent");
        lenient().when(response.getStatus()).thenReturn(200);
        
        // 执行请求处理
        boolean proceed = loggingInterceptor.preHandle(request, response, null);
        assertThat(proceed).isTrue();
        
        // 模拟请求完成
        loggingInterceptor.afterCompletion(request, response, null, null);
        
        // 验证请求被记录
        verify(request).setAttribute(eq("REQUEST_START_TIME"), anyLong());
    }
    
    private ILoggingEvent captureResponse(int status, long elapsedMillis, Exception exception) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(RequestLoggingInterceptor.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        try {
            when(response.getStatus()).thenReturn(status);
            when(request.getAttribute("REQUEST_START_TIME")).thenAnswer(call -> System.currentTimeMillis() - elapsedMillis);
            loggingInterceptor.afterCompletion(request, response, null, exception);
            assertThat(events.list).hasSize(1);
            return events.list.getFirst();
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void testLogResponse() throws Exception {
        ILoggingEvent event = captureResponse(200, 0, null);
        assertThat(event.getLevel()).isEqualTo(Level.INFO);
        assertThat(event.getFormattedMessage()).contains("Status: 200");
    }

    @Test
    void testLogWithMasking() throws Exception {
        when(request.getHeaderNames()).thenReturn(Collections.enumeration(List.of("Authorization", "Content-Type")));
        when(request.getHeader("User-Agent")).thenReturn("test-agent");
        when(request.getHeader("Authorization")).thenReturn("Bearer secret-token-12345");
        when(request.getHeader("Content-Type")).thenReturn("application/json");

        loggingInterceptor.preHandle(request, response, null);
        assertThat(captureResponse(200, 0, null).getFormattedMessage())
                .contains("URI: /api/test", "Content-Type: application/json", "Authorization: Be****45")
                .doesNotContain("secret-token");
    }

    @Test
    void testIgnorePath() throws Exception {
        // 测试忽略路径
        when(request.getRequestURI()).thenReturn("/health");
        
        // 执行
        boolean proceed = loggingInterceptor.preHandle(request, response, null);
        
        // 验证忽略路径不记录日志
        assertThat(proceed).isTrue();
        
        // afterCompletion也应该忽略
        loggingInterceptor.afterCompletion(request, response, null, null);
        verify(request, never()).setAttribute(eq("REQUEST_START_TIME"), anyLong());
    }
    
    @Test
    void testDisabledLogging() throws Exception {
        // 禁用日志
        loggingConfig.setEnabled(false);
        loggingInterceptor = new RequestLoggingInterceptor(loggingConfig, clientIpResolver);
        
        lenient().when(request.getRequestURI()).thenReturn("/api/test");
        
        // 执行
        boolean proceed = loggingInterceptor.preHandle(request, response, null);
        
        // 验证禁用时不记录日志
        assertThat(proceed).isTrue();
        verify(request, never()).setAttribute(eq("REQUEST_START_TIME"), anyLong());
    }
    
    @Test
    void testErrorStatusCode() throws Exception {
        ILoggingEvent event = captureResponse(500, 0, null);
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        assertThat(event.getFormattedMessage()).contains("Status: 500");
    }

    @Test
    void testExceptionLogging() throws Exception {
        ILoggingEvent event = captureResponse(200, 0, new RuntimeException("Test exception"));
        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
        assertThat(event.getFormattedMessage()).contains("Status: 200", "Exception: Test exception");
    }

    @Test
    void testClientIpNotFromForwardedHeaderByDefault() throws Exception {
        // CWT-28: 默认(未配置可信代理)不读 X-Forwarded-For, 直接用 remoteAddr, 防伪造
        lenient().when(request.getHeader("X-Forwarded-For")).thenReturn("192.168.1.1, 10.0.0.1");
        lenient().when(request.getAttribute("REQUEST_START_TIME")).thenReturn(System.currentTimeMillis());
        lenient().when(response.getStatus()).thenReturn(200);
        lenient().when(request.getQueryString()).thenReturn(null);
        
        // 执行
        loggingInterceptor.afterCompletion(request, response, null, null);
        
        // 验证: 未读取转发头, 使用了 remoteAddr
        verify(request, never()).getHeader("X-Forwarded-For");
        verify(request, atLeastOnce()).getRemoteAddr();
    }
    
    @Test
    void testClientIpFromTrustedProxy() throws Exception {
        // 配置可信代理后: 来自可信代理的请求解析 XFF, 从右向左取第一个不可信地址
        loggingInterceptor = new RequestLoggingInterceptor(loggingConfig,
                new ClientIpResolver(new String[]{"127.0.0.1", "10.0.0.0/8"}));
        
        lenient().when(request.getHeader("X-Forwarded-For")).thenReturn("203.0.113.7, 10.0.0.1");
        lenient().when(request.getAttribute("REQUEST_START_TIME")).thenReturn(System.currentTimeMillis());
        lenient().when(response.getStatus()).thenReturn(200);
        lenient().when(request.getQueryString()).thenReturn(null);
        
        // 执行（remoteAddr=127.0.0.1 命中可信代理）
        loggingInterceptor.afterCompletion(request, response, null, null);
        
        // 验证: 读取了转发头
        verify(request, atLeastOnce()).getHeader("X-Forwarded-For");
    }
    
    @Test
    void testWildcardIgnorePath() throws Exception {
        // 测试通配符忽略路径
        loggingConfig.setIgnorePaths(new String[]{"/api/public/**"});
        loggingInterceptor = new RequestLoggingInterceptor(loggingConfig, clientIpResolver);
        
        lenient().when(request.getRequestURI()).thenReturn("/api/public/info");
        
        // 执行
        boolean proceed = loggingInterceptor.preHandle(request, response, null);
        
        // 验证通配符路径被忽略
        assertThat(proceed).isTrue();
        verify(request, never()).setAttribute(eq("REQUEST_START_TIME"), anyLong());
    }
    
    @Test
    void testSlowRequestDetection() throws Exception {
        ILoggingEvent event = captureResponse(200, 2000, null);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getFormattedMessage()).contains("[SLOW REQUEST]", "Status: 200");
    }
}

