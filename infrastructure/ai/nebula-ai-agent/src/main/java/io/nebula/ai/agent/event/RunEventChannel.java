package io.nebula.ai.agent.event;

import io.nebula.ai.agent.event.AgentEvent.Kind;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/** 编号归串行运行者，发送线程只有投递权，没有业务状态写权限。 */
public final class RunEventChannel implements AutoCloseable {
    public static final long SEQUENCE_BLOCK = EventPosition.SEQUENCE_BLOCK;
    public static final long MAX_SEQUENCE = EventPosition.MAX_SEQUENCE;
    public static final long MAX_REVISION = EventPosition.MAX_REVISION;
    public enum Delivery { DELIVERED, FAILED }
    public enum Reception { IGNORED, HINT, LOAD_SNAPSHOT }

    public record Metrics(long delivered, long failed, long droppedHints, long auditFailures,
                          boolean snapshotRequired, int queued) { }
    @FunctionalInterface public interface Sender { void send(AgentEvent event) throws Exception; }

    private final String runId;
    private final int capacity;
    private final Sender sender;
    private final BiConsumer<AgentEvent, Delivery> audit;
    private final ArrayDeque<AgentEvent> queue = new ArrayDeque<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private long revision;
    private long sequence;
    private AgentEvent pending;
    private AgentEvent committed;
    private boolean closed;
    private boolean inFlight;
    private long delivered;
    private long failed;
    private long droppedHints;
    private long auditFailures;
    private boolean snapshotRequired;

    public RunEventChannel(String runId, int capacity, Sender sender, BiConsumer<AgentEvent, Delivery> audit) {
        AgentEvent.requireId(runId);
        if (capacity < 1 || capacity > 1024) throw new IllegalArgumentException("INVALID_EVENT_CAPACITY");
        this.runId = runId; this.capacity = capacity;
        this.sender = Objects.requireNonNull(sender); this.audit = Objects.requireNonNull(audit);
        worker.execute(this::deliver);
    }

    public synchronized AgentEvent hint(String code) {
        requireOpen(); requireNoPending(); requireActive();
        AgentEvent event = new AgentEvent("1.0", runId, revision, Math.addExact(sequence, 1), Kind.HINT, null, code, null);
        sequence = event.sequence(); offer(event); return event;
    }

    /** 仅准备编号；必须连同快照原子提交，读回确认前不得发送。 */
    public synchronized AgentEvent prepareCommit(long nextRevision, String status) {
        requireOpen(); requireNoPending(); requireActive();
        if (nextRevision != Math.addExact(revision, 1)) throw new IllegalArgumentException("EVENT_REVISION_CONFLICT");
        pending = committedEvent(runId, nextRevision, status);
        sequence = pending.sequence(); return pending;
    }

    public static AgentEvent committedEvent(String runId, long revision, String status) {
        if (revision < 1 || revision > MAX_REVISION) throw new IllegalArgumentException("INVALID_EVENT_POSITION");
        return new AgentEvent("1.0", runId, revision, revision * SEQUENCE_BLOCK, Kind.SNAPSHOT_COMMITTED,
                status, null, runId + ":" + revision);
    }

    /** stored 必须来自受信存储读回；重复确认不产生新编号或额外投递。 */
    public synchronized void confirm(AgentEvent stored) {
        if (committed != null && committed.equals(stored)) return;
        if (pending == null || !pending.equals(stored)) throw new IllegalArgumentException("EVENT_COMMIT_NOT_CONFIRMED");
        committed = stored; revision = stored.revision(); pending = null;
        offer(stored);
    }

    /** 重连只读取当前已提交快照，不自动重放模型、工具或中间步骤。 */
    public synchronized void restoreAndReplay(AgentEvent stored) {
        requireNoPending();
        if (!runId.equals(stored.runId()) || stored.type() != Kind.SNAPSHOT_COMMITTED
                || committed != null && !committed.equals(stored)
                || committed == null && (sequence != 0 || revision != 0)) throw new IllegalArgumentException("EVENT_REPLAY_CONFLICT");
        committed = stored; revision = stored.revision(); sequence = Math.max(sequence, stored.sequence());
        offer(stored);
    }

    public synchronized Metrics metrics() { return new Metrics(delivered, failed, droppedHints, auditFailures, snapshotRequired, queue.size()); }

    public synchronized void awaitIdle(Duration timeout) throws InterruptedException {
        long start = System.nanoTime();
        while (inFlight || !queue.isEmpty()) {
            long left = timeout.toNanos() - (System.nanoTime() - start);
            if (left <= 0) throw new IllegalStateException("EVENT_DELIVERY_TIMEOUT");
            TimeUnit.NANOSECONDS.timedWait(this, left);
        }
    }

    private void requireOpen() { if (closed) throw new IllegalStateException("EVENT_CHANNEL_CLOSED"); }
    private void requireNoPending() { if (pending != null) throw new IllegalStateException("EVENT_COMMIT_PENDING"); }
    private void requireActive() {
        if (committed != null && !committed.status().equals("RUNNING")) throw new IllegalStateException("EVENT_RUN_TERMINAL");
    }
    private void offer(AgentEvent event) {
        if (closed || queue.size() == capacity) {
            if (event.type() == Kind.HINT) droppedHints++; else snapshotRequired = true;
            return;
        }
        queue.addLast(event); notifyAll();
    }

    private void deliver() {
        try {
            while (true) {
                AgentEvent event;
                synchronized (this) {
                    while (queue.isEmpty() && !closed) wait();
                    if (closed) return;
                    event = queue.removeFirst(); inFlight = true;
                }
                Delivery outcome;
                try { sender.send(event); outcome = Delivery.DELIVERED; }
                catch (Exception error) { outcome = Delivery.FAILED; }
                synchronized (this) {
                    if (outcome == Delivery.DELIVERED) delivered++;
                    else { failed++; if (event.type() == Kind.SNAPSHOT_COMMITTED) snapshotRequired = true; }
                }
                try { audit.accept(event, outcome); }
                catch (RuntimeException error) { synchronized (this) { auditFailures++; } }
                finally { synchronized (this) { inFlight = false; notifyAll(); } }
            }
        } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        finally { synchronized (this) { inFlight = false; notifyAll(); } }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (queue.stream().anyMatch(event -> event.type() == Kind.SNAPSHOT_COMMITTED)) snapshotRequired = true;
        queue.clear(); notifyAll(); worker.shutdownNow();
    }

    /** 消费者游标；任何新持久版本均从受权快照读取，不从提示事件构造报告。 */
    public static final class Cursor {
        private final String runId;
        private long revision;
        private long sequence;
        public Cursor(String runId) { AgentEvent.requireId(runId); this.runId = runId; }
        public Reception accept(AgentEvent event) {
            if (!runId.equals(event.runId())) throw new IllegalArgumentException("EVENT_RUN_MISMATCH");
            if (event.revision() < revision || event.sequence() <= sequence) return Reception.IGNORED;
            sequence = event.sequence();
            if (event.type() == Kind.SNAPSHOT_COMMITTED || event.revision() > revision) {
                revision = event.revision(); return Reception.LOAD_SNAPSHOT;
            }
            return Reception.HINT;
        }
    }
}
