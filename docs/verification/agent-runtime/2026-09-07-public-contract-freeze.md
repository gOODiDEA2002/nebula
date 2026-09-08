# Nebula Agent 公共契约冻结记录（NB-D02 / NB-D03）

2026-09-07，源码基线 `58ebd3f0`，变更未提交。依据：[实现文档](../../design/agent-framework-implementation.md) 5.1、5.2、12 节，[总体设计](../../design/agent-framework-design.md) 工具结果一节。消费方：SIA `source-insight-llm`（设计 33 §3.1、§13.4 NB-01 ↔ SIA-01）。

## 决定

### NB-D02：SCOPE_REJECTED 是独立工具状态

- 工具结果、来源追踪、主体覆盖三层共用同一八状态表：`OK/EMPTY/PARTIAL/DENIED/SCOPE_REJECTED/FAILED/TIMED_OUT/CANCELLED`；主体状态表为 `FOUND/EMPTY/FAILED/DENIED/DEFERRED/SCOPE_REJECTED/TIMED_OUT/CANCELLED`。`ExecutionValues.FAILURES = {FAILED, DENIED, SCOPE_REJECTED, TIMED_OUT, CANCELLED}`。
- `DENIED`：调用权限被拒（身份/目录修订/阶段/策略/重复调用，或来源在派发后自报权限失败）。派发前的 DENIED 用量为零，`scopeCheck=NOT_CHECKED`。
- `SCOPE_REJECTED`：调用被允许、参数合法，但绑定的计划器判定请求的数据不在本 run 范围内。恒在派发前发生：所有来源 `scopeCheck=REJECTED` 且 `dispatched=false`，用量为零，主体全部 `SCOPE_REJECTED`，错误码 `SCOPE_REJECTED`。派发后才发现的范围问题以 `FAILED/LATE_SCOPE_REJECTION` 表达。
- 新增来源层不变量：`scopeCheck=REJECTED` 当且仅当 `status=SCOPE_REJECTED`（`SOURCE_SCOPE`）。
- 不改变来源层与 RAG `RetrievalTrace` 已有的 `SCOPE_REJECTED` 语义；SIA 三个工具、`FormalSiaRuntimeFixture` 与三处回归测试已按该状态编写，无需转换。
- 选择理由：三层同名同义、执行器已实现全部不变量、业务可按主体状态追问而不是重试；把它折入 DENIED 需要改执行器、Schema、双方测试且丢失「可追问」信息。

### NB-D03：复用观测以 `reusedFromInvocationId` 表达

- `SourceTrace` 新增可选字段 `reusedFromInvocationId`（1–128 字符）。Schema `toolResult-1.0.json` 来源追踪对象新增该可选属性，未复用时序列化省略；仍为 1.0，无必填字段变化，旧样例继续可读。
- 不变量（`SOURCE_REUSE`）：非空时 `dispatched=false`、`scopeCheck=PASSED`、状态仅限 `OK/EMPTY/PARTIAL`、`errorCode=null`；`returnedCount` 沿用原观测，因此对复用条目放开「未派发返回数必须为 0」与「成功状态必须派发」两条。
- 工具层不变量（`TOOL_REUSE_SELF`）：复用来源不得指向本次 `invocationId`。零派发时用量仍必须为零（`UNDISPATCHED_USAGE`）。
- 执行器：来源回执中出现复用条目按 `FAILED/SOURCE_REUSE_CLAIMED` 拒绝；复用条目只能由执行器在去重命中时标注，去重命中的实际执行归 NB-02。
- Java API 保留 12 参数便捷构造器（等价于 `reusedFromInvocationId=null`），Nebula Spring 模块与 SIA 现有调用点无需修改。

### 已核对的既有契约（无变化）

- `AgentRunStore.begin(request, initialSnapshot, context)` 三参数；`BeginRunResult{CREATED, EXISTING}`、`CommitResult{COMMITTED, ALREADY_COMMITTED, CONFLICT}`。
- 公共事件为 `AgentEvent` 登记的公共字段集合；`TaskUpdate(schemaVersion, runId, state, artifacts, entities)`。
- `ProtocolCodec.modelReply` 仍只暴露 status/coverage/data/error，`reusedFromInvocationId` 与 `sourceTrace` 一样不进入模型回复。

## 样例

合法：

- `ExecutionCodecTest.tool(status)` 覆盖八状态各一例；`reusedTool()` 为复用样例：`status=OK`、`dispatched=false`、`scopeCheck=PASSED`、`returnedCount=1`、`usage=0`、`reusedFromInvocationId=call-0`。
- 派发后来源自报 DENIED：`SourceTrace(..., "PASSED", true, "DENIED", 0, 3, "UNKNOWN", null, null, "SOURCE_DENIED")` 合法且可计用量。

拒绝：

- 复用条目派发、指向自身、状态为失败、`scopeCheck` 非 PASSED、带 `errorCode`、空白 ID；未复用却未派发的 OK 条目。
- 派发后的 `SCOPE_REJECTED`；`scopeCheck=REJECTED` 配 DENIED。
- 来源回执自报复用（执行器 `SOURCE_REUSE_CLAIMED`）。

## 验证结果

- `mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring,infrastructure/ai/nebula-ai-rag -am test`（JDK 21）：nebula-ai-agent 341 / 0 / 0 / 0，nebula-ai-spring 112 / 0 / 0 / 0，nebula-ai-rag 361 / 0 / 0 / 0（tests / failures / errors / skipped，按 Surefire XML 聚合）。
- 新增测试：`ExecutionCodecTest.reusedObservationRoundTripsWithoutDispatchOrUsageAndStaysOutOfTheModelReply`、`reusedObservationCannotBeForgedFromADispatchFailureOrTheCurrentInvocation`（7 例）、`frozenEightStatusTablesMatchTheSchemaAndDistinguishDeniedFromScopeRejected`；`ToolExecutorTest.aSourceCannotClaimAReusedObservationOnItsOwn`。
- SIA 消费测试见 SIA 仓 `docs/verification/agent-framework-foundation/2026-09-07-n1-s1-contract-freeze.md`。

## 主要反例

- 复用条目若允许 `dispatched=true`，用量与派发证据会互相矛盾，已由 `SOURCE_REUSE` 拒绝。
- 若来源可自报复用，去重语义会从执行器漂移到各来源实现，已由执行器拒绝。
- 若 `scopeCheck=REJECTED` 允许配其他状态，范围拒绝将有两种表达，已收紧为等价关系。
