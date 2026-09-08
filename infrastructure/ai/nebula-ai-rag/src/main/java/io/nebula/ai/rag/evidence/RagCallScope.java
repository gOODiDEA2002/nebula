package io.nebula.ai.rag.evidence;

/** 有界执行端口；等待计入截止，异常关闭局部资源，迟到值不得返回给调用方。 */
public interface RagCallScope {
    <T> T call(RagCancellation parent, long deadlineNanos, Call<T> action) throws Exception;

    @FunctionalInterface
    interface Call<T> {
        T execute(RagCancellation local) throws Exception;
    }
}
