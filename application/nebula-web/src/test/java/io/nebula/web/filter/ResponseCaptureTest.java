package io.nebula.web.filter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.nebula.web.autoconfigure.WebProperties;
import io.nebula.web.interceptor.RequestLoggingInterceptor;
import io.nebula.web.util.ClientIpResolver;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.ContentCachingRequestWrapper;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ResponseCaptureTest {

    @Test
    void textPreviewUsesOnlyConsumedBytesAndDoesNotCutUnicodeCharacters() throws Exception {
        var log = new WebProperties.RequestLogging();
        log.setEnabled(true);
        log.setIncludeRequestBody(true);
        log.setIncludeResponseBody(true);
        log.setMaxRequestBodyLength(3);
        log.setMaxResponseBodyLength(2);
        var interceptor = new RequestLoggingInterceptor(log, new ClientIpResolver(new String[0]));
        var request = new MockHttpServletRequest("POST", "/json");
        request.setContentType("application/json;charset=UTF-8");
        request.setContent("你好未消费".getBytes(UTF_8));
        request.addHeader("Authorization", "secret");
        var response = new MockHttpServletResponse();
        var messages = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(RequestLoggingInterceptor.class);
        String body = "甲𠀀乙".repeat(2000);
        messages.start();
        logger.addAppender(messages);
        try {
            new RequestLoggingFilter(log).doFilter(request, response, (r, s) -> {
                interceptor.preHandle((HttpServletRequest) r, (HttpServletResponse) s, null);
                assertThat(r.getInputStream().readNBytes(6)).isEqualTo("你好".getBytes(UTF_8));
                assertThat(((ContentCachingRequestWrapper) r).getContentAsByteArray()).hasSize(6);
                s.setContentType("application/json;charset=UTF-8");
                s.getWriter().write(body.substring(0, 2));
                s.getWriter().write(body.substring(2));
                assertThat(((ResponseCapture) s).preview()).hasSizeLessThanOrEqualTo(12);
                interceptor.afterCompletion((HttpServletRequest) r, (HttpServletResponse) s, null, null);
            });
            assertThat(response.getContentAsString()).isEqualTo(body);
            assertThat(messages.list).extracting(ILoggingEvent::getFormattedMessage).anySatisfy(message ->
                    assertThat(message).contains("Request Body:\n你好\n", "Response Body:\n甲𠀀... [truncated]",
                                    "se****et")
                            .doesNotContain("未消费", "secret", "乙"));
        } finally {
            logger.detachAppender(messages);
            messages.stop();
        }
    }

    @Test
    void ignoredPathsAndBinaryUploadsAreNotBuffered() throws Exception {
        var log = new WebProperties.RequestLogging();
        log.setEnabled(true);
        log.setIncludeRequestBody(true);
        log.setIncludeResponseBody(true);
        var ignored = new MockHttpServletRequest("POST", "/actuator/health");
        ignored.setContentType("text/plain");
        var client = new MockHttpServletResponse();
        var filter = new RequestLoggingFilter(log);
        filter.doFilter(ignored, client, (r, s) -> {
            assertThat(r).isSameAs(ignored);
            assertThat(s).isSameAs(client);
        });
        var binary = new MockHttpServletRequest("POST", "/file");
        binary.setContentType("multipart/form-data");
        filter.doFilter(binary, client, (r, s) -> {
            assertThat(r).isSameAs(binary);
            s.setContentType("application/octet-stream");
            s.getOutputStream().write(new byte[4096]);
            assertThat(((ResponseCapture) s).preview()).isNull();
        });
    }

    @Test
    void singleSharedWrapperDiscardsOnlyTheOversizeCacheCopy() throws Exception {
        var log = new WebProperties.RequestLogging();
        log.setEnabled(true);
        log.setIncludeResponseBody(true);
        var cache = new WebProperties.Cache();
        cache.setEnabled(true);
        var client = new MockHttpServletResponse();
        new RequestLoggingFilter(log).doFilter(new MockHttpServletRequest("GET", "/"), client, (req, res) ->
                new ResponseCacheFilter(cache).doFilter(req, res, (r, s) -> {
                    assertThat(s).isSameAs(res);
                    var capture = (ResponseCapture) s;
                    capture.setContentType("text/plain;charset=UTF-8");
                    capture.enableCache(3);
                    capture.getOutputStream().write(new byte[]{1, 2, 3});
                    capture.getOutputStream().write(4);
                    assertThat(capture.preview()).containsExactly(1, 2, 3, 4);
                    assertThat(capture.completeBody()).isNull();
                    capture.resetBuffer();
                    capture.getOutputStream().write(8);
                    assertThat(capture.completeBody()).containsExactly(8);
                    capture.reset();
                    capture.setContentType("text/plain;charset=UTF-8");
                    capture.getWriter().write("好");
                    assertThat(capture.completeBody()).isEqualTo("好".getBytes(UTF_8));
                }));
        assertThat(client.getContentAsString()).isEqualTo("好");
    }

    @Test
    void nonBlockingListenerDisablesCopiesAndDelegatesByteBufferUnmodified() throws Exception {
        var target = mock(ServletOutputStream.class);
        var response = mock(HttpServletResponse.class);
        when(response.getOutputStream()).thenReturn(target);
        var capture = new ResponseCapture(response);
        capture.enableCache(32);
        var stream = capture.getOutputStream();
        var listener = mock(WriteListener.class);
        stream.setWriteListener(listener);
        when(target.isReady()).thenReturn(false, true);
        assertThat(stream.isReady()).isFalse();
        assertThat(stream.isReady()).isTrue();
        var bytes = ByteBuffer.allocateDirect(8);
        stream.write(bytes);
        stream.flush();
        stream.close();
        verify(target).setWriteListener(listener);
        verify(target).write(same(bytes));
        verify(target).flush();
        verify(target).close();
        assertThat(capture.completeBody()).isNull();
    }

    @Test
    void disconnectedClientNeverLeavesAValidCachePrefix() throws Exception {
        var target = mock(ServletOutputStream.class);
        var response = mock(HttpServletResponse.class);
        when(response.getOutputStream()).thenReturn(target);
        var capture = new ResponseCapture(response);
        capture.enableCache(32);
        var stream = capture.getOutputStream();
        stream.write(1);
        doThrow(new IOException("disconnect")).when(target).flush();
        assertThatThrownBy(stream::flush).isInstanceOf(IOException.class);
        assertThat(capture.completeBody()).isNull();
    }

    @Test
    void printWriterErrorIsVisibleAndCannotPublishPartialOutput() throws Exception {
        var target = mock(PrintWriter.class);
        var response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(target);
        when(response.getCharacterEncoding()).thenReturn("UTF-8");
        when(target.checkError()).thenReturn(true);
        var capture = new ResponseCapture(response);
        capture.enableCache(32);
        var writer = capture.getWriter();
        writer.write("partial");
        writer.flush();
        assertThat(writer.checkError()).isTrue();
        assertThat(capture.completeBody()).isNull();
    }

    @Test
    void writerFailureWithoutAnExplicitFlushSuppressesCachePublication() throws Exception {
        var target = mock(PrintWriter.class);
        var response = mock(HttpServletResponse.class);
        when(response.getWriter()).thenReturn(target);
        when(response.getCharacterEncoding()).thenReturn("UTF-8");
        when(target.checkError()).thenReturn(true);
        var capture = new ResponseCapture(response);
        capture.enableCache(32);
        capture.getWriter().write("partial");
        var publish = mock(Runnable.class);
        capture.whenComplete(publish);
        capture.finish();
        verifyNoInteractions(publish);
        assertThat(capture.completeBody()).isNull();
    }

    @Test
    void requestPreviewLimitDoesNotTruncateTheBusinessInput() throws Exception {
        var log = new WebProperties.RequestLogging();
        log.setEnabled(true);
        log.setIncludeRequestBody(true);
        log.setMaxRequestBodyLength(3);
        var request = new MockHttpServletRequest("POST", "/large");
        request.setContentType("application/json");
        byte[] body = "中文".repeat(2000).getBytes(UTF_8);
        request.setContent(body);
        new RequestLoggingFilter(log).doFilter(request, new MockHttpServletResponse(), (r, s) -> {
            assertThat(r.getInputStream().readAllBytes()).isEqualTo(body);
            assertThat(((ContentCachingRequestWrapper) r).getContentAsByteArray()).hasSizeLessThanOrEqualTo(16);
        });
    }

    @Test
    void byteBufferOverLimitIsNeverRetainedWithoutLogging() throws Exception {
        var client = new MockHttpServletResponse();
        var capture = new ResponseCapture(client);
        capture.enableCache(3);
        var buffer = ByteBuffer.wrap(new byte[]{0, 1, 2, 3, 4});
        buffer.position(1);
        capture.getOutputStream().write(buffer);
        assertThat(capture.completeBody()).isNull();
        assertThat(client.getContentAsByteArray()).containsExactly(1, 2, 3, 4);
    }
}
