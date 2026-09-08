# Nebula Agent 接入说明

Agent 是嵌入应用的通用执行库，不是独立服务。框架处理工具许可、预算、状态提交和事件；任务规则、模型传输、事实含义与持久存储由应用提供。

当前为未发布的正式模块增量，完整交付范围见 [详细实现文档](../../../docs/design/agent-framework-implementation.md)。存在源码或本地测试不等于可直接开启生产分析。

## 依赖与启用

应用显式引入同一固定制品版本的 `nebula-ai-agent`、`nebula-ai-spring` 和 `nebula-autoconfigure`。使用受控 RAG 时再引入 `nebula-ai-rag`。自动配置的 Agent 依赖为 optional，普通 Starter 不会因此强制启用 Agent。

唯一驱动为 ai-spring 中的 SpringAiAgentRuntime。应用调用公共 AgentRuntime，不另包工具循环，不引入 Advisor 类型实现业务策略。

以下是资源配置示例，不包含模型凭证或任务预算；只添加 YAML 不足以启动：

```yaml
nebula:
  ai:
    agent:
      enabled: true
      model-pool:
        concurrency: 1
        queue-capacity: 16
      source-pool:
        concurrency: 4
        queue-capacity: 16
      rag-pool:
        enabled: false
        concurrency: 4
        queue-capacity: 16
      events:
        capacity: 128
        drain-timeout: 100ms
```

缺省 `enabled=false`；布尔开关只接受 true/false，不接受 yes/on/1。未知属性、已启用资源的无效边界或显式启用但缺少依赖会使启动失败，不静默退回另一条路径。

## 应用必须提供的端口

| 唯一 Bean | 应用责任 |
|---|---|
| AgentTaskResolver | 按原版本解析任务、Schema、工具绑定与确定性初始化器 |
| AgentModelGateway | 实际模型传输；发出请求前调用当前 ModelPermit.start；隐藏重试必须禁用或逐次获准 |
| ModelInputMeter | 已验证的完整模型请求 Token 上界，不使用测试字节函数充当生产计量器 |
| AgentRunStore | 受信身份校验、幂等 begin、CAS commit 和已提交快照读取 |
| AgentRecoveryStore | 独立恢复授权、数据库时间和双重过期条件的事务重验 |
| AgentRecoveryPolicyResolver | 原版本确定性收尾策略，不补查或调用模型 |
| AgentEventSink | 提示或已确认提交事件的业务投递；权威结果仍从 store 读取 |
| AgentAttemptLedger | 模型尝试账本：`opened` 在发送前持久化（失败则不发送），`settled` 尽力而为；只有 opened 的记录按 Token 上界计成本 |

可选端口 `AgentMetrics` 不属于上表；应用不提供时由框架按类路径与 `MeterRegistry` 自动选择实现。

每类必须唯一，多个候选即使有 Primary 也拒绝。框架不提供缺省内存 store、无成本模型端口或替代恢复策略。应用提供 Runtime/Recovery 时仍须是已选正式实现，不能注入另一套执行内核。

TaskResolver 可以依赖内部使用 AgentModelExecutor 的工具。模型执行器只依赖 Gateway、计量器、模型资源池和尝试账本，不能反向依赖任务解析器；单次运行状态不得写入共享单例。

## 远端收据协议与模型档案准入

模型尝试的成本按 D-2 五条规则结算，结果以 `ExecutionBudget.Settlement`（`basis` 取 ACTUAL/ESTIMATED/UNKNOWN/NOT_DISPATCHED）表达：

- 发送前先按 `ModelInputMeter` 的上界预留；`opened` 写入尝试账本后才进入排队与发送。
- 完整自洽的 usage 按实结算（ACTUAL）；不完整或不自洽的按上界与观测值取大并标记 ESTIMATED；越界即 `TOKEN_BOUND_VIOLATION` 终止本 run。
- 超时、异常或取消后没有收据的尝试按上界计（UNKNOWN）；未实际发送的尝试释放预留且不计（NOT_DISPATCHED）。
- 已按收据结清后再次结算被拒绝（`RECEIPT_DUPLICATE`）；许可已保守结清后到达的迟到收据返回 `accepted=false`，不改写账本、不触发重试、不改写终态报告。
- 进程在 `opened` 与 `settled` 之间崩溃时，账本中只有 opened 的记录，其成本按记录内的 Token 上界计，绝不按零计。

