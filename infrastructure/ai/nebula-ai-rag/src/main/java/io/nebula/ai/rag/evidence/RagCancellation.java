package io.nebula.ai.rag.evidence;

/** 调用方提供取消能力；注册与取消竞争时必须执行回调，关闭注册不得取消父调用。 */
public interface RagCancellation {
    boolean isCancelled();
    Registration onCancel(Runnable action);

    @FunctionalInterface
    interface Registration extends AutoCloseable {
        @Override void close();
    }
}
