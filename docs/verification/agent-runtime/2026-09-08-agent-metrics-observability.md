# Nebula Agent 指标与装配可观测验收（NB-08 指标部分）

2026-09-08，源码基线 `58ebd3f0`，变更未提交。依据：[实现文档](../../design/agent-framework-implementation.md) §9、§9.1，SIA 任务清单 N6。消费方：SIA `source-insight-llm`（S2 起真正采集）。

## 1. 决定

- 执行路径只依赖中性端口 `AgentMetrics`，Micrometer 类型不进入 agent 模块的任何其他类；`micrometer-core` 以 optional 依赖引入，不传递给消费方。做法与 R4 的 `RagMetrics` 一致，避免两套观测风格。
- 标签值全部走冻结白名单，未列入的值一律记为 `other`。指标端口不接收 runId、企业标识、提示词、来源正文与凭证；外部字符串（模型返回的错误文本、业务标识）无法扩散成新时间序列。
- 不新增指标开关。类路径有 Micrometer 且应用已注册 `MeterRegistry` 时装配 `MicrometerAgentMetrics`，否则装配 `NoopAgentMetrics`；框架不自建注册表。
- 记录指标不得改变执行结果：账本结清失败仍只计数不抛出；池水位表与上下文同生命周期，关闭时从注册表注销，防止已停机的池被注册表长期强引用。

## 2. 变更文件

| 位置 | 变更 |
|---|---|
| agent `metrics/AgentMetrics.java` | 新增。中性端口：run/model/tool/source/commit/recovery 耗时与状态、预算拒绝、池拒绝与水位、账本结清失败 |
| agent `metrics/NoopAgentMetrics.java` | 新增。单例空实现，`registerPool` 返回空句柄 |
| agent `metrics/MicrometerAgentMetrics.java` | 新增。唯一 import `io.micrometer` 的类；指标名常量与五组标签白名单公开供测试与文档引用 |
| agent `pom.xml` | 新增 optional `micrometer-core`，版本由 Spring Boot BOM 管理 |
| agent `context/AgentModelExecutor.java` | 记录模型尝试耗时与结算依据、预算拒绝、模型池拒绝、账本结清失败；旧构造保留并委派 Noop |
| agent `tool/ToolExecutor.java` | 记录工具调用状态/错误码/是否分发、来源失败、来源池拒绝与工具侧预算拒绝；投递超限也计一次 |
| agent `internal/RunCommitter.java` | 记录提交耗时与结局（COMMITTED/CONFLICT/ACK_MISMATCH/POSITION_MISMATCH/UNCONFIRMED/COMMIT_DEADLINE） |
| agent `recovery/DefaultAgentRunRecovery.java` | 记录恢复耗时与结局，并单独计数「已过期但未收尾」 |
| spring `SpringAiAgentRuntime.java`、`AgentRunSession.java` | 记录整次运行的状态与是否复用；把指标端口传入提交器与工具执行器 |
| autoconfigure `AgentAutoConfiguration.java` | 加 `afterName = CompositeMeterRegistryAutoConfiguration`；新增 `POOL_GAUGES` Bean 名 |
| autoconfigure `AgentRuntimeConfiguration.java` | 外层兜底 Noop、嵌套 `MetricsConfiguration` 装配 Micrometer、池水位表 Bean；接线检查加入 `AgentMetrics` 唯一性 |
| agent 测试 `MicrometerAgentMetricsTest.java` | 新增 16 例 |
| agent 测试 `AgentModelExecutorTest.java` | 新增 1 例：传输期取消时异常必须原样抛回（本轮回归，见第 5 节） |
| autoconfigure 测试 `AgentMetricsAutoConfigurationTest.java` | 新增 9 例，覆盖六类装配场景 |
| autoconfigure 测试 `AgentAutoConfigurationRuntimeTest.java` | 中性运行后断言真实产出的指标 |
| 实现文档 §9、§9.1；agent `README.md` | 指标名与标签表、六类测试要求、装配顺序约束；删除「完整指标尚未实现」的旧表述 |

所有既有构造签名保留并委派 Noop，消费方代码不需要改动即可编译。

## 3. 用例与断言

