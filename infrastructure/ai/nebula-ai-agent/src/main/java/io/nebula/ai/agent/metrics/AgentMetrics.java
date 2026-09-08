package io.nebula.ai.agent.metrics;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.SourceExecutionPool;

/**
 * Agent 运行时指标端口（NB-08，实现文档 §9）。
 * <p>
 * 内部端口：消费方从 {@code MeterRegistry} 读指标，不实现本接口。抽成端口只为把 Micrometer 挡在执行代码之外，
 * 缺 Micrometer 时装配 {@link NoopAgentMetrics}。全部参数都是有限枚举或计量值；runId、企业标识、提示词、
 * 来源正文和凭证不得作为任何参数传入，实现层也只接受白名单内的标签值。
 */
public interface AgentMetrics {
    /** 运行阶段：MODEL 主模型轮次；TOOL 工具执行；COMMIT 快照提交；RECOVERY 过期收尾。 */
    enum Stage { MODEL, TOOL, COMMIT, RECOVERY }

    /** 资源池角色，与自动配置的三个池 Bean 一一对应。 */
    enum PoolRole { MODEL, SOURCE, RAG }

    /**
     * 一次 execute 结束。
     *
     * @param status        已确认终态（COMPLETED、PARTIAL、FAILED、CANCELLED、CLARIFIED）；存储未确认时为 UNCONFIRMED，
     *                      运行尚未持久化即被拒绝（请求、任务绑定或初始化非法）时为 REJECTED
     * @param reused        是否为幂等命中并复用已有终态
     * @param durationNanos 从进入 execute 到返回的耗时
     */
    void recordRun(String status, boolean reused, long durationNanos);

    /**
     * 一次模型尝试结清。
     *
     * @param purpose       EXECUTION 或 FINALIZATION
     * @param settlement    结算结果；{@code basis} 区分实结算、估算、无收据与未发送
     * @param durationNanos 从进入执行器到结清的耗时
     */
    void recordModelAttempt(ExecutionBudget.Purpose purpose, ExecutionBudget.Settlement settlement, long durationNanos);

    /**
     * 一次工具调用结束。
     *
     * @param status        结果状态（OK、EMPTY、PARTIAL、DENIED、SCOPE_REJECTED、FAILED、TIMED_OUT、CANCELLED）
     * @param errorCode     失败码；成功时为 null。只接受执行器定义的固定码
     * @param dispatched    来源是否被实际调用
     * @param durationNanos 从预检到结果可交付的耗时
     */
    void recordToolCall(String status, String errorCode, boolean dispatched, long durationNanos);

    /**
     * 来源自报失败（收据状态在 FAILURES 内）。
     *
     * @param status 来源收据状态
     */
    void recordSourceFailure(String status);

    /**
     * 一次快照提交结束。
     *
     * @param outcome       COMMITTED、CONFLICT、UNCONFIRMED、ACK_MISMATCH、POSITION_MISMATCH、COMMIT_DEADLINE
     * @param durationNanos 提交耗时
     */
    void recordCommit(String outcome, long durationNanos);

    /**
     * 预算拒绝。
     *
     * @param stage 发生阶段（MODEL、TOOL 或 COMMIT）
     * @param code  预算码（MODEL_LIMIT、TOOL_LIMIT、REMOTE_LIMIT、TOKEN_LIMIT、DEADLINE、CANCELLED、
     *              TOOL_PLAN_EXHAUSTED、TOKEN_BOUND_VIOLATION、CONTEXT_LIMIT、COMMIT_DEADLINE）
     */
    void recordBudgetRejection(Stage stage, String code);

    /**
     * 有界池拒绝提交（队列已满或池已关闭）。
     *
     * @param role 池角色
     */
    void recordPoolRejection(PoolRole role);

    /**
     * 尝试账本结清写入失败；执行器吞掉异常后只在此计数。
     */
    void recordLedgerSettleFailure();

    /**
     * 一次过期收尾结束。
     *
     * @param outcome       FINALIZED、NOOP、CONFLICT、UNCONFIRMED
     * @param expiredUnfinalized 该运行已过期但本次没有落下终态（冲突或未确认）
     * @param durationNanos 收尾耗时
     */
    void recordRecovery(String outcome, boolean expiredUnfinalized, long durationNanos);

    /**
     * 登记资源池，实现层可暴露活跃数、排队数与关闭状态。返回句柄在池释放时注销对应指标。
     *
     * @param role 池角色
     * @param pool 池对象
     * @return 注销句柄；Noop 返回空操作
     */
    AutoCloseable registerPool(PoolRole role, SourceExecutionPool pool);
}