模型档案必须带安全上界：`contextTokenLimit` 不超过 8,388,608，`maxOutputTokens` 不超过 1,048,576，`timeout` 不超过 30 分钟；超出即 `INVALID_MODEL_PROFILE` 拒绝准入，框架不用无限值代替缺失上界。

## 错误处理与稳定错误码约定

框架不吞异常、不静默降级：任何一条不变量被打破都以异常终止当前动作，异常消息是一个**稳定错误码**（全大写下划线，必要时以 `: ` 附带上下文，如 `AGENT_SINGLE_PORT_REQUIRED: AgentRunStore count=2`）。错误码是接入方可依赖的契约，日志与告警按码匹配即可，不要匹配消息全文。

异常类型只有三种，按处置方式区分：

| 异常类型 | 含义 | 接入方应当怎么做 |
|---|---|---|
| `AgentStorageException` | 状态提交或恢复的存储确认失败（如 `COMMIT_CONFLICT`、`COMMIT_ACK_MISMATCH`） | 不重跑业务、不让模型「修一下」，按幂等语义重新执行同一 runId，或交由恢复流程收尾 |
| `IllegalStateException`（含预算许可抛出的） | 运行期额度、期限或许可状态被打破 | 属于预期内的终止；本次 run 结束，不要在同一 run 内重试 |
| `IllegalArgumentException`（含 `SnapshotCapacity.CapacityException`） | 应用提供的定义、参数或返回值不合协议 | 属于接入缺陷，修代码，不要靠重试绕过 |

常见错误码按发生阶段分组（完整集合以源码为准）：

- **装配期**：`AGENT_SINGLE_PORT_REQUIRED`、`AGENT_RUNTIME_NOT_SUPPORTED`、`AGENT_RECOVERY_NOT_SUPPORTED`、`AGENT_POOLS_MUST_BE_DISTINCT`、`AGENT_POOL_ALREADY_CLOSED`。
- **任务准入**：`POLICY_VERSION_UNAVAILABLE`、`INVALID_MODEL_PROFILE`、`LEASE_SHORTER_THAN_RUN`。任务本身取不到时的错误码由应用的 `AgentTaskResolver` 自己定义，框架不规定。
- **工具准入与执行**：`MODEL_DATA_CLASS_DENIED`、`WRITE_TOOL_NOT_SUPPORTED`、`SCOPE_REJECTED`、`CALL_POLICY_DENIED`、`UNKNOWN_WIRE_NAME`、`CATALOG_REVISION_MISMATCH`、`INVALID_ARGUMENTS`、`TOOL_TIMEOUT`、`TOOL_EXECUTION_FAILED`、`LATE_SCOPE_REJECTION`。
- **预算与许可**：`MODEL_LIMIT`、`TOOL_LIMIT`、`REMOTE_LIMIT`、`TOKEN_LIMIT`、`DEADLINE`、`COMMIT_DEADLINE`、`TOKEN_BOUND_VIOLATION`、`RECEIPT_DUPLICATE`、`PERMIT_STATE`、`PERMIT_NOT_PLANNED`。
- **状态与制品**：`COMMIT_CONFLICT`、`COMMIT_ACK_MISMATCH`、`RESERVED_ARTIFACT_TYPE`、`INVALID_TASK_UPDATE`、`INVALID_TERMINAL_DECISION`、`SNAPSHOT_LIMIT`、`RECOVERY_ARTIFACT_REQUIRED`。