| 场景 | 测试 | 断言 |
|---|---|---|
| 指标名固定 | `MicrometerAgentMetricsTest` | 12 个指标名逐一断言，且全部以 `nebula.agent.` 开头 |
| 四种结算依据 | 同上（参数化） | ACTUAL/ESTIMATED/UNKNOWN/NOT_DISPATCHED 各自成序列，`estimated` 标签与 `Settlement.estimated()` 一致 |
| 零 Token 与空值 | 同上 | `chargedTokens=0` 不建计数器；purpose/settlement 为 null 记 `other`；负耗时记 0 |
| 敌意标签值 | 同上 | 运行标识、企业名、SQL 片段、空串都不会成为标签值，一律落到 `other` |
| 冻结码不塌缩 | 同上 | 30 个工具错误码与 10 个预算码各自保留独立序列，无一落到 `other` |
| 池水位与注销 | 同上 | Gauge 读到活跃 1 / 排队 1 的真实水位；关闭句柄后注册表不再有该表 |
| 关闭（默认） | `AgentMetricsAutoConfigurationTest` | 未启用 Agent 时既无 `AgentMetrics` Bean 也无池水位表，注册表零指标 |
| 启用 | 同上 | 有 `MeterRegistry` 时为 `MicrometerAgentMetrics`，模型池与来源池水位表登记；启用 RAG 池补第三条 |
| 缺类 | 同上 | 过滤掉 `MeterRegistry` 类后上下文照常启动，退化为 Noop |
| 缺 Bean | 同上 | 类在但应用无注册表时退化为 Noop，框架不自建注册表 |
| 多实现 | 同上 | 应用自带 Bean 时框架两个候选都让位；出现两个候选（含 Primary）启动失败于 `AGENT_SINGLE_PORT_REQUIRED` |
| 关闭资源 | 同上 | 上下文关闭后应用自持的注册表不再持有三条池水位表 |
| Boot 装配顺序 | 同上 | 由 Boot 自身注册 `MeterRegistry` 时仍命中 Micrometer 实现（`afterName` 回归） |
| 取消不被指标改写 | `AgentModelExecutorTest.aCancelDuringTheTransportPropagatesCancellationUnchangedWhileMetricsAreRecorded` | 网关取消本次传输并抛出供应商异常后，`call` 抛出的仍是消息为空的 `CancellationException`；未记预算拒绝，模型耗时与账本结清各一次 |
| 真实运行产出 | `AgentAutoConfigurationRuntimeTest` | 装配出的正式运行时跑完中性任务后：两次运行分别记 `reused=false/true`、模型尝试 `basis=actual` 一次、计费 Token 计数 5、提交结局 COMMITTED、无预算拒绝、未调用工具则无工具指标 |

## 4. 执行结果

同基线 reactor（`infrastructure/ai/nebula-ai-agent,nebula-ai-spring,nebula-ai-rag,autoconfigure/nebula-autoconfigure`）全量，退出码 0，Surefire 写入区间 `06:09:29` 至 `06:10:08`：

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-ai-agent | 22 | 367 / 0 / 0 / 0（+17） |
| nebula-ai-spring | 16 | 125 / 0 / 0 / 0 |
| nebula-ai-rag | 38 | 1,729 / 0 / 0 / 0 |
| nebula-autoconfigure | 34 | 207 / 0 / 0 / 0（+9） |

SIA 侧联编 reactor 跑 `source-insight-llm-service` 全量回归，结果见 SIA 仓 `docs/verification/agent-framework-foundation/2026-09-08-n6-metrics-observability.md`。

## 5. 反例与修正

本轮指标改动一度改变了执行结果，由 SIA 回归发现并已修正：

- 现象：SIA `DeepAnalysisApplicationServiceTest.cancellationAfterEvidenceStillCommitsBeforeReleasingCredentials` 的终态从 `CANCELLED` 变成 `FAILED`（reasonCode `NO_MINIMUM_ARTIFACT`）。Nebula 自身四模块全绿，未暴露该问题。
- 根因：`java.util.concurrent.CancellationException` 是 `IllegalStateException` 的子类，且消息为 `null`。`AgentModelExecutor.call` 的指标分支用 `Set.of(...).contains(failure.getMessage())` 判断预算码，不可变集合对 `null` 抛 `NullPointerException`，把取消异常替换成了 NPE。运行侧 `AgentRunSession.reason` 因此读不到取消语义，退到 `TASK_FAILED`。
- 修正：先判空再查白名单，异常对象原样抛回；并在 `AgentModelExecutorTest` 增加对应用例。去掉判空后该用例立即以同一 NPE 失败（已实测），证明它守住的是真实缺陷而非同义重述。
- 教训：为观测而加的 catch 分支必须证明它不改变异常对象与传播路径；`Set.of(...).contains(null)` 与 `Map.of(...).get(null)` 在框架路径上都是隐性抛点。

## 6. 结论与边界

- N6 验收条件「六类启动测试通过、完整指标输出」成立：六类场景各有独立用例，§9 要求的 run/model/tool/commit 耗时与状态、已知/估算 Token、预算拒绝、队列拥塞、来源失败与 expired_unfinalized 均有对应指标。
- 「指标可被 SIA 采集」的前置条件是消费方存在 `MeterRegistry` Bean。SIA `source-insight-llm-service` 原先只有 nacos-client 传递来的 `micrometer-core`，没有 actuator，因此不会产生注册表；已按其他 SIA 服务的既有做法显式引入 `spring-boot-starter-actuator`，真实运行时的采集在 S2 启用 Agent 后验证。
- 未验证：生产环境的抓取配置、指标基数在真实流量下的规模、Prometheus 端点暴露策略。未提交、未部署、无生产行为改动。
