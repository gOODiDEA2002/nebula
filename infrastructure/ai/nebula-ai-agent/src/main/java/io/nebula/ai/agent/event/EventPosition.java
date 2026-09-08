package io.nebula.ai.agent.event;

/** 每个持久版本保留一个事件区间，所有值均可由 JavaScript 整数精确表示。 */
public final class EventPosition {
    public static final long SEQUENCE_BLOCK = 1L << 20;
    public static final long MAX_SEQUENCE = (1L << 53) - 1;
    public static final long MAX_REVISION = MAX_SEQUENCE / SEQUENCE_BLOCK;

    private EventPosition() { }

    public static long committedSequence(long revision) {
        if (revision < 0 || revision > MAX_REVISION) throw new IllegalArgumentException("INVALID_EVENT_REVISION");
        return revision * SEQUENCE_BLOCK;
    }
}
