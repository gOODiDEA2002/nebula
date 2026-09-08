package io.nebula.verification;

import java.util.Objects;
import java.util.function.LongSupplier;

/** F0 计量契约夹具；不属于生产公共 API，不负责模型或来源调度。 */
public final class ExecutionBudget {
    public enum Purpose { EXECUTION, FINALIZATION }

    public record Limits(int models, int tools, int remote, long tokens, long finalTokens) {
        public Limits {
            if (models < 1 || tools < 0 || remote < 0 || tokens < 1 || finalTokens < 1 || finalTokens > tokens) {
                throw new IllegalArgumentException("INVALID_LIMITS");
            }
        }
    }

    public record Deadlines(long execution, long finalization, long commit, long minimumStart) {
        public Deadlines {
            if (execution < 0 || execution >= finalization || finalization >= commit || minimumStart < 1) {
                throw new IllegalArgumentException("INVALID_DEADLINES");
            }
        }
    }

    public record Cost(int remote, int models, long tokens) {
        public Cost {
            if (remote < 0 || models < 0 || tokens < 0 || (models == 0 && tokens != 0)
                    || (models > 0 && tokens < models)) {
                throw new IllegalArgumentException("INVALID_COST");
            }
        }
    }

    public record Usage(Long input, Long output, Long total) { }

    public record Snapshot(int models, int tools, int remote, int reservedModels, int reservedRemote,
                    long chargedTokens, long reservedTokens, boolean finalReserved,
                    int estimatedAttempts, String stopReason) { }

    private final Limits limits;
    private final Deadlines deadlines;
    private final LongSupplier clock;
    private int models;
    private int tools;
    private int remote;
    private int reservedModels;
    private int reservedRemote;
    private long chargedTokens;
    private long reservedTokens;
    private boolean finalReserved = true;
    private int estimatedAttempts;
    private String stopReason;

    public ExecutionBudget(Limits limits, Deadlines deadlines, LongSupplier monotonicMillis) {
        this.limits = Objects.requireNonNull(limits);
        this.deadlines = Objects.requireNonNull(deadlines);
        this.clock = Objects.requireNonNull(monotonicMillis);
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(models, tools, remote, reservedModels, reservedRemote, chargedTokens,
                reservedTokens, finalReserved, estimatedAttempts, stopReason);
    }

    public Limits limits() { return limits; }
    public Deadlines deadlines() { return deadlines; }

    public synchronized void cancel() {
        stopReason = "CANCELLED";
    }

    public synchronized void requireCurrentResult(Purpose purpose) {
        check(purpose, false);
    }

    /** 适配器只能收窄此阶段的剩余时间，不得为每次调用重置运行截止。 */
    public synchronized long remainingMillis(Purpose purpose) {
        long until = purpose == Purpose.EXECUTION ? deadlines.execution() : deadlines.finalization();
        return Math.max(0, until - clock.getAsLong());
    }

    public synchronized void requireCommitTime() {
        if (clock.getAsLong() >= deadlines.commit()) throw failure("COMMIT_DEADLINE");
    }

    public synchronized ModelPermit model(Purpose purpose, long tokenUpperBound) {
        requireTokens(tokenUpperBound);
        check(purpose, true);
        boolean usesFinal = purpose == Purpose.FINALIZATION && finalReserved;
        int protectedModels = finalReserved && !usesFinal ? 1 : 0;
        long protectedTokens = finalReserved && !usesFinal ? limits.finalTokens() : 0;
        requireCapacity(1, 0, tokenUpperBound, protectedModels, protectedTokens);
        reservedModels++;
        reservedTokens += tokenUpperBound;
        if (usesFinal) finalReserved = false;
        return new ModelPermit(purpose, tokenUpperBound, usesFinal);
    }

    public synchronized ToolPermit tool(Cost cost) {
        Objects.requireNonNull(cost);
        check(Purpose.EXECUTION, true);
        if (tools >= limits.tools()) throw failure("TOOL_LIMIT");
        requireCapacity(cost.models(), cost.remote(), cost.tokens(), finalReserved ? 1 : 0,
                finalReserved ? limits.finalTokens() : 0);
        tools++;
        reservedModels += cost.models();
        reservedRemote += cost.remote();
        reservedTokens += cost.tokens();
        return new ToolPermit(cost);
    }

    private void requireCapacity(int modelCount, int remoteCount, long tokenCount,
                                 int protectedModels, long protectedTokens) {
        if ((long) models + reservedModels + modelCount + protectedModels > limits.models()) {
            throw failure("MODEL_LIMIT");
        }
        if ((long) remote + reservedRemote + remoteCount > limits.remote()) throw failure("REMOTE_LIMIT");
        // 用剩余额度相减，拒绝溢出；结算越界之后禁止继续执行。
        long available = limits.tokens() - chargedTokens;
        if (available < 0 || reservedTokens > available || protectedTokens > available - reservedTokens
                || tokenCount > available - reservedTokens - protectedTokens) throw failure("TOKEN_LIMIT");
    }

