# Nebula Agent 远端收据协议与持久尝试账本验收（NB-03 / NB-D04）

2026-09-07，源码基线 `58ebd3f0`，变更未提交。依据：[实现文档](../../design/agent-framework-implementation.md) §6、§9.1，SIA 任务清单 N2（D-2 五条规则）。消费方：SIA `source-insight-llm`（设计 33 §13.4 NB-03 ↔ SIA-D04）。

## 1. 决定

### D-2 五条规则的落点

| 规则 | 实现 |
|---|---|
| 调用前预留上限 | `ExecutionBudget.model(purpose, upper)` / `ToolPermit.model(upper)` 不变：预留失败即 `MODEL_LIMIT`/`TOKEN_LIMIT`，不派发 |
| 有效收据按实结算 | `ModelPermit.settle(Usage)` 返回 `Settlement(tokenUpperBound, chargedTokens, basis=ACTUAL, accepted=true)`；供应商只报总量时 `basis=ESTIMATED` |
| 缺收据保守扣上限并标明估算 | 已启动的许可 `close()` 按上界结算，`basis=UNKNOWN`；`estimatedAttempts` 继续同时计 ESTIMATED 与 UNKNOWN，`runSnapshot-1.0.json` 不变 |
| 重复/越界拒绝 | 已按实结算后再次 settle 抛 `RECEIPT_DUPLICATE`；`observed > upperBound` 或前后不一致抛 `TOKEN_BOUND_VIOLATION` 并终止运行 |
| 迟到收据不触发重试也不改写终态 | 保守关闭后到达的收据返回 `accepted=false`，账本不改、许可不重开、不重试 |

新增 `ExecutionBudget.Basis { ACTUAL, ESTIMATED, UNKNOWN, NOT_DISPATCHED }` 与 `ExecutionBudget.Settlement`；未启动即关闭的许可结算为 `NOT_DISPATCHED`、扣费 0。

### NB-D04：崩溃窗口用持久尝试账本兜底

新增第八个必需应用端口 `io.nebula.ai.agent.api.AgentAttemptLedger`：

- `opened(Attempt)` 必须在返回前持久化；抛异常时执行器抛 `IllegalStateException("ATTEMPT_LEDGER_UNAVAILABLE", cause)`，不派发模型，预留立即释放。
- `settled(Attempt, Settlement, Instant)` 尽力而为，异常被执行器吞掉（N6 用指标计数）。
- 只有 opened 没有 settled 的记录，其成本按 `tokenUpperBound` 计，永不为零。
- `Attempt` 只含 runId、executionId、attemptId、profileId、model、purpose、tokenUpperBound、openedAt；不含用户 Token 或提示内容。

`AgentModelExecutor` 构造器改为 `(gateway, meter, modelPool, ledger)`，三参数构造器删除；`AgentRuntimeConfiguration` 的执行器 Bean 注入该端口，装配检查要求唯一实现。

### 模型 Token 上界档案要求

`AgentModelProfile` 准入上限：`contextTokenLimit <= 8_388_608`、`maxOutputTokens <= 1_048_576`、`timeout <= 30 分钟`，超限抛 `INVALID_MODEL_PROFILE`。目的是保证每次预留上界有限，不允许用「无限档案」绕过预算。

## 2. 变更文件

| 位置 | 变更 |
|---|---|
| agent `budget/ExecutionBudget.java` | Basis/Settlement；`ModelPermit.settle` 返回结算并区分重复/迟到；`close()` 分启动前后 |
| agent `api/AgentAttemptLedger.java` | 新增端口与协议 Javadoc |
| agent `context/AgentModelExecutor.java` | 四参数构造器；派发前 `ledger.opened`，finally 中 `permit.close()` 后 `settled` |
| agent `model/AgentModelProfile.java` | 三项准入上限 |
| autoconfigure `AgentRuntimeConfiguration.java` | 执行器注入账本；`single(beans, AgentAttemptLedger.class)` |
| agent README、实现文档 §3.4/§6/§9.2 | 端口表、收据协议与档案准入说明，「七类端口」改为八类 |
| 测试 | `ExecutionBudgetTest` +2、`ToolPermitAccountingTest` 迟到收据改断 `accepted=false`、`AgentModelExecutorTest` +7（RecordingLedger 夹具）、`SpringAiAgentRuntimeTest`/`AgentAutoConfigurationTest`/`AgentAutoConfigurationRuntimeTest` 适配第八端口 |