工具层的失败不通过异常传给模型，而是落在结果状态上。工具结果状态取值固定为 `OK`、`EMPTY`、`PARTIAL`、`DENIED`、`SCOPE_REJECTED`、`FAILED`、`TIMED_OUT`、`CANCELLED` 八种；其中 `SCOPE_REJECTED` 在派发之前判定，来源不会被调用，远端计量为 0。失败状态的结果不做业务投影、也不做输出 Schema 校验，但仍然留一张执行收据。

## 预算要求

一次运行只有一本账，主模型、工具子调用和终稿预留共用。应用必须在 `AgentExecutionContext` 里传入完整预算，框架不提供缺省值，也不会用无限值代替缺失上界。

- **额度 `Limits(models, tools, remote, tokens, finalTokens)`**：`models >= 1`、`tokens >= 1`、`finalTokens >= 1` 且 `finalTokens <= tokens`，否则构造即 `INVALID_LIMITS`。`finalTokens` 是给终稿留出的保护额度，取证阶段不能把它花光。
- **期限 `Deadlines(execution, finalization, commit, minimumStart)`**：必须严格递增（`execution < finalization < commit`）且 `minimumStart >= 1`，否则 `INVALID_DEADLINES`。三个期限用同一个相对毫秒时钟表达，`minimumStart` 是「剩余时间不足这么多就不再发起新调用」的下限。
- **时钟**：预算时钟是 `LongSupplier`，语义为相对毫秒。直接传 `System::nanoTime` 会让期限从一开始就已过期，必须传相对起点的读数。
- **租约**：任务绑定的租约时长不得短于该运行剩余的提交期限，否则 `LEASE_SHORTER_THAN_RUN`。
- **计量**：模型调用必须先经 `ModelPermit.start` 预留，工具的远端请求必须调用 `ToolPermit.remoteAttempt` 登记。绕开许可直接发请求会让账本失真，框架无法为此兜底。
- **结算**：按上文「远端收据协议」的五条规则结算；`ModelInputMeter` 给出的上界只能偏大，不能偏小——偏小会在收到实际 usage 时触发 `TOKEN_BOUND_VIOLATION` 并终止本次运行。

## 已知限制清单

以下限制是当前实现的事实，不是待办承诺；接入前请确认这些限制对你的场景可接受。

1. **未发布**。模块存在源码与本地测试，不等于已发布制品，也不等于生产可用。
2. **缺端口时拿不到 `AGENT_SINGLE_PORT_REQUIRED`**。八个端口都被运行时或模型执行器构造函数注入，少一个会先在依赖注入阶段失败，实际看到的是 Spring 的 `NoSuchBeanDefinitionException`（消息中点名缺失类型）。稳定错误码只在「同一端口注册了两个实现且其中一个标 Primary」这条路径上出现。二者都在启动期失败，不会静默放行。
3. **只支持只读工具**。工具描述符要求 `readOnly=true`，否则 `WRITE_TOOL_NOT_SUPPORTED`。框架不提供写工具的事务、补偿或幂等语义。
4. **暴露给模型的工具只能是 `PUBLIC` 或 `DELEGATED` 数据类**。`INTERNAL`/`SECRET` 无论身份持有什么 scope 都会被 `MODEL_DATA_CLASS_DENIED` 拒绝。
5. **工具返回的业务制品不会自动落进运行快照**。框架只自动留一张执行收据，制品是否成为运行事实由应用策略 `acceptToolResult` 决定。
6. **没有缺省存储**。框架不提供内存版 `AgentRunStore`/`AgentRecoveryStore`；应用必须自己实现按版本号条件写（CAS）的持久化，正确性由应用负责。
7. **恢复策略必须确定性**。`AgentRecoveryPolicyResolver` 不得补查外部数据或调用模型；全部制品都是框架保留类型的 `PARTIAL` 收尾会被降级为 `FAILED/RECOVERY_ARTIFACT_REQUIRED`。
8. **缺省不产出任何指标**。未注册 `MeterRegistry` 时用的是 `NoopAgentMetrics`，没有延迟、吞吐或成本数据；框架不自建注册表。
9. **MCP 客户端缺省关闭**，开启后仍需应用提供已获准的注册，框架不会自动连接远端或授予权限。
10. **没有公开的性能与运行成本基线**。当前只有功能性单元测试，没有并发、长跑或成本压测数据。
11. **RAG 池队列为 0 时融合可能被自身来源挤掉**。受控检索的融合阶段与来源检索共用同一个 RAG 池；队列容量取 0（`SynchronousQueue`）时，融合的提交会撞上刚执行完的来源线程归位前的交接窗口，被拒绝策略拒掉，结果是 `fusionErrorCode=FUSION_FAILURE`、引用为空（可观测失败，不静默）。给 RAG 池至少 1 个排队位即可避免，并发上限不受影响。