    private void check(Purpose purpose, boolean starting) {
        if (stopReason != null) throw failure(stopReason);
        long until = purpose == Purpose.EXECUTION ? deadlines.execution() : deadlines.finalization();
        long now = clock.getAsLong();
        if (now >= until || (starting && until - now < deadlines.minimumStart())) throw failure("DEADLINE");
    }

    private static void requireTokens(long upperBound) {
        if (upperBound < 1) throw new IllegalArgumentException("INVALID_TOKEN_BOUND");
    }

    static IllegalStateException failure(String code) {
        return new IllegalStateException(code);
    }

    public final class ToolPermit implements AutoCloseable {
        private int remainingRemote;
        private int remainingModels;
        private long remainingTokens;
        private boolean closed;

        private ToolPermit(Cost cost) {
            remainingRemote = cost.remote();
            remainingModels = cost.models();
            remainingTokens = cost.tokens();
        }

        public void remoteAttempt() {
            synchronized (ExecutionBudget.this) {
                requireOpen();
                check(Purpose.EXECUTION, true);
                if (remainingRemote == 0) throw failure("TOOL_PLAN_EXHAUSTED");
                remainingRemote--;
                reservedRemote--;
                remote++;
            }
        }

        public ModelPermit model(long upperBound) {
            synchronized (ExecutionBudget.this) {
                requireOpen();
                requireTokens(upperBound);
                check(Purpose.EXECUTION, true);
                if (remainingModels == 0 || upperBound > remainingTokens) throw failure("TOOL_PLAN_EXHAUSTED");
                remainingModels--;
                remainingTokens -= upperBound;
                // 已在工具获准时预留，不再向总账重复扣预留。
                return new ModelPermit(Purpose.EXECUTION, upperBound, false);
            }
        }

        private void requireOpen() {
            if (closed) throw failure("PERMIT_CLOSED");
        }

        @Override
        public void close() {
            synchronized (ExecutionBudget.this) {
                if (closed) return;
                closed = true;
                reservedRemote -= remainingRemote;
                reservedModels -= remainingModels;
                reservedTokens -= remainingTokens;
                remainingRemote = 0;
                remainingModels = 0;
                remainingTokens = 0;
            }
        }
    }

    public final class ModelPermit implements AutoCloseable {
        private final Purpose purpose;
        private final long upperBound;
        private final boolean usesFinal;
        private boolean started;
        private boolean closed;

        private ModelPermit(Purpose purpose, long upperBound, boolean usesFinal) {
            this.purpose = purpose;
            this.upperBound = upperBound;
            this.usesFinal = usesFinal;
        }

        /** 紧邻实际发送执行；排队/校验失败不计为远端尝试。 */
        public void start() {
            synchronized (ExecutionBudget.this) {
                if (closed || started) throw failure("PERMIT_STATE");
                check(purpose, true);
                reservedModels--;
                models++;
                started = true;
            }
        }

        public void settle(Usage usage) {
            synchronized (ExecutionBudget.this) {
                if (closed || !started) throw failure("PERMIT_STATE");
                boolean valid = usage != null && nonnegative(usage.input()) && nonnegative(usage.output())
                        && nonnegative(usage.total());
                boolean complete = valid && usage.input() != null && usage.output() != null && usage.total() != null;
                long observed = 0;
                boolean inconsistent = !valid && usage != null;
                try {
                    if (valid) {
                        long components = Math.addExact(Objects.requireNonNullElse(usage.input(), 0L),
                                Objects.requireNonNullElse(usage.output(), 0L));
                        observed = Math.max(components, Objects.requireNonNullElse(usage.total(), components));
                        inconsistent = complete && usage.total() != null && usage.total() < components;
                    }
                } catch (ArithmeticException overflow) {
                    observed = Long.MAX_VALUE;
                    inconsistent = true;
                }
                boolean estimated = !complete || inconsistent;
                long charge = estimated ? Math.max(upperBound, observed) : observed;
                finish(charge, estimated);
                if (inconsistent || observed > upperBound) {
                    stopReason = "TOKEN_BOUND_VIOLATION";
                    throw failure(stopReason);
                }
            }
        }

        private boolean nonnegative(Long value) {
            return value == null || value >= 0;
        }

        private void finish(long charge, boolean estimated) {
            closed = true;
            reservedTokens -= upperBound;
            try {
                chargedTokens = Math.addExact(chargedTokens, charge);
            } catch (ArithmeticException overflow) {
                chargedTokens = Long.MAX_VALUE;
                stopReason = "TOKEN_BOUND_VIOLATION";
            }
            if (estimated) estimatedAttempts++;
        }

        @Override
        public void close() {
            synchronized (ExecutionBudget.this) {
                if (closed) return;
                if (started) {
                    // 超时、异常或取消后无法取得 usage，仍按预留上界计量。
                    finish(upperBound, true);
                } else {
                    closed = true;
                    reservedModels--;
                    reservedTokens -= upperBound;
                    if (usesFinal) finalReserved = true;
                }
            }
        }
    }
}
