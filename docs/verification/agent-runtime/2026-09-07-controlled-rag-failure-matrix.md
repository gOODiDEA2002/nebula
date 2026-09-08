# Nebula 受控 RAG 失败组合与 MCP 反向请求拒绝验收（NB-06 / NB-D05）

2026-09-07，源码基线 `58ebd3f0`，变更未提交。依据：[实现文档](../../design/agent-framework-implementation.md) §8.1、§8.2，SIA 任务清单 N4。消费方：SIA `source-insight-llm`（S3 `knowledge.search` 工具、S2 普通 RAG 不变）。

## 1. 决定

- 失败组合不再逐条挑选，而是对三个启用来源各取 11 种结局做笛卡尔积（1,331 种组合），每种组合逐路核对 trace 全部字段；范围拒绝在分发前发生，被拒绝来源的远端尝试与资源提交均为零。
- 「失败不转空成功」的判定标准：只要有一路不是 OK/EMPTY，结果的逐路状态就必然含有非成功项；融合引用恰为成功路命中，`fusionErrorCode` 为空；`RagEvidenceResult` 本身没有可伪装全源成功的布尔字段。
- 必需范围变体覆盖 EQ/IN × STRING/BOOLEAN/NUMBER 及复合约束；来源声明只有完全一致或超集才合格，操作符、值类型、键或部分声明不一致一律拒绝；值以原始对象传给来源，不做字符串化。
- MCP 反向请求策略作为独立类型冻结（`McpReverseRequestPolicy`）：客户端能力声明全部为空，`sampling/createMessage`、`elicitation/create`、`roots/list` 回 `METHOD_NOT_FOUND` + `MCP_REVERSE_REQUEST_UNSUPPORTED`，只回显 id。真实客户端（N5）必须用该能力声明初始化。
- 普通 RAG 回归：旧构造器与 `retrieve` 的单路失败收敛为空并继续融合的行为不变；受控引擎不提供旧入口，旧引擎不提供受控入口。

## 2. 变更文件

| 位置 | 变更 |
|---|---|
| rag 测试 `evidence/ControlledRetrievalFailureMatrixTest.java` | 新增。结局矩阵 1,331 项、范围变体 36 项、普通/受控分离回归 1 项；复用 `ControlledEvidenceRetrievalTest.Harness` |
| spring 主代码 `mcp/McpReverseRequestPolicy.java` | 新增。空能力声明、反向方法集合、拒绝响应生成 |
| spring 测试 `mcp/McpReverseRequestPolicyTest.java` | 新增。能力声明为空、三种反向请求拒绝且不回显参数、正向/保活方法不属于反向请求、方法集合与 SDK 常量一致 |
| 实现文档 §7.3、§8.1、§8.2 | 版本拒绝码更正为快照 `RUN_PROTOCOL_VERSION`、事件 `UNSUPPORTED_EVENT_VERSION`；补矩阵验收说明与反向请求策略 |

`ControlledEvidenceRetrieval`、`HybridRetrievalEngine`、`AgentRagExecutionContexts` 主代码无改动。

## 3. 用例与断言

