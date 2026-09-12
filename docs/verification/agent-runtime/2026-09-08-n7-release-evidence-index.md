# Nebula Agent 发布证据索引（R01–R09）

> 当前增量见[2026-09-12 本地验收](2026-09-12-local-implementation.md)；下文为历史测试与发布记录。

2026-09-08，源码基线 `58ebd3f0` + 未提交工作区变更。依据：[总体设计](../../design/agent-framework-design.md) 的 R01–R09 门槛表、[实现文档](../../design/agent-framework-implementation.md)。

本文只做一件事：把 R01–R09 每一项的**要求**、**已有证据**、**覆盖到什么程度**、**明确没有覆盖什么**逐条列出来，供发布决策使用。

三条边界先讲清楚：

1. **本文写作时尚未发布**，记录的是发布决策所需的证据。制品已于同日按授权发布到共享 Nexus，过程与结果见 [N7 制品发布执行记录](2026-09-08-n7-artifact-publish-record.md)；发布的仍是可变的 `2.1.1-SNAPSHOT`，不是冻结的不可变坐标，本文第 3 节第 1 条在这一点上依然成立，其余各项覆盖程度不因发布而改变。
2. **本文不宣称任何一项 R 已经「通过」**。它记录的是「有什么证据、证据到哪为止」。R01–R07 是不可降级硬约束，R08/R09 是硬约束通过后的取舍依据。
3. **没有真实运行数据的项，本文写「未取得 + 缺口 + 取得方式」，不补数字。**

## 1. 本轮执行的验证

