# Nebula Agent 正式 SDK Runtime 增量验收

2026-09-06，Nebula 基线 `58ebd3f0`，变更未提交。依据：[框架实现文档](../../design/agent-framework-implementation.md)。本文只记录本次正式模块增量，不将既有独立探针计入正式实现验收。

## 1. 正式实现

- `SpringAiAgentRuntime`、`AgentRunSession`、`GovernedToolCallingAdvisor`、`GovernedToolCallingManager`：仅使用 Spring AI 2.0.0 的一套 SDK 循环。每次运行独占可变状态，策略决定阶段与允许工具，实际调用经过正式 ToolExecutor。
- `GatewayChatModel` 与 `AgentModelExecutor`：使用应用模型端口，保留工具调用/响应对及 usage。统一许可在发送前预留、传输实际发送时 start，已发送但缺 usage 按上界核销；子模型使用同一账本与有界模型池。
- 任务解析、初始化、模型/策略/store 等正式端口：初始化并校验完整快照后 begin，幂等终态直接返回，活跃 run 不启动第二个驱动。
- 工具轮和被拒绝的提议先提交，再进入下一模型轮。结构和语义修复共用额度；FINALIZE 不带工具，模型在该阶段请求工具时不执行。
- `RunCommitter`：完整快照摘要确认、响应丢失读回、冲突停止。未确认时不发成功事件，不通过重新生成报告处理存储错误。
- `BoundedRunStore`：存储调用使用提交截止和有界来源池；业务取消后仍允许在剩余提交时间内保存取消终态。底层不响应中断时不承诺远端事务已取消。
- `RuntimeArtifacts`：用现有 Artifact 外壳保存受控工具收据、拒绝和完成决定。工具批次先保留全部收据，再按原调用顺序接收业务更新；首项更新失败不丢掉已执行的后续调用成本。

执行收据使用保留类型 `AGENT_EXECUTION_RECORD`、版本 `1.0`，载荷为 `kind/value`。业务不能新建 `AGENT_` 类型，不得把收据算作最小业务成果或直接交给模型。它们仍受单 payload 与完整快照的现有限额约束，不构成新的无界审计存储。

## 2. 本次发现并修正的问题

1. Spring AI 2.0.0 当前依赖的 ToolCallingChatOptions.Builder 没有 `internalToolExecutionEnabled` 方法。依据本地 JAR 核对后移除该调用；GatewayChatModel 本身不执行工具，工具执行只通过自定义 Manager。没有通过引入另一个 SDK 或旧版参数规避兼容问题。
2. ProtocolJson 对畸形 JSON 泄漏 Jackson 的运行时异常，导致无效提议未进入结构修复、无效工具参数变成一般执行失败。解析边界现统一返回脱敏的公共 IllegalArgumentException，并新增明确错误类型及无原文 cause 的回归测试。
3. 批量工具全部执行后，首个策略更新失败可能中断后续收据保存。现先记录整批收据，业务更新仍串行、先校验再替换。
4. 提交端口只有调用前截止检查不足以限制底层等待。增加有界存储包装，并验证取消后提交保留时间与存储超时中断。

SDK 依据：[2.0.0 Advisor Builder](https://docs.spring.io/spring-ai/docs/2.0.0/api/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.Builder.html) 和本地 2.0.0 JAR 的实际签名/调用顺序；最终行为以正式模块测试为准。

## 3. 验证结果

在 Nebula 根目录，最新增量依次执行，均退出 0：

```bash
mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring -am compile -DskipTests -q
mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring -am test -q
mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring -am package -DskipTests -q
```

最终 Surefire XML 的更新时间为 2026-09-06 10:52:56–10:53:08 UTC；以下为同次全量结果，不累加之前的定向测试。

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-ai-agent | 18 | 277 / 0 / 0 / 0 |
| nebula-ai-spring | 12 | 94 / 0 / 0 / 0 |
| nebula-foundation | 13 | 278 / 0 / 0 / 0 |
| nebula-ai-core | 1 | 7 / 0 / 0 / 0 |
| nebula-ai-rag | 35 | 299 / 0 / 0 / 0 |
| 合计 | 79 | 955 / 0 / 0 / 0 |

直接受影响的 Agent/Spring 两模块共 371 项。本增量新增 32 项：模型执行器 7、存储边界 2、JSON 错误契约 5、SDK Runtime 18。依赖模块通过只证明本次相关回归，没有证明受控 RAG 新能力已实现。

Runtime 测试直接引用正式生产类；模型、工具及存储使用测试中显式定义的脚本化适配器。覆盖正常多轮、结构/语义修复及耗尽、零模型澄清/失败、FINALIZE 工具拒绝、坏参数、未知工具、源失败、无效状态更新、整批收据、提交失败/冲突/确认丢失、终态幂等、活跃冲突、取消、投递失败及上下文上限。

已检查 102 个相关 Java/JSON 文件无行尾空白；公开签名架构检查随 Agent 测试通过。已核对两个本地 JAR 包含正式驱动、模型执行器、提交包装及 9 份公共 Schema。

| 本地制品 | SHA-256 |
|---|---|
| `infrastructure/ai/nebula-ai-agent/target/nebula-ai-agent-2.1.1-SNAPSHOT.jar` | `521bdc8e0293f1c11d5897ee83895a2856da2f9076bac3bb6d08c7a155b6de87` |
| `infrastructure/ai/nebula-ai-spring/target/nebula-ai-spring-2.1.1-SNAPSHOT.jar` | `50fb9522fb2c0405b63b21e099f7d1feca6e8670f2d39a76b16499076218a98d` |

## 4. 尚未完成的范围

- NB-01–05 仍不整体勾选：历史策略恢复、真实进程中断、调用尝试持久账本、上下文可选明细与完整历史对的联合投影、极限制品容量下的收尾保留空间仍需补齐和验证。
- 去重来源字段及工具级 SCOPE_REJECTED 的公共契约仍按 NB-D02/03 冻结；不把重复 invocationId 拒绝当作同参数结果复用。
- Runtime 目前保留完整历史并按真实请求计量；超限明确停止，没有实现可选历史裁剪，也没有自动调用摘要模型。
- 受控 RAG、真实可选 MCP Client、集中自动配置、资源配置与中性示例尚未完成；没有生产默认内存 store。
- SIA 的六卡、Hy3 真实传输、主站/SIA 来源、matching 真实事务、API/页面和排空切换仍需正式接入。当前内存 store 测试不是 MySQL/RPC 或生产所有权验收。

本轮没有修改 SIA 业务代码，没有扩建独立探针，没有新建分支/工作树，没有 install、提交、推送、部署或调用真实模型/来源。新增实施委派为 0 轮。原 R01–R09、C01–C19 与发布条件保留，完整目标仍在进行中。