| 场景 | 测试 | 断言 |
|---|---|---|
| 三来源 × 11 结局全组合 | `everyFailureCombinationKeepsEachRouteHonest`（1,331 项） | 每路 retrieverId/variantId=`v0`/status/errorCode/scopeCheck/attempts/dispatched/returnedCount/retainedCount 与结局表一致；错误码只在九个固定码内且不含来源异常原文；远端尝试数 = 各路 attempts 之和；资源提交数 = 合格来源数 + 融合 1 次（仅有 OK 路时）；引用集合恰为 OK 路 id；存在失败路时逐路状态必含非成功项；全局取消未触发、线程中断位干净 |
| 结局表 | 同上 | OK(1,1)、EMPTY(1,0)、SCOPE_REJECTED(0,-1，未分发)、SOURCE_FAILURE、TIMED_OUT/DEADLINE、CANCELLED、UNMETERED(0 次尝试，返回 1)、INVALID_RESULT(返回 topK+1)、RESULT_LIMIT(返回 1 保留 0)、RESPONSE_LIMIT、RESOURCE_REJECTED；括号为 attempts/returnedCount |
| 范围变体 × 声明关系 | `scopeVariantIsMatchedExactlyAndRejectedBeforeAnyDispatch`（6 × 6 = 36 项） | 完全一致/超集 → OK、来源收到与必需范围相等的约束列表且值对象同一（BigDecimal/Boolean 不转字符串）、远端 1 次；操作符/值类型/键/部分声明不一致 → SCOPE_REJECTED、`SCOPE_UNSUPPORTED`、来源未被调用、远端 0、提交 0 |
| 普通 RAG 回归 | `legacyDegradationAndControlledFailureReportingStaySeparate` | 旧引擎单路抛异常仍返回健康路结果；受控引擎同一失败报 OK/FAILED；受控引擎 `retrieve` 抛 `LEGACY_RETRIEVAL_UNBOUND`，旧引擎 `retrieveEvidence` 抛 `CONTROLLED_RETRIEVAL_UNSUPPORTED` |
| MCP 能力声明 | `clientDeclaresNoReverseCapabilities` | roots/sampling/elicitation/experimental 均为 null |
| MCP 反向请求拒绝 | `everyReverseRequestIsRejectedWithoutEchoingParameters`（3 项） | jsonrpc `2.0`、id 回显、result 为空、error.code = METHOD_NOT_FOUND(-32601)、message = `MCP_REVERSE_REQUEST_UNSUPPORTED`、data 为空、响应字符串不含请求参数 |
| MCP 正向与保活 | `forwardAndKeepAliveMethodsAreNotReverseRequests`（5 项）、`reverseMethodSetMatchesTheSdkConstants` | ping/tools/resources/notifications 不被当作反向请求；方法集合与 `McpSchema` 常量一致 |
| Agent 桥接（既有） | `AgentRagExecutionContextsTest.rejectedScopeSendsNothingAndReleasesUnusedReservation` 等 10 项 | 未改动，本轮回归通过 |
| 受控入口既有 28 项、值边界 34 项 | `ControlledEvidenceRetrievalTest`、`RagEvidenceValuesTest` | 未改动，本轮回归通过 |

## 4. 执行结果

`JAVA_HOME` 取 Java 21。定向运行：`ControlledRetrievalFailureMatrixTest` 1,368 / 0 / 0 / 0（0.92 秒），`McpReverseRequestPolicyTest` 10 / 0 / 0 / 0。

全量命令 `mvn -q -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring,infrastructure/ai/nebula-ai-rag,autoconfigure/nebula-autoconfigure -am test`，退出 0。同次 Surefire XML 写入区间 `20:57:43` 至 `20:58:28`：

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-ai-agent | 21 | 350 / 0 / 0 / 0 |
| nebula-ai-spring | 16 | 125 / 0 / 0 / 0 |
| nebula-ai-rag | 38 | 1,729 / 0 / 0 / 0 |
| nebula-autoconfigure | 33 | 198 / 0 / 0 / 0 |

较 N3：rag 增加 1,368 项，spring 增加 10 项。

## 5. 反例与修正

- 结局矩阵中 TIMED_OUT/CANCELLED 用来源自身抛出的 `TimeoutException`/`CancellationException` 表达单路结局，而不是推进共享时钟或触发共享取消，否则兄弟路会被连带改写，无法证明「逐路独立」；共享截止与共享取消的连带行为由既有 `absoluteDeadlineIsNotResetForTheNextSource` 等用例覆盖。
- `RESULT_LIMIT` 结局要求来源返回数为 1 而保留数为 0（`returnedCount=1, retainedCount=0`），矩阵按此断言，避免把「返回数未知」与「返回后被拒绝」混为一谈。
- 实现文档 §7.3 原写 `UNSUPPORTED_*_VERSION`，代码实际是快照 `RUN_PROTOCOL_VERSION`、事件 `UNSUPPORTED_EVENT_VERSION`，已更正。

## 6. 边界

- 矩阵使用直接执行的资源替身，线程与池行为由 spring 桥接测试覆盖；未连接真实向量库、ES 或图库，来源真实过滤与权限验收归 SIA S3。
- MCP 策略只冻结能力声明与拒绝响应；真实客户端的连接、发现、调用、关闭与测试 Server 属于 N5。
- 未 install、commit、push、deploy；未新建分支或工作树；未新增委派轮次。
