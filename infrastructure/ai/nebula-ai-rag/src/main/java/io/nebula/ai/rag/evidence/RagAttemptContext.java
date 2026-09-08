package io.nebula.ai.rag.evidence;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** 单路请求的局部截止、取消与实际尝试计量；适配器在每次真实发送前调用 beforeRemote。 */
public final class RagAttemptContext {
    private final RagExecutionContext parent;
    private final RagCancellation local;
    private final long deadline;
    private final int maxResponseBytes;
    private final AtomicInteger attempts;

    RagAttemptContext(RagExecutionContext parent, RagCancellation local, long deadline,
                      int maxResponseBytes, AtomicInteger attempts) {
        this.parent = parent;
        this.local = local;
        this.deadline = deadline;
        this.maxResponseBytes = maxResponseBytes;
        this.attempts = attempts;
    }

    public long remainingNanos() { return Math.max(0, deadline - parent.nanoClock().getAsLong()); }
    public int maxResponseBytes() { return maxResponseBytes; }
    public RagCancellation.Registration onCancel(Runnable closeResource) { return local.onCancel(closeResource); }

    public void beforeRemote() throws InterruptedException, TimeoutException {
        requireActive();
        parent.remoteAttempt().run();
        attempts.incrementAndGet();
    }

    public void requireActive() throws InterruptedException, TimeoutException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (parent.cancellation().isCancelled() || local.isCancelled()) throw new CancellationException();
        if (remainingNanos() == 0) throw new TimeoutException();
    }

    /** 有界接收原始响应并关闭流；最多多读一个字节判断超限，不先无界下载再裁剪。 */
    public byte[] readResponse(InputStream response) throws IOException, InterruptedException, TimeoutException {
        Objects.requireNonNull(response);
        try (response; var registration = onCancel(() -> closeQuietly(response))) {
            var output = new ByteArrayOutputStream(Math.min(maxResponseBytes, 8_192));
            byte[] buffer = new byte[Math.min(maxResponseBytes + 1, 8_192)];
            while (true) {
                requireActive();
                int count = response.read(buffer, 0, Math.min(buffer.length, maxResponseBytes - output.size() + 1));
                requireActive();
                if (count < 0) return output.toByteArray();
                if (count == 0) throw new IOException("SOURCE_READ_STALLED");
                if (output.size() + count > maxResponseBytes) throw new IllegalStateException("RESPONSE_LIMIT");
                output.write(buffer, 0, count);
            }
        }
    }

    private static void closeQuietly(InputStream response) {
        try { response.close(); }
        catch (IOException ignored) { /* 关闭失败不妨碍取消其他资源。 */ }
    }
}