## 3. 四类场景的成本上界测试

| 场景 | 测试 | 断言 |
|---|---|---|
| 失败 | `failedAttemptIsRecordedInTheLedgerBeforeDispatchAndSettledUnknownAtTheUpperBound` | 账本 opened 先于派发；供应商异常后结算 UNKNOWN、扣上界 |
| 响应丢失 | `lostResponseTimesOutAndIsChargedAtTheUpperBoundExactlyOnce` | 档案超时 200ms 触发；恰好一次上界扣费，无重复 |
| 取消 | `cancelledAttemptKeepsItsConservativeChargeAndALateReceiptIsIgnoredWithoutRetry` | 取消保守扣费；迟到收据 `accepted=false`，不重试、账本不变 |
| 崩溃 | `crashWindowLeavesAnOpenLedgerRecordWhoseCostIsTheUpperBoundNeverZero` | settled 未写入时账本仍有 open 记录，成本为上界 |
| 账本不可用 | `anUnavailableLedgerPreventsDispatchAndReleasesTheReservation` | `ATTEMPT_LEDGER_UNAVAILABLE`，零派发、预留释放 |
| 排队超时 | `queueTimeoutIsSettledAsNotDispatchedWithZeroCharge` | NOT_DISPATCHED、扣费 0 |
| 档案准入 | `modelProfilesWithoutASafeUpperBoundAreRejectedAtAdmission` | 三项超限均 `INVALID_MODEL_PROFILE` |
| 预算层 | `receiptProtocolSettlementBasisCoversActualEstimatedUnknownAndNotDispatched`、`aLateReceiptAfterConservativeCloseIsIgnoredWithoutRewritingTheLedgerOrReopeningThePermit` | 四种 basis 的扣费与 estimatedAttempts 计数；迟到收据不改账本 |

## 4. 执行结果

`JAVA_HOME` 取 Java 21，命令 `mvn -q -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring,infrastructure/ai/nebula-ai-rag,autoconfigure/nebula-autoconfigure -am test`，退出 0。同次 Surefire XML 写入区间 `2026-09-07T08:46:54Z` 至 `2026-09-07T08:47:32Z`：

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-ai-agent | 21 | 350 / 0 / 0 / 0 |
| nebula-ai-spring | 14 | 112 / 0 / 0 / 0 |
| nebula-ai-rag | 37 | 361 / 0 / 0 / 0 |
| nebula-autoconfigure | 33 | 198 / 0 / 0 / 0 |

SIA 侧同基线经联合 reactor 跑 llm-service 全量 1,350 项通过，见 SIA 仓 `docs/verification/agent-framework-foundation/2026-09-07-n2-budget-receipt.md`。

## 5. 反例与修正

- `ExecutionBudgetTest` 初版用 4 个模型槽位做四种 basis，第四次预留被终态保护槽拒绝（`MODEL_LIMIT`）；改为 5 个槽位并注释原因，不放松保护规则。
- 排队超时测试使用 `CountDownLatch.await` 未声明受检异常，编译失败后补 `throws Exception`。
- 自动配置运行时测试缺第八端口 Bean 导致启动失败，属预期的装配门禁；测试补 mock 账本。

## 6. 边界

- 账本端口只定义协议，Nebula 不提供内存或数据库实现；SIA 在 S2 以 MySQL 实现，测试替身 `RecordingAttemptLedger` 不得进入生产装配。
- `settled` 失败的指标计数在 N6 实现；本轮只保证吞异常不影响运行终态。
- 未 install、commit、push、deploy；未新建分支或工作树；未新增委派轮次。