## 最小接入示例

`examples/agent-example` 是一个业务中性的可运行示例：八个端口各一个最小实现，模型是本地确定性假实现，存储在内存里，不连任何外部服务。

```bash
mvn -pl examples/agent-example -am test
```

示例用测试证明了完整跑通一次运行、越权工具调用在派发前被拒（远端计量为 0）、`modelView` 与制品分离、提交冲突后由恢复流程收尾、以及装配准入。示例演示了什么、故意没有演示什么，见 [examples/agent-example/README.md](../../../examples/agent-example/README.md)。

## 资源所有权与边界

资源 Bean 名为 `nebulaAgentModelPool`、`nebulaAgentSourcePool`、`nebulaAgentRagPool`。同类型注入需使用对应限定名；模型、外层来源和嵌套 RAG 池必须为不同对象，避免同一满载池内互相等待。

- 并发范围为 1–256；队列范围为 0–65,536，0 表示不排队。排队和调用共用总截止，不能以新建无界线程补偿饱和。RAG 池的队列容量建议至少取 1，理由见已知限制 11。
- 事件容量为 1–1,024，退出等待为 0–5 秒。事件投递失败不回滚持久结果；缺省失败记录不输出事件原文、身份或业务数据。
- 容器关闭及启动失败会关闭框架创建的池；单个 run 结束不会销毁共享池。外部资源通过同名 Bean 替换，应用负责明确其销毁配置和所有权。
- RAG 开关只增加独立执行资源，不注册另一条普通 RagPipeline，也不证明索引范围或权限已经验证。
- MCP 真实客户端已在 `nebula-ai-spring` 落地（`nebula.ai.mcp.client.enabled`，默认关闭），开启后仍需应用提供唯一一个已获准的 `McpServerRegistration`；本配置不会自动连接远端 MCP 或授予其权限，装配阶段也不建连。

## 指标

执行路径只依赖中性端口 `AgentMetrics`，缺省实现为 `NoopAgentMetrics`。类路径存在 Micrometer 且应用已注册 `MeterRegistry` 时自动装配 `MicrometerAgentMetrics`，输出 `nebula.agent.` 前缀的运行、模型、工具、提交、恢复、预算拒绝、池水位与账本失败指标；应用自带 `AgentMetrics` Bean 时框架让位，出现两个候选则启动失败。

框架不自建注册表、不提供单独的指标开关，也不采集提示词、来源正文、runId 或企业标识：标签值取自冻结枚举白名单，未列入的值记为 `other`。池水位表与上下文同生命周期，关闭时从注册表注销。

框架开关不承担新旧业务灰度或历史回写授权。关闭 Agent 不会自动回退到旧实现；业务切换规则由应用负责。

## 验证边界

自动配置测试位于 `autoconfigure/nebula-autoconfigure/src/test/java/io/nebula/autoconfigure/ai/AgentAutoConfiguration*Test.java` 与 `AgentMetricsAutoConfigurationTest.java`，直接消费正式类。中性运行用显式测试模型和存储端口验证提交、事件顺序及幂等，不证明生产模型、数据库、权限或业务报告质量。

实现与验收记录见 [框架分册](../../../docs/design/agent-framework-implementation.md)；SIA 的六卡和报告规则不在本模块定义。
