package io.nebula.web.filter;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpEntity;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;
import org.springframework.web.util.WebUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.util.Locale;

/**
 * 日志和缓存共享的透传响应。原始流始终负责发送，副本从不写回客户端。
 * 日志保留有限前缀，缓存超过上限立即放弃整份副本。
 */
public final class ResponseCapture extends HttpServletResponseWrapper {

    private final byte[] singleByte = new byte[1];
    private int previewLimit;
    private int cacheLimit;
    private ByteArrayOutputStream preview;
    private ByteArrayOutputStream cache;
    private ServletOutputStream stream;
    private PrintWriter writer;
    private OutputStreamWriter encoder;
    private boolean started;
    private volatile boolean disabled;
    private Runnable completion;

    ResponseCapture(HttpServletResponse response) {
        super(response);
    }

    public static ResponseCapture find(HttpServletResponse response) {
        return WebUtils.getNativeResponse(response, ResponseCapture.class);
    }

    /** 文件和流式返回值可能没有 Content-Disposition，控制器匹配后即可跳过副本。 */
    public static boolean isStreaming(Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return handler instanceof ResourceHttpRequestHandler;
        }
        Class<?> type = method.getMethod().getReturnType();
        if (HttpEntity.class.isAssignableFrom(type)) {
            type = ResolvableType.forMethodReturnType(method.getMethod(), method.getBeanType())
                    .as(HttpEntity.class).getGeneric(0).resolve(Object.class);
        }
        return Resource.class.isAssignableFrom(type) || ResourceRegion.class.isAssignableFrom(type)
                || StreamingResponseBody.class.isAssignableFrom(type) || ResponseBodyEmitter.class.isAssignableFrom(type);
    }

    void enablePreview(int limit) {
        previewLimit = limit;
        preview = new ByteArrayOutputStream();
    }

    public void enableCache(int limit) {
        if (!started && stream == null && writer == null && !disabled && !isCommitted() && limit > 0) {
            cacheLimit = limit;
            cache = new ByteArrayOutputStream();
        }
    }

    public void whenComplete(Runnable action) {
        if (!disabled && cache != null) {
            completion = action;
        }
    }

    void finish() {
        if (disabled || completion == null || cache == null) {
            return;
        }
        // 控制器不一定主动刷新，发布副本前检查 PrintWriter 吞掉的写错误。
        if (writer != null && writer.checkError()) {
            discard();
            return;
        }
        completion.run();
        completion = null;
    }

    public void discard() {
        // 异步执行的线程此时可能已经在写响应，只发出停止采集的信号。
        disabled = true;
    }

    public byte[] preview() {
        return !disabled && preview != null && RequestLoggingFilter.isText(getContentType()) && !excluded()
                ? preview.toByteArray() : null;
    }

    public byte[] completeBody() {
        if (disabled || cache == null || excluded()) {
            return null;
        }
        String length = getHeader("Content-Length");
        if (length != null && !length.equals(Integer.toString(cache.size()))) {
            return null;
        }
        return cache.toByteArray();
    }

    private boolean excluded() {
        String type = getContentType();
        String media = type == null ? "" : type.toLowerCase(Locale.ROOT);
        return containsHeader("Content-Disposition") || containsHeader("Content-Encoding")
                || media.startsWith("text/event-stream") || media.startsWith("application/octet-stream");
    }

    private boolean copying() {
        if (disabled || (preview == null && cache == null)) {
            return false;
        }
        if (!started) {
            started = true;
            if (excluded()) {
                discard();
                return false;
            } else if (preview != null && !RequestLoggingFilter.isText(getContentType())) {
                preview = null;
            }
        }
        return cache != null || (preview != null && preview.size() < previewLimit);
    }

    private void capture(int value) {
        singleByte[0] = (byte) value;
        capture(singleByte, 0, 1);
    }

    private void capture(byte[] bytes, int offset, int length) {
        if (preview != null) {
            preview.write(bytes, offset, Math.min(length, previewLimit - preview.size()));
        }
        if (cache != null) {
            // MVC 完成后才追加的内容属于外层过滤器，再次命中时仍会执行，避免重复缓存。
            if (completion != null || length > cacheLimit - cache.size()) {
                cache = null;
            } else {
                cache.write(bytes, offset, length);
            }
        }
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
        if (stream == null) {
            ServletOutputStream target = super.getOutputStream();
            stream = !disabled && (preview != null || cache != null) ? new TeeStream(target) : target;
        }
        return stream;
    }

    @Override
    public PrintWriter getWriter() throws IOException {
        if (writer == null) {
            PrintWriter target = super.getWriter();
            if (disabled || (preview == null && cache == null)) {
                writer = target;
            } else {
                TeeWriter tee = new TeeWriter(target);
                writer = new PrintWriter(tee) {
                    @Override
                    public boolean checkError() {
                        return super.checkError() || tee.failed;
                    }
                };
            }
        }
        return writer;
    }

    @Override
    public void flushBuffer() throws IOException {
        send(super::flushBuffer);
    }

    @Override
    public void resetBuffer() {
        super.resetBuffer();
        clearCopies();
    }

    @Override
    public void reset() {
        super.reset();
        stream = null;
        writer = null;
        clearCopies();
    }

    private void clearCopies() {
        started = false;
        encoder = null;
        completion = null;
        if (!disabled) {
            preview = previewLimit > 0 ? new ByteArrayOutputStream() : null;
            cache = cacheLimit > 0 ? new ByteArrayOutputStream() : null;
        }
    }

    @FunctionalInterface
    private interface WriteOperation {
        void execute() throws IOException;
    }

    private void send(WriteOperation operation) throws IOException {
        try {
            operation.execute();
        } catch (IOException | RuntimeException e) {
            discard();
            throw e;
        }
    }

    private final class TeeStream extends ServletOutputStream {
        private final ServletOutputStream target;

        private TeeStream(ServletOutputStream target) {
            this.target = target;
        }

        @Override
        public void write(int b) throws IOException {
            send(() -> target.write(b));
            if (copying()) {
                capture(b);
            }
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            send(() -> target.write(bytes, offset, length));
            if (copying()) {
                capture(bytes, offset, length);
            }
        }

        @Override
        public void write(ByteBuffer buffer) throws IOException {
            if (copying()) {
                if (cache != null && buffer.remaining() > cacheLimit - cache.size()) {
                    cache = null;
                }
                if (copying()) {
                    int limit = cache != null ? cacheLimit - cache.size() : previewLimit - preview.size();
                    byte[] bytes = new byte[Math.min(limit, buffer.remaining())];
                    buffer.duplicate().get(bytes);
                    capture(bytes, 0, bytes.length);
                }
            }
            send(() -> target.write(buffer));
        }

        @Override
        public void flush() throws IOException {
            send(target::flush);
        }

        @Override
        public void close() throws IOException {
            send(target::close);
        }

        @Override
        public boolean isReady() {
            return target.isReady();
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            discard();
            target.setWriteListener(listener);
        }
    }

    // 保留容器的 Writer、编码锁定与 flush 语义，只对副本编码，避免按完整字符串分配字节数组。
    private final class TeeWriter extends Writer {
        private final PrintWriter target;
        private boolean failed;

        private TeeWriter(PrintWriter target) {
            this.target = target;
        }

        @Override
        public void write(char[] chars, int off, int len) throws IOException {
            target.write(chars, off, len);
            if (copying()) {
                mirror(CharBuffer.wrap(chars, off, len));
            }
        }

        @Override
        public void write(String text, int off, int len) throws IOException {
            target.write(text, off, len);
            if (copying()) {
                mirror(CharBuffer.wrap(text, off, off + len));
            }
        }

        private void mirror(CharBuffer chars) throws IOException {
            if (encoder == null) {
                encoder = new OutputStreamWriter(new OutputStream() {
                    @Override
                    public void write(int b) {
                        capture(b);
                    }

                    @Override
                    public void write(byte[] bytes, int off, int len) {
                        capture(bytes, off, len);
                    }
                }, getCharacterEncoding());
            }
            while (chars.hasRemaining() && copying()) {
                int count = Math.min(chars.remaining(), 2048);
                encoder.append(chars.slice(chars.position(), count));
                encoder.flush();
                chars.position(chars.position() + count);
            }
        }

        @Override
        public void flush() {
            // PrintWriter 吞掉写异常，checkError 会刷新底层流并返回错误状态。
            if (target.checkError()) {
                failed = true;
                discard();
            }
        }

        @Override
        public void close() {
            target.close();
            flush();
        }
    }
}
