package io.nebula.ai.agent.budget;

import java.util.Objects;
import java.util.function.LongSupplier;

/** 单次运行的统一预算；主模型、工具子调用和终稿预留共用同一账本。 */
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

    /** 一次模型尝试的最终计量依据；用于远端收据协议（D-2）与尝试账本。 */
    public enum Basis {
        /** 完整且自洽的有效收据，按实结算。 */
        ACTUAL,
        /** 收据不完整或不自洽，保守按上界与观测值取大。 */
        ESTIMATED,
        /** 已发送但没有收据（超时、异常、取消），按预留上界计量。 */
        UNKNOWN,
        /** 未实际发送（排队、校验失败），释放预留且不计成本。 */
        NOT_DISPATCHED
    }

    /**
     * 一次模型尝试的结算结果。{@code accepted=false} 表示收据迟到：许可已按上界保守结清，
     * 该收据不改写账本，也不触发重试。
     */
    public record Settlement(long tokenUpperBound, long chargedTokens, Basis basis, boolean accepted) {
        public Settlement {
            if (tokenUpperBound < 0 || chargedTokens < 0 || basis == null) throw new IllegalArgumentException("INVALID_SETTLEMENT");
        }
        public boolean estimated() { return basis == Basis.ESTIMATED || basis == Basis.UNKNOWN; }
    }

    /** 同一账本内某次工具调用的实耗，不通过全局计数差推算。 */
    public record AttemptUsage(int remoteRequests, int modelCalls, long chargedTokens, int estimatedAttempts) { }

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

    public boolean owns(ToolPermit permit) {
        return permit != null && permit.ledger() == this;
    }

    public boolean owns(ModelPermit permit) {
        return permit != null && permit.ledger() == this;
    }

    public synchronized void cancel() {
        stopReason = "CANCELLED";
    }

    public synchronized void requireCurrentResult(Purpose purpose) {
        check(purpose, false);
    }

    /** 适配器只能收窄此阶段的剩余时间，不得为每次调用重置运行截止。 */
    public synchronized long remainingMillis(Purpose purpose) {
        Objects.requireNonNull(purpose, "purpose");
        long until = purpose == Purpose.EXECUTION ? deadlines.execution() : deadlines.finalization();
        return Math.max(0, until - clock.getAsLong());
    }

    public synchronized void requireCommitTime() {
        if (clock.getAsLong() >= deadlines.commit()) throw failure("COMMIT_DEADLINE");
    }

    public synchronized long remainingCommitMillis() {
        return Math.max(0, deadlines.commit() - clock.getAsLong());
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
        return new ModelPermit(purpose, tokenUpperBound, usesFinal, null);
    }

    /** 模型提出的调用先计数；即使随后因权限或参数被拒绝，也不能无限提出。 */
    public synchronized ToolPermit proposal() {
        check(Purpose.EXECUTION, true);
        if (tools >= limits.tools()) throw failure("TOOL_LIMIT");
        tools++;
        return new ToolPermit();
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
        Objects.requireNonNull(purpose, "purpose");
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
        private int remoteAttempts;
        private int modelAttempts;
        private long consumedTokens;
        private int estimatedModelAttempts;
        private boolean planned;
        private final java.util.Set<ModelPermit> activeModels = new java.util.HashSet<>();
        private boolean closed;

        private ToolPermit() { }

        private ToolPermit(Cost cost) {
            remainingRemote = cost.remote();
            remainingModels = cost.models();
            remainingTokens = cost.tokens();
            planned = true;
        }

        public void plan(Cost cost) {
            synchronized (ExecutionBudget.this) {
                requireOpen();
                Objects.requireNonNull(cost);
                if (planned) throw failure("PERMIT_ALREADY_PLANNED");
                check(Purpose.EXECUTION, true);
                requireCapacity(cost.models(), cost.remote(), cost.tokens(), finalReserved ? 1 : 0,
                        finalReserved ? limits.finalTokens() : 0);
                reservedModels += cost.models();
                reservedRemote += cost.remote();
                reservedTokens += cost.tokens();
                remainingRemote = cost.remote();
                remainingModels = cost.models();
                remainingTokens = cost.tokens();
                planned = true;
            }
        }

        public AttemptUsage usage() {
            synchronized (ExecutionBudget.this) {
                return new AttemptUsage(remoteAttempts, modelAttempts, consumedTokens, estimatedModelAttempts);
            }
        }

        private ExecutionBudget ledger() { return ExecutionBudget.this; }

        /** 强制终止并结算全部子调用；普通 close 只释放尚未分配的预留。 */
        public void abort() {
            synchronized (ExecutionBudget.this) {
                java.util.List.copyOf(activeModels).forEach(ModelPermit::close);
                close();
            }
        }

        public void remoteAttempt() {
            synchronized (ExecutionBudget.this) {
                requirePlanned();
                check(Purpose.EXECUTION, true);
                if (remainingRemote == 0) throw failure("TOOL_PLAN_EXHAUSTED");
                remainingRemote--;
                reservedRemote--;
                remote++;
                remoteAttempts++;
            }
        }

        public ModelPermit model(long upperBound) {
            synchronized (ExecutionBudget.this) {
                requirePlanned();
                requireTokens(upperBound);
                check(Purpose.EXECUTION, true);
                if (remainingModels == 0 || upperBound > remainingTokens) throw failure("TOOL_PLAN_EXHAUSTED");
                remainingModels--;
                remainingTokens -= upperBound;
                // 已在工具获准时预留，不再向总账重复扣预留。
                var permit = new ModelPermit(Purpose.EXECUTION, upperBound, false, this);
                activeModels.add(permit);
                return permit;
            }
        }

        private void requireOpen() {
            if (closed) throw failure("PERMIT_CLOSED");
        }

        private void requirePlanned() {
            requireOpen();
            if (!planned) throw failure("PERMIT_NOT_PLANNED");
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
        private final ToolPermit owner;
        private boolean started;
        private boolean closed;
        private Settlement settlement;

        private ModelPermit(Purpose purpose, long upperBound, boolean usesFinal, ToolPermit owner) {
            this.purpose = purpose;
            this.upperBound = upperBound;
            this.usesFinal = usesFinal;
            this.owner = owner;
        }

        private ExecutionBudget ledger() { return ExecutionBudget.this; }
        public Purpose purpose() { return purpose; }
        public boolean isStarted() { synchronized (ExecutionBudget.this) { return started; } }
        public long tokenUpperBound() { return upperBound; }
        /** 许可结清前为 null；结清后固定不变，迟到收据不会改写它。 */
        public Settlement settlement() { synchronized (ExecutionBudget.this) { return settlement; } }

        /** 紧邻实际发送执行；排队/校验失败不计为远端尝试。 */
        public void start() {
            synchronized (ExecutionBudget.this) {
                if (closed || started) throw failure("PERMIT_STATE");
                check(purpose, true);
                reservedModels--;
                models++;
                started = true;
                if (owner != null) owner.modelAttempts++;
            }
        }

        /**
         * 提交远端收据。未发送即结算是编程错误（PERMIT_STATE）；已按收据结清后再次提交视为重复收据
         * 并拒绝（RECEIPT_DUPLICATE）；许可已因超时、异常或取消按上界结清后到达的收据是迟到收据，
         * 返回 {@code accepted=false} 的结算且账本保持不变。
         */
        public Settlement settle(Usage usage) {
            synchronized (ExecutionBudget.this) {
                if (!started) throw failure("PERMIT_STATE");
                if (closed) {
                    if (settlement.basis() == Basis.UNKNOWN) return new Settlement(upperBound, settlement.chargedTokens(), Basis.UNKNOWN, false);
                    throw failure("RECEIPT_DUPLICATE");
                }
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
                finish(charge, estimated ? Basis.ESTIMATED : Basis.ACTUAL);
                if (inconsistent || observed > upperBound) {
                    stopReason = "TOKEN_BOUND_VIOLATION";
                    throw failure(stopReason);
                }
                return settlement;
            }
        }

        private boolean nonnegative(Long value) {
            return value == null || value >= 0;
        }

        private void finish(long charge, Basis basis) {
            boolean estimated = basis != Basis.ACTUAL;
            closed = true;
            settlement = new Settlement(upperBound, charge, basis, true);
            reservedTokens -= upperBound;
            try {
                chargedTokens = Math.addExact(chargedTokens, charge);
            } catch (ArithmeticException overflow) {
                chargedTokens = Long.MAX_VALUE;
                stopReason = "TOKEN_BOUND_VIOLATION";
            }
            if (estimated) estimatedAttempts++;
            if (owner != null) {
                owner.activeModels.remove(this);
                try {
                    owner.consumedTokens = Math.addExact(owner.consumedTokens, charge);
                } catch (ArithmeticException overflow) {
                    owner.consumedTokens = Long.MAX_VALUE;
                }
                if (estimated) owner.estimatedModelAttempts++;
            }
        }

        @Override
        public void close() {
            synchronized (ExecutionBudget.this) {
                if (closed) return;
                if (started) {
                    // 超时、异常或取消后无法取得 usage，仍按预留上界计量。
                    finish(upperBound, Basis.UNKNOWN);
                } else {
                    closed = true;
                    settlement = new Settlement(upperBound, 0, Basis.NOT_DISPATCHED, true);
                    reservedModels--;
                    reservedTokens -= upperBound;
                    if (owner != null) owner.activeModels.remove(this);
                    if (usesFinal) finalReserved = true;
                }
            }
        }
    }
}