在 Nebula 仓库根目录执行（执行前已删除这五个模块 `target/surefire-reports/` 下的旧 `TEST-*.xml`）：

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -o -q -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring,\
infrastructure/ai/nebula-ai-rag,autoconfigure/nebula-autoconfigure,examples/agent-example -am test
```

退出码 0。`-am` 是必需的：离线仓库中没有这些模块的 SNAPSHOT 制品。

下表数字**逐个读取每个模块 `target/surefire-reports/TEST-*.xml` 根节点的 `tests`/`failures`/`errors`/`skipped` 属性求和**，不是数日志行。XML 写入时间 2026-09-08 13:20:01–13:21:28（+08:00），为同一次执行。

| 模块 | 测试类（XML 文件数） | tests | failures | errors | skipped |
|---|---:|---:|---:|---:|---:|
| infrastructure/ai/nebula-ai-agent | 22 | 367 | 0 | 0 | 0 |
| infrastructure/ai/nebula-ai-spring | 18 | 151 | 0 | 0 | 0 |
| infrastructure/ai/nebula-ai-rag | 38 | 1,729 | 0 | 0 | 0 |
| autoconfigure/nebula-autoconfigure | 35 | 217 | 0 | 0 | 0 |
| examples/agent-example | 4 | 9 | 0 | 0 | 0 |
| **合计** | **117** | **2,473** | **0** | **0** | **0** |

前四个模块的数字与既有基线一致（367 / 151 / 1,729 / 217），本轮新增的只有示例模块的 9 项。

新增示例模块的四个测试类：

| 测试类 | 证明什么 |
|---|---|
| `io.nebula.examples.agent.AgentExampleRunTest`（2） | 完整跑通一次运行：一次工具调用 + 一次终态提交，`COMPLETED`；`modelView` 与制品分离；同 runId 重复执行返回既有终态且不重复调用工具 |
| `io.nebula.examples.agent.AgentExampleScopeRejectionTest`（1） | 越权工具调用在派发前被拒：来源零调用、预算远端计数为 0、收据 `dispatched=false` / `scopeCheck=REJECTED` |
| `io.nebula.examples.agent.AgentExampleRecoveryTest`（2） | 提交冲突时运行不被写成完成；过期后恢复流程提交 `FAILED/RUN_ABANDONED`；未过期时返回 `NOOP` |
| `io.nebula.examples.agent.AgentExampleWiringTest`（4） | 八端口齐备才装配；重复端口报 `AGENT_SINGLE_PORT_REQUIRED: AgentRunStore count=2`；开关默认 false 时不装配运行时 |

## 2. R01–R09 逐项证据索引

### R01 依赖与版本

- **要求**：Java 21、Boot 4.1.0、Jackson 3、Spring AI 2.0.0 的依赖树、编译/装配、许可证与升级影响；候选精确坐标和源码 revision。
- **已有证据**：根 `pom.xml` 锁定 `spring-boot-starter-parent:4.1.0`、`spring-ai.version=2.0.0`、`java.version=21`、`revision=2.1.1-SNAPSHOT`；本轮五模块在这套锁定版本下编译并通过 2,473 项测试（见 §1）。公共边界由 `io.nebula.ai.agent.schema.FrameworkBoundaryTest`、`SchemaPublicBoundaryTest` 守。文字记录见 [2026-09-06-formal-module-foundation.md](2026-09-06-formal-module-foundation.md)、[2026-09-07-public-contract-freeze.md](2026-09-07-public-contract-freeze.md)。
- **覆盖程度**：只覆盖到「在锁定版本上能编译、能通过测试、公共契约未越界」。
- **未覆盖**：
  - 许可证审查未做。
  - 升级影响（Boot / Spring AI / Jackson 次版本上移）未做，没有做过任何一次版本上移的回归。
  - **「候选精确坐标」不成立**：本轮不发布制品，版本仍是 SNAPSHOT；源码 revision 是 `58ebd3f0` 加一批未提交变更，不是可引用的不可变坐标。

### R02 执行权

- **要求**：唯一驱动、唯一受控工具入口；未知/越权工具、自动发现、同名、多工具、并发、重试的完整夹具。
- **已有证据**：
  - `io.nebula.ai.agent.tool.ToolExecutorTest`（18 个用例，含虚拟线程并发夹具与并行批次用例 `parallelBatchReservesBeforeDispatchAndReturnsInOriginalOrderWithSeparateUsage`）。
  - `io.nebula.ai.agent.tool.ToolCatalogSnapshotTest`（目录深快照、授权、同名/未知 wire name）。
  - `io.nebula.ai.spring.agent.SpringAiAgentRuntimeTest`（20 个用例，唯一驱动、活跃 run 不启动第二个驱动）。
  - `io.nebula.examples.agent.AgentExampleScopeRejectionTest`（越权在派发前被拒，来源零调用）。
  - 文字记录：[2026-09-06-formal-tool-executor-events.md](2026-09-06-formal-tool-executor-events.md)、[2026-09-06-formal-sdk-runtime.md](2026-09-06-formal-sdk-runtime.md)。
- **覆盖程度**：单进程内的执行权边界有完整夹具，包含并发与并行批次。
- **未覆盖**：跨进程/跨实例的「同一 runId 被两个实例同时驱动」只靠存储 CAS 保证，没有真实多实例夹具；隐藏重试的禁用依赖应用自觉实现 `AgentModelGateway`，框架无法检测应用在网关内部偷偷重试。

### R03 策略与结果

- **要求**：§8.1 全部分支、Schema→语义判定、有限修复、无工具终稿、无模型收尾；记录每个扩展点的调用时机。
- **已有证据**：`SpringAiAgentRuntimeTest`、`io.nebula.ai.agent.schema.SchemaRegistryTest` / `SchemaCompatibilityTest` / `ProtocolCodecTest` / `ProtocolJsonTest`、`io.nebula.ai.agent.recovery.DefaultAgentRunRecoveryTest`（无模型收尾）；扩展点调用时机的文字记录见 [2026-09-06-formal-sdk-runtime.md](2026-09-06-formal-sdk-runtime.md)。示例侧 `AgentExampleRunTest` 覆盖「取证 → 收敛 → 终稿被接受」这一条主路径。
- **覆盖程度**：协议与 Schema 判定、终稿接受/拒绝、无模型收尾均有用例。
- **未覆盖**：示例只演示了两步策略，没有演示澄清轮（CLARIFY）与人工介入的完整业务闭环；「§8.1 全部分支」是否逐条对齐，本文未做逐条比对，只能确认相关测试类存在，不能断言分支全覆盖。

### R04 数据与权限

- **要求**：目录深快照、服务端身份、modelView/artifacts 分离、投影和跨 run 隔离；授权拒绝时远端调用数为 0。
- **已有证据**：
  - `ToolCatalogSnapshotTest`（深快照、服务端身份、数据类拒绝 `MODEL_DATA_CLASS_DENIED`）。
  - `io.nebula.ai.agent.context.ContextProjectorTest`（上下文投影）。
  - `io.nebula.ai.agent.budget.ToolPermitAccountingTest`（未规划的许可 `remoteAttempt` 被拒后 `snapshot().remote()` 为 0）。
  - `io.nebula.examples.agent.AgentExampleScopeRejectionTest`：端到端证明越权时来源零派发、`budget().counters().remote()` 为 0。
  - `io.nebula.examples.agent.AgentExampleRunTest`：证明来源返回的正文被投影裁掉，模型侧 `modelView` 只剩 `documentRef`/`title`/`excerpt`，正文只存在于应用制品里。
- **覆盖程度**：这是本轮补强最明显的一项——「授权拒绝时远端调用数为 0」和「modelView/artifacts 分离」原先只有单元级证据，现在有了端到端可复跑的用例。
- **未覆盖**：跨 run 隔离只有单进程内的用例；没有针对「同一应用多租户并发运行」的隔离夹具。

### R05 模型与预算

- **要求**：Hy3 场景、完整工具轮次、usage/估算、结束/错误、时间和取消；所有模型、工具内部尝试与预留对账。
- **已有证据**：`io.nebula.ai.agent.budget.ExecutionBudgetTest`、`ToolPermitAccountingTest`、`io.nebula.ai.agent.context.AgentModelExecutorTest`、`SourceExecutionPoolTest`；文字记录 [2026-09-07-budget-receipt-ledger.md](2026-09-07-budget-receipt-ledger.md)（D-2 五条规则）。示例侧 `AgentExampleRunTest` 断言两次模型尝试全部结清、账本无悬空记录。
- **覆盖程度**：预算账本、收据协议、许可状态机、估算与迟到收据在单元级完整。
- **未覆盖**：**「Hy3 场景」没有覆盖**——本轮没有也不会连接任何真实模型通道，示例用的是本地确定性假模型。真实模型的 usage 字段是否自洽、超时与错误的实际形态，需要在获授权的真实通道上单独验证。

### R06 持久与事件

- **要求**：幂等、提交响应丢失、CAS/取消竞争、进程中断、重连、迟到结果；检查点到业务状态的映射。
- **已有证据**：`io.nebula.ai.agent.internal.BoundedRunStoreTest`、`BoundedCallScopeTest`、`io.nebula.ai.agent.event.RunEventChannelTest` / `AgentEventCodecTest`、`io.nebula.ai.agent.recovery.DefaultAgentRunRecoveryTest` / `RecoveryProtocolTest` / `SnapshotCapacityTest`、`io.nebula.ai.spring.agent.ProcessInterruptionRecoveryTest` / `AgentRunCapacityTest`；文字记录 [2026-09-07-recovery-process-interruption.md](2026-09-07-recovery-process-interruption.md)、[2026-09-06-formal-recovery-capacity.md](2026-09-06-formal-recovery-capacity.md)。示例侧 `AgentExampleRunTest`（幂等）与 `AgentExampleRecoveryTest`（提交冲突 → 过期 → 恢复盖章；未过期返回 NOOP）。
- **覆盖程度**：单进程内的幂等、冲突、恢复、事件顺序有完整夹具，示例提供了一份可直接照抄的端口实现参考。
- **未覆盖**：所有存储用例都跑在内存或测试替身上；**没有任何真实数据库（MySQL/PostgreSQL）的事务与隔离级别验证**。SIA 侧曾有独立的 MySQL 事务探针，那是消费方的记录，不能计入本模块的存储集成证据。

### R07 六卡与可迁移性

- **要求**：相同六卡输入/提议/工具协议夹具、全部阶段及异常；SIA 规则和 payload 不引用驱动类型。
- **已有证据**：框架侧「不引用业务」的方向由 `FrameworkBoundaryTest` / `SchemaPublicBoundaryTest` 守；本轮新增的 `examples/agent-example` 是一个与供应链业务完全无关的中性接入示例，从另一侧证明框架不依赖 SIA 概念即可完整跑通。
- **覆盖程度**：只覆盖「框架侧不含业务」这半边。
- **未覆盖**：**六卡夹具本身不在本仓库**。六卡输入/提议/工具协议的全阶段夹具属于 SIA 侧（`source-insight-llm`），本文无法为其提供证据，也不应代为断言。R07 是否满足，必须由 SIA 侧的对应验收记录回答。

### R08 可观测与运行成本

- **要求**：同规模录制输入/并发/预算下的调用与 Token 账本、调度/提交耗时及资源占用；获授权真实通道的使用量与耗时另列。
- **已有证据**：指标端口与实现有测试——`io.nebula.ai.agent.metrics.MicrometerAgentMetricsTest`、`io.nebula.autoconfigure.ai.AgentMetricsAutoConfigurationTest`；文字记录 [2026-09-08-agent-metrics-observability.md](2026-09-08-agent-metrics-observability.md)。这些只证明**指标能被正确输出**。
- **数据状态：未取得。**
  - **缺口**：没有任何同口径的性能与成本测量——没有并发下的调度耗时、提交耗时、资源占用数字，没有录制输入下的 Token 账本汇总，也没有真实通道的使用量与耗时。示例模块注册的是框架默认 `NoopAgentMetrics`，本轮的 2,473 项测试也不产出任何性能数字。
  - **取得方式**：需要一套固定规模的录制输入 + 固定并发与预算配置，在同一台机器上分别测量：(a) 纯框架路径（假模型）的调度/提交耗时与资源占用；(b) 获授权真实通道下的实际 Token 用量与端到端耗时，两者分开列，不能互相替代。这套测量目前不存在，也不在本轮授权范围内。
  - **不做的事**：不把单元测试耗时当性能数据，不用录制回放推断真实账单。

### R09 维护与结论

- **要求**：实际扩展点、需自维护的代码/适配清单、测试与升级责任、依赖/运维增量及带依据的工作量估计。
- **已有证据**：
  - 扩展点清单：[模块说明](../../../infrastructure/ai/nebula-ai-agent/README.md) 的「应用必须提供的端口」表（八个应用端口 + 可选 `AgentMetrics`），以及本轮新增的「已知限制清单」。
  - 需自维护的代码规模有了可量的下界：`examples/agent-example` 的八个端口最小实现是接入一个新应用所需的最小代码量参照。
  - 文字记录：[2026-09-06-formal-module-foundation.md](2026-09-06-formal-module-foundation.md)、[2026-09-06-formal-recovery-capacity.md](2026-09-06-formal-recovery-capacity.md)。
- **数据状态：部分未取得。**
  - **已有**：扩展点数量与形态、框架侧已知限制、示例给出的最小实现规模。
  - **缺口**：没有「带依据的工作量估计」——没有任何一次真实接入的工时记录；没有 SDK 升级责任的实测依据（从未做过一次 Spring AI / Boot 版本上移的回归）；没有运维增量（部署、监控、告警配置）的清单。
  - **取得方式**：工作量估计需要至少一次真实业务接入的工时与缺陷记录；升级责任需要做一次受控的 Spring AI 次版本上移并记录改动面；运维增量需要在一次真实部署后统计。三项都需要单独授权，本轮不做。

## 3. 发布前仍缺的条件

按阻塞程度排列（本文写作时尚未发布；同日的发布见 [执行记录](2026-09-08-n7-artifact-publish-record.md)，除第 1 条的坐标性质外，以下条件均未因发布而变化）：

1. **不可变坐标尚未冻结**。当前版本是 `${revision}` = `2.1.1-SNAPSHOT`，源码是 `58ebd3f0` 加未提交变更。发布前必须先提交、确定版本号、冻结坐标，本轮无授权，未做。
2. **R05 缺真实模型通道验证**。所有模型侧证据都建立在测试替身与本地假模型上，真实通道的 usage 自洽性、超时与错误形态未验证。
3. **R06 缺真实数据库验证**。`AgentRunStore` / `AgentRecoveryStore` 的 CAS 语义只在内存实现上验证过，没有真实数据库的事务与隔离级别证据。
4. **R07 需要 SIA 侧回答**。六卡夹具不在本仓库，本模块无法自证，必须以 SIA 侧的对应验收记录为准。
5. **R08 无任何性能与成本基线**（见上文缺口与取得方式）。
6. **R01 的许可证与升级影响未评估**。
7. **R09 的工作量估计与运维增量清单缺依据**。

另有两条不阻塞发布、但接入方必须知情的事实，已写进 [模块说明](../../../infrastructure/ai/nebula-ai-agent/README.md) 的「已知限制清单」：

- **缺端口时拿不到 `AGENT_SINGLE_PORT_REQUIRED`**。八个端口都被构造函数注入，少一个会先在依赖注入阶段以 Spring 的 `NoSuchBeanDefinitionException` 失败（消息中点名缺失类型）；稳定错误码只在「同一端口注册两个实现且其中一个标 Primary」这条路径上出现。二者都在启动期失败，不会静默放行。本轮由 `AgentExampleWiringTest` 两个用例分别固化了这两种实际行为。
- **工具返回的业务制品不会自动进入运行快照**。框架只自动留一张执行收据，制品是否成为运行事实由应用策略 `acceptToolResult` 决定。原文档未写明这一点，接入方容易误以为工具产出会自动落库。
