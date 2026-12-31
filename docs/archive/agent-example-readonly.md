> 归档于 2026-09-18。以下为原只读文档问答示例说明；当前入口见 [Agent 示例](../../examples/agent-example/README.md)。原实现保留用于离线兼容回归。

# agent-example：nebula-ai-agent 最小接入示例

一个业务中性的「文档问答」示例：用户问一句话，运行时先调用一次只读的文档查询工具取回证据，
再由模型基于证据给出答案，最后把答案作为终态制品提交。

示例的目的不是展示能力上限，而是把 **应用必须自己实现的八个端口** 各写一遍最小实现，
并用测试证明框架的几条硬约束确实生效。

## 如何运行

无外部依赖，不连任何模型服务、数据库或向量库，全部在内存里跑：

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -pl examples/agent-example -am test
```

`-am` 是必需的：示例依赖同仓库的 `nebula-ai-agent`、`nebula-ai-spring`、`nebula-autoconfigure`
等 SNAPSHOT 模块，不先构建它们无法解析依赖。

## 历史策略与兼容

`DocQaTask` 显式配置 `historyRetainedRounds=0`，沿用完整工具与修复历史。原五参数
`AgentModelProfile` 构造器仍可调用，默认值也是 0。需要控制多轮输入的应用可在末尾传入正整数 N：
最近 N 个完整工具轮或修复轮保留原文，旧轮保留调用配对、参数、覆盖与安全原因码，省略结果正文。
负数在创建档案时拒绝。`inputSchema.description` 提供模型可见的工具职责说明。

启用折叠时，应用的 `AgentPromptFactory` 必须持续提供当前所需的已接受事实和引用；旧制品存在
不代表模型仍能读取其全文。折叠不改变状态、制品、收据或预算；投影后的完整请求仍需通过上下文校验。
新增 record component 会改变反射组件列表以及 `equals/hashCode/toString`，旧构造器兼容不覆盖这些用途。

## 目录

| 路径 | 内容 |
| --- | --- |
| `tool/DocumentLibrary` | 三篇假文档（员工手册两篇、财务一篇），确定性数据源 |
| `tool/DocumentLookup` | 工具描述符、输入/输出 schema、投影版本、所需 scope |
| `tool/DocumentLookupSource` | 工具来源实现：登记远端尝试、返回 OK/EMPTY |
| `tool/DocumentScopePlanner` | 授权范围规划：请求的文档不在授权集合内时返回 `scopeAllowed=false` |
| `tool/DocumentExcerptProjector` | 结果投影：只把 `documentRef`/`title`/`excerpt` 交给模型 |
| `task/DocQaTask` | 任务定义：schema、模型档案、工具目录、租约与轮次上限 |
| `task/DocQaTaskPolicy` | 任务策略：何时取证、何时收敛、终稿是否可接受 |
| `task/DocQaPrompts` | 提示词装配（系统消息 + 结构化任务描述） |
| `port/*` | 八个应用端口的最小实现，每个类的注释说明该端口负责什么 |

## 演示了什么

**八个应用端口各一个最小实现**（类名 → 端口 → 该端口在示例里承担的责任）：

| 类 | 端口 | 责任 |
| --- | --- | --- |
| `DocQaTaskResolver` | `AgentTaskResolver` | 按 taskId + version 返回任务绑定；版本取不到时抛 `TASK_DEFINITION_UNAVAILABLE` |
| `DeterministicModelGateway` | `AgentModelGateway` | 确定性假模型：第一轮发起工具调用，第二轮基于工具证据出终稿 |
| `CharacterModelInputMeter` | `ModelInputMeter` | 按字符数给出输入 token 上界，用于发起前的预算准入 |
| `InMemoryRunStore` | `AgentRunStore` | 运行快照的条件写（版本号必须严格 +1），并做一次序列化往返自检 |
| `InMemoryRecoveryStore` | `AgentRecoveryStore` | 供恢复流程读取过期运行，并以条件写盖终态章 |
| `DocQaRecoveryPolicyResolver` | `AgentRecoveryPolicyResolver` | 按策略版本决定过期运行收敛成 PARTIAL 还是 FAILED |
| `RecordingEventSink` | `AgentEventSink` | 接收已提交事件与过程提示，测试据此断言事件顺序 |
| `InMemoryAttemptLedger` | `AgentAttemptLedger` | 模型尝试的开账与结账，用于崩溃窗口内的远端计量对账 |

**被测试证明的行为**（对应测试类见括号）：

- 完整跑通一次运行：一次工具调用 + 一次终态提交，状态 `COMPLETED`（`AgentExampleRunTest`）。
- `modelView` 与 `artifacts` 分离：来源返回的正文 `fullText` 被投影裁掉，模型侧只看到摘录；
  正文只存在于应用制品里（`AgentExampleRunTest`）。
- 越权工具调用在派发之前被拒：来源零调用、预算远端计数为 0、收据里 `dispatched=false`
  且 `scopeCheck=REJECTED`（`AgentExampleScopeRejectionTest`）。
- 幂等：同一 runId 重复执行返回既有终态，不重复调用工具（`AgentExampleRunTest`）。
- 状态提交与恢复：提交冲突时运行不会被写成完成；过期后由恢复流程提交 `FAILED/RUN_ABANDONED`，
  未过期时恢复流程返回 `NOOP`（`AgentExampleRecoveryTest`）。
- 装配准入：八端口齐备才装配；重复注册同一端口报 `AGENT_SINGLE_PORT_REQUIRED: <Type> count=2`；
  `nebula.ai.agent.enabled` 默认 false 时不装配运行时（`AgentExampleWiringTest`）。

**顺带说明的两条框架硬规则**（写在对应类的注释里）：

- 暴露给模型的工具只能是 `PUBLIC` 或 `DELEGATED` 数据类；`INTERNAL`/`SECRET` 无论 scope 如何都会被
  `MODEL_DATA_CLASS_DENIED` 拒绝。工具描述符还要求 `readOnly=true`，写工具不受支持。
- 工具返回的业务制品不会被框架自动收进运行快照；框架只自动留一张执行收据，
  制品要不要落库由应用策略 `acceptToolResult` 决定。

## 故意没有演示什么

- **没有真实模型与真实工具**。模型是本地确定性假实现，工具数据是常量表。示例不发起任何网络调用，
  也不读取任何凭据；接入真实模型/工具是应用自己的事。
- **没有持久化**。运行存储、恢复存储、事件、账本全部在内存里。真实接入必须提供满足条件写语义的
  持久化实现（快照按版本号 CAS、事件与制品可回读），示例只演示接口契约，不演示存储选型。
- **没有多工具编排、并行工具、澄清轮与人工介入**。策略只有「取证 → 收敛」两步，
  取证失败即判失败，不做重试、降级或多路证据合并。
- **没有 RAG**。示例不接 `nebula-ai-rag`，也不启用 RAG 线程池。
- **没有可观测与运行成本数据**。示例注册的是框架默认的 Noop 指标实现，没有接 Micrometer，
  因此不产出任何延迟、吞吐或成本数字。
- **没有 PARTIAL 的正向演示**。`finishWithAvailableResult` 在本示例里统一收敛为 FAILED/CANCELLED，
  不伪造部分成果；真实任务若有可交付的部分成果，需要自己实现这条分支。
- **不是生产就绪的模板**。示例为了可断言，把预算、租约、时钟都设成了固定值，
  这些参数在真实接入中必须按任务实际耗时重新设定。
