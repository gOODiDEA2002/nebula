# Nebula Agent 能力与框架对比

版本：0.1，2026-09-18。范围：现有能力、实际接入方式和框架适用性评估。本文取代教学开发方案，不提出新框架、教学模块或观察台开发计划。

## 1. 结论

当前 Nebula 已具备真正的单 Agent 核心：模型根据上下文选择工具，读取工具结果，再决定后续动作或提交答案。它适合有明确权限、数据范围、预算和结果验收规则的只读业务任务，例如知识检索、资料分析和候选对象评估。

它尚未提供通用 Agent 框架常见的完整上层能力：跨会话记忆、Token 流、多 Agent 协作、工具审批后续跑、写操作、执行沙箱等。部分能力可以由应用补充，但不能因此算作框架已经实现。

准确定位是：**基于 Spring AI 的受控业务 Agent 执行层。** Spring AI 提供模型与工具循环基础，Nebula 增加业务策略、权限、预算、证据和持久提交约束。相较 LangChain4j 和 AgentScope Java，Nebula 的优势主要是已有业务约束的集中复用，短板是通用能力覆盖和接入便利性。没有证据支持它在模型效果、性能或整体可靠性上优于其他框架。

## 2. 核对范围与比较口径

| 对象 | 本次依据 | 边界 |
|---|---|---|
| Nebula | 主仓提交 `7d37e6d31049854f01c024e2aeb1867d27656f69`；`2.1.5-SNAPSHOT`、Java 21、Spring Boot 4.1.0、Spring AI 2.0.0 | 阅读核心、Spring 实现、自动装配、示例和相关测试源码；未执行真实模型或 Maven 测试 |
| SIA 消费者 | 本机 `source-insight-ai` 当前应用源码 | 证明存在真实模型网关、会话续接和数据库适配实现；不代表本次验证了线上部署 |
| Spring AI | 官方参考文档当前显示 2.0.1；另查 2.0.0 API | 与 Nebula 锁定版本区分；Spring AI Alibaba、社区扩展不记作 Spring AI 核心功能 |
| LangChain4j | 官方最新发布页显示 1.20.0 / 1.20.0-beta30，结合当前教程 | `langchain4j-agentic` 官方仍标为实验性；滚动教程可能领先发布版，具体 API 上线前须按目标版本核验 |
| AgentScope Java | 官方最新发布页显示 v2.0.3；使用 v2 官方文档 | 区分 ReActAgent 核心、HarnessAgent 和独立 Service；不将 v1、Python 或 Service 功能混入 Java 核心 |

本次比较的是实现与公开能力，不是运行效果排名。未进行相同模型、任务、工具、负载下的横向实测，也未验证另两个框架与当前 Nebula BOM 的依赖兼容性。

版本来源：[Spring AI](https://docs.spring.io/spring-ai/reference/)、[LangChain4j 发布页](https://github.com/langchain4j/langchain4j/releases/tag/1.20.0)、[AgentScope Java 发布页](https://github.com/agentscope-ai/agentscope-java/releases/tag/v2.0.3)。

## 3. 当前 Agent 如何完成一次任务

以「根据已有资料评估候选对象，并给出有证据的结论」为例，下列是当前实现可以支撑的过程，具体工具顺序由模型输出和业务策略共同决定：

1. 应用确认用户身份和数据范围，建立运行 ID、预算、取消信号，解析本轮任务绑定。
2. 任务策略判断当前需要补充信息、继续取证、生成终稿还是结束；继续取证时给出允许使用的工具集合。
3. 框架将业务提示词、当前运行的历史消息和工具定义发送给模型。
4. 模型可选择一个或多个工具及参数。框架校验权限、范围、预算和参数后执行工具，将允许模型读取的结果回填到工具消息。
5. 业务策略接收有效证据、更新状态；下一轮模型依据新结果继续选择动作。工具失败也有明确结果，不能当成已取得证据。
6. 模型提交结构化答案，策略验收证据和业务规则。不合格时可在修复次数限制内重试；合格后持久提交，返回已确认结果。

```mermaid
flowchart TD
    A[应用输入：任务、身份、预算] --> B[策略判断与上下文准备]
    B --> C[模型选择动作]
    C -->|工具调用| D[权限、范围、预算校验]
    D --> E[工具执行与结果投影]
    E --> F[接收证据、回填工具消息]
    F --> B
    C -->|答案提议| G[结构与业务验收]
    G -->|可修复| B
    G -->|接受| H[持久提交并确认结果]
    B -->|缺少必要输入| I[CLARIFIED：结束本次运行]
```

这里的自主性是「在允许的动作空间内，由模型根据中间结果决定下一步」。业务策略设置边界不妨碍它成为 Agent；但若应用把每一步唯一动作都写死，具体业务运行就更接近固定工作流。两者都能使用同一执行层。这个区分与 [Spring AI 官方 Agent / Workflow 说明](https://docs.spring.io/spring-ai/reference/api/effective-agents.html) 一致。

### 3.1 对应现有代码

| 熟悉的 Demo 概念 | Nebula 中的实际位置 | 作用 |
|---|---|---|
| `runAgent()` 入口 | `SpringAiAgentRuntime.execute()` | 初始化绑定、存储和本次运行 |
| `for` / `while` 循环 | `GovernedToolCallingAdvisor` | 使用 Spring AI Advisor 推进下一轮 |
| 准备 messages / tools | `AgentRunSession.before()` | 调用策略、提示词工厂、历史投影，提供当轮工具 |
| 请求模型 | `GatewayChatModel → AgentModelExecutor → AgentModelGateway` | 协议转换、预算和调用收据、供应商传输 |
| 执行 tool calls | `AgentRunSession.executeTools() → ToolExecutor` | 执行受控工具，按配置串行或并行 |
| 回填工具结果 | `ToolResponseMessage → AgentHistory` | 形成后续模型可读的消息 |
| 返回 final answer | `AgentRunSession.after() → policy.finalizeResult() → commit` | 验收后提交，模型自己说完成不等于业务完成 |

源码索引见第 9 节。当前 `examples/agent-example` 中的 `DeterministicModelGateway` 按阶段固定返回工具调用或答案，适合验证执行契约，不能展示真实模型如何选择不同路径。它的局限不代表运行内核只能执行固定动作。

### 3.2 模型究竟看得到什么

当前模型输入由 `AgentPromptFactory` 生成的基础消息、`AgentHistory` 投影出的当前运行历史，以及当轮允许工具构成。业务状态和制品只有经提示词或工具结果投影后才会被模型看到。

因此，新增一个 state 字段或把内容保存到快照，并不会自动让模型记住它。`sessionId` 和 `previousSnapshotRef` 也不等于通用聊天记忆：前者用于标识，后者提供引用，导入什么内容由应用实现。

## 4. 通常的 Agent 能力：哪些已有，哪些没有

「已有」指存在执行实现；「需应用接入」指有现成机制，但必须提供业务或基础设施适配；「未内置」不等于 Java 无法编写，而是当前框架没有提供完整能力。

| 能力 | 当前判断 | 如何使用及限制 |
|---|---|---|
| 模型自主选工具、多轮执行 | 已有 | 配置任务绑定和真实 `AgentModelGateway`，调用 `AgentRuntime.execute()`；自主范围受策略限制 |
| 一轮调用多个工具 | 已有 | `parallelTools` 开启并行；调用方需确认工具互不依赖；不是多 Agent |
| 结构化终稿、业务校验、有限修复 | 已有 | `proposal` 解析、`finalizeResult()` 验收、`maxRepairs` 限制修复；Schema 正确不保证事实正确 |
| 当前运行历史与上下文控制 | 已有 | `AgentHistory` 保留成对消息，按 `historyRetainedRounds` 折叠旧轮次；不是语义长期记忆 |
| 知识库 / RAG | 需应用接入，已有实现与桥接 | 配置检索工具、来源和投影；`AgentRagExecutionContexts` 传递预算、取消与范围；不是所有任务默认检索 |
| MCP 工具 | 需显式登记，已有客户端与桥接 | `McpAgentToolSource` 接入受控目录；当前使用 Streamable HTTP；资源读取明确不支持，sampling、elicitation、roots 未开放 |
| 模型提供商替换 | 需网关适配 | `AgentModelGateway` 可替换；每个任务绑定有 model profile；没有内置按阶段自动路由或故障切模 |
| 多轮用户会话 | 应用补充 | SIA 已导入上轮槽位和证据；Runtime 不自动恢复跨运行 messages |
| 用户澄清 | 已有终态与应用续接方式 | 当前运行结束为 `CLARIFIED`，应用收到补充信息后建立新运行 |
| 人工审批后继续原运行 | 未内置 | 没有暂停中的工具审批检查点和对应 resume API；不能用 `CLARIFIED` 替代 |
| 流式进度 | 已有 | `AgentEvent` 提供提示与快照提交事件；应用负责 SSE 等交付 |
| 模型 Token 流 | Agent 链路未接通 | `execute` / `nextTurn` 返回整轮结果；普通 ChatService 支持流式不代表 Agent 已暴露 |
| 快照、幂等和过期处理 | 已有机制，存储由应用提供 | 有版本提交、终态复用、租约与过期收尾；SIA 有数据库适配实现 |
| 崩溃后从中断步骤继续 | 未内置 | `DefaultAgentRunRecovery.markExpired()` 结束过期运行；不恢复模型会话或任意工具执行点 |
| 多 Agent、父子任务、handoff | 未内置 | 没有父子生命周期、协作消息、预算分配和汇合机制；多次调用 Runtime 需由应用自己组织 |
| 写文件、业务写操作、执行命令 | 显式不支持写工具 | `readOnly=false` 抛出 `WRITE_TOOL_NOT_SUPPORTED`；当前不能直接承担完整研发 Agent 的修改与执行职责 |
| 执行沙箱、Skills | 本次检查范围未发现通用实现 | 没有沙箱工作区或 Skills 发现、加载、调度契约；提示词工厂不能等同 Skills 系统 |
| 多模态 Agent 输入 | 当前消息桥接未接通 | Agent 路径使用文本和工具调用；未见媒体载荷转换，不以供应商模型能力代替框架能力 |

额外限制：`AgentTaskBinding` 要求工具集合非空，所以它也不是最轻量的纯聊天入口。某轮模型可以不调用工具，但任务绑定仍需注册工具。单纯聊天或固定一次 RAG 问答不一定需要这层完整运行协议。

## 5. 如何使用现有实现，而不另建一套框架

### 5.1 先看已经存在的 SIA 接入

SIA 当前源码已有以下完整调用链，可直接用它理解生产型接入需要承担的职责：

```text
AgentController.sendMessage
  → DeepAnalysisMessageRunner：运行 ID、取消与 SSE 通道
  → DeepAnalysisApplicationService：会话归属、历史和本轮准备
  → SiaRunBindingFactory / SiaTaskResolver：策略、工具、提示词与 Schema
  → AgentRuntime.execute
      → Hy3AgentModelGateway：真实模型请求
      → 业务只读工具：受控执行与证据投影
      → SiaTaskPolicy：状态更新与终稿验收
      → MatchingAgentRunStoreAdapter：持久化适配
  → 已确认快照、进度与业务结果
```

这证明已有实现能接真实模型、真实业务工具和数据库。它不证明本次请求质量或线上效果已经验收。尤其是 `Hy3AgentModelGateway` 在供应商侧读取 SSE 后汇总成整轮响应，前端收到的 Agent 进度不等于模型 Token 流。

### 5.2 接入一个新的只读业务任务

使用当前公开契约即可，工作落在任务定义与应用适配中：

| 接入对象 | 应用需要给出的内容 | 现有承载位置 |
|---|---|---|
| 输入与身份 | 任务类型、版本、业务输入；服务端确认的用户和数据范围 | `AgentRunRequest`、`AgentExecutionContext` |
| 任务生命周期 | 何时继续、澄清、失败；什么证据可接受；何时可以完成 | `AgentTaskPolicy` |
| 模型输入 | 任务目标、必要状态、证据摘要、输出约束 | `AgentPromptFactory` |
| 工具 | 描述与参数 Schema、来源调用、范围计划、模型可见结果投影、限额 | `ToolBinding` |
| 输出契约 | 输入、状态和制品 Schema；模型终稿解析及业务验收 | `AgentTaskBinding`、`ValidatedProposal` |
| 运行基础设施 | 模型网关、输入计量、运行存储、恢复存储与策略、事件、尝试账本 | 自动装配要求的应用端口 |

调用入口仍是现有 API：

```java
// request、context 均由应用完成身份校验和运行准备后提供。
AgentRunResult result = agentRuntime.execute(request, context);
```

这段代码只说明入口，不能掩盖前面的装配成本。当前自动装配检查 `AgentTaskResolver`、`AgentModelGateway`、`ModelInputMeter`、`AgentRunStore`、`AgentRecoveryStore`、`AgentRecoveryPolicyResolver`、`AgentEventSink`、`AgentAttemptLedger` 八类应用端口，并检查运行器和执行池。`AgentMetrics` 另有装配逻辑。

模型网关必须遵守发送许可、成本计量和尝试记录契约，不能在底层偷偷增加模型请求。工具来源也必须遵守预算和范围约束；仅声明 `readOnly=true` 不能从技术上阻止错误适配器发生写操作。

对于已经接入 SIA 的任务，复用其既有适配器；对于其他业务，先判断这些持久性和治理要求是否必要。若只需要轻量聊天，直接使用已有聊天能力或 Spring AI / LangChain4j 基础 API 可能更合适。

### 5.3 只靠配置不能补齐的能力

写工具、多 Agent、审批续跑、通用跨会话记忆和完整 Token 流不是改几个提示词或 YAML 就能获得的功能。若业务明确依赖它们，应比较成熟框架接入与 Nebula 扩展的成本；不能先把所有缺口列为自研任务。

## 6. 与三个框架的对比

### 6.1 定位与接入方式

| 对象 | 主要使用方式 | 相对 Nebula 的价值与代价 |
|---|---|---|
| Spring AI | `ChatClient`、模型适配、Advisor、工具、记忆、RAG、MCP 等组件组合 | Nebula 已复用其循环。直接使用更灵活；业务证据验收、预算收据和持久运行协议需应用组织 |
| LangChain4j | AI Services 接口、工具、ChatMemory；agentic 模块提供更高层编排 | Java 接口式接入更直接，通用组件较多；agentic 实验模块需要独立评估升级风险 |
| AgentScope Java 2.x | ReActAgent 执行核心；HarnessAgent 增加长任务运行设施 | 对子 Agent、Skills、审批、工作区等提供现成抽象；引入范围和运行设施更大，需验证现有业务集成成本 |
| Nebula | 任务绑定 + 业务策略 + 工具治理 + 应用基础设施端口 | 现有只读业务的权限、预算、证据和提交规范集中复用；初始装配重，通用能力覆盖窄 |

依据：[Spring AI 工具调用](https://docs.spring.io/spring-ai/reference/api/tools.html)、[LangChain4j AI Services](https://docs.langchain4j.dev/tutorials/ai-services/)、[AgentScope Java v2](https://java.agentscope.io/v2/en/intro)。

### 6.2 能力对照

下表描述官方组件或公开机制，不表示默认配置即可满足所有生产要求。

| 维度 | Nebula 当前 | Spring AI 核心 | LangChain4j | AgentScope Java 2.x |
|---|---|---|---|---|
| 单 Agent 工具循环 | 已有，基于 Spring AI | ToolCallingAdvisor | AI Services + tools | ReActAgent |
| 会话上下文 | run 内历史；跨 run 由应用导入 | ChatMemory 及存储组件 | ChatMemory / ChatMemoryStore | AgentState / state store |
| 流式交互 | 进度事件；无 Token 流接口 | call / stream | 流式 AI Services | typed event stream |
| 多 Agent 编排 | 未内置 | 官方提供代码组合范式；不是完整持久调度平台 | agentic 的序列、并行、Supervisor 等，实验性 | Harness 子 Agent，支持同步及后台协作 |
| 人工介入与恢复 | 澄清终态；过期收尾 | 需应用或额外组件组织完整审批/恢复 | agentic 文档提供人工步骤、挂起和状态存储机制 | 权限 ASK、确认反馈、会话状态恢复 |
| 写动作 | 明确禁止写工具 | 可注册有副作用工具，应用治理 | 可注册业务工具，应用治理 | 写工具、权限和可选沙箱 |
| Skills / 工作区 | 未内置 | 本次不把社区扩展计入核心 | 官方有 Skills 模块；具体稳定性按版本核对 | Harness 有 Skills、工作区和沙箱 |
| 业务结果验收 | 显式策略和已确认快照 | 应用自定义 | 应用自定义 | 可通过 Middleware / 工具等集成业务规则 |

官方依据按能力分别核对：

- Spring AI：[工具循环和流式](https://docs.spring.io/spring-ai/reference/api/tools/tool-calling-advisor.html)、[ChatMemory](https://docs.spring.io/spring-ai/reference/api/chat-memory.html)、[Agent 组合范式](https://docs.spring.io/spring-ai/reference/api/effective-agents.html)、[MCP](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-overview.html)。
- LangChain4j：[工具](https://docs.langchain4j.dev/tutorials/tools/)、[ChatMemory](https://docs.langchain4j.dev/tutorials/chat-memory/)、[agentic 与实验性声明](https://docs.langchain4j.dev/tutorials/agents/)、[Skills](https://docs.langchain4j.dev/tutorials/skills/)。
- AgentScope Java：[上下文与状态](https://java.agentscope.io/v2/en/docs/building-blocks/context)、[权限与人工确认](https://java.agentscope.io/v2/en/docs/building-blocks/permission-system)、[子 Agent](https://java.agentscope.io/v2/en/docs/harness/subagent)、[沙箱](https://java.agentscope.io/v2/en/docs/harness/sandbox)。

持久会话、审批恢复、工作流检查点和任意副作用的准确续跑是不同能力。其他框架有恢复机制，也不能据此承诺外部写操作只执行一次；幂等、事务边界和故障恢复仍需结合具体应用验证。

### 6.3 Nebula 的优势具体在哪里

**业务完成条件由程序确认。** `AgentTaskPolicy` 把继续取证、接收证据和最终验收显式化。对候选评估这类要求证据完整的业务，应用不用只依赖模型的一句「完成」。价值取决于策略本身是否正确，不能消除证据失真或策略遗漏。

**权限、预算和结果投影贯穿同一运行。** 工具目录和范围在运行中受控；发送前申请许可，调用尝试和成本有明确收据；工具可以把模型可读内容与持久制品分开。这与 SIA 的数据授权、调用成本和事实追溯需求直接对应。外部来源若绕开契约，这些保证仍会失效。

**已有消费者的规则与存储可以复用。** SIA 已有真实网关、任务绑定、数据库存储和澄清续接。替换框架时，这些业务语义仍要迁移，不能只比较创建 Agent 的代码行数。

这些是 Nebula 已落实的取舍，不是其他框架做不到的独占能力。尤其 AgentScope Java 2.x 已有工具权限、人工确认和沙箱，把对手概括成「会调用工具但不做治理」不符合当前资料。

### 6.4 不足与维护成本

**接入成本偏高。** 初学者在看到一次完整循环前，要理解策略、Schema、身份、工具投影、预算、存储、恢复和事件。只做轻量 Agent 时，这些要求会显得过重；已有应用基础设施能否复用，决定实际成本。

**通用能力没有随底座自动获得。** 当前网关采用文本和整轮结果，限制了流式、多模态等能力的透传。升级 Spring AI 也不会自动补齐 Nebula 公共协议和应用适配。

**任务形态偏向只读取证。** 固定 task binding、非空工具集合、强业务验收和禁止写工具适合受控分析；对开放式研发、办公自动化和多 Agent 长任务并不完整。

**抽象与依赖之间仍有耦合。** 对外 API 中性，但当前自动装配要求具体的 `SpringAiAgentRuntime` 和 `DefaultAgentRunRecovery`。不能从「接口不引用 SDK」推导出可随意替换任意 Agent 引擎。

**生态收益与维护责任需要同时计算。** Nebula 要持续维护协议转换、SDK 生命周期对齐、预算与恢复语义以及消费者适配。外部框架扩展同类能力后，应重新核算保留自定义实现的收益，而不是按历史选择长期固定。

## 7. 按实际业务判断是否合适

| 业务需求 | 当前判断 | 理由 |
|---|---|---|
| 已有 SIA 的只读分析、候选评估、证据汇总 | 优先复用现有 Nebula 接入 | 核心能力和业务适配已存在；没有证据要求整体更换 |
| 简单聊天、固定一次检索问答 | 先使用已有聊天/RAG组件或基础框架 | 完整 Agent 运行协议可能带来不必要的装配成本 |
| 新的受控只读 Agent | 可以使用 Nebula | 先确认应用是否需要并能提供其存储、预算与权限契约 |
| 长期个人助理、多 Agent 分工、人工审批续跑 | 当前 Nebula 不完整 | 应评估成熟运行设施，不能把普通工具包装直接当成协作平台 |
| 自动修改代码、执行测试或操作业务系统 | 当前 Nebula 明确不足 | 写工具被禁止，沙箱、审批和副作用恢复也不完整；AgentScope Java Harness 是可进一步验证的候选，不是本次已确定的替代方案 |

评价标准应是同一个真实任务：所需能力能否覆盖、业务授权是否保留、失败后能否安全处理、接入与长期维护需要多少自定义代码。没有实际需求的能力缺口无需立即补齐；本次不据此生成开发排期。

## 8. 为什么 Demo 容易理解，而这里难理解

Demo 把消息、模型、工具和循环放在同一处；Nebula 把它们分到契约模块、Spring 执行模块和应用适配中。与此同时，示例使用确定性假模型，重点是验证契约，既没有展示真实决策变化，也没有直接暴露真实业务的接入入口。

所以存在两类问题：一类是阅读入口与示例表达不够清楚；另一类是运行层本身选择了较重的业务协议。前者通过现有调用链说明就能改善，后者要按业务适配成本判断。不能把理解困难全部归因于读者，也不能因此认定 Agent 核心不存在。

阅读时只沿一条线：先看 SIA 的调用入口和绑定，再看 `SpringAiAgentRuntime`、`AgentRunSession.before/after/executeTools`，最后按需要查预算、存储和恢复。无需先开发新的观察工具或把所有接口重写一遍。

## 9. 本地源码索引

下列行号以本次读取为准，链接指向实际源码；后续代码变化可能使行号移动。

| 依据 | 文件与位置 |
|---|---|
| 运行入口、已有 run 处理 | [SpringAiAgentRuntime.java:78](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/SpringAiAgentRuntime.java:78) |
| 上下文、澄清、工具、终稿 | [AgentRunSession.java:67](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/AgentRunSession.java:67) |
| 单 run 历史 | [AgentHistory.java:9](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/AgentHistory.java:9) |
| 模型协议与文本桥接 | [GatewayChatModel.java:28](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/GatewayChatModel.java:28) |
| 绑定要求 | [AgentTaskBinding.java:16](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/model/AgentTaskBinding.java:16) |
| 运行基础设施装配 | [AgentRuntimeConfiguration.java:152](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/autoconfigure/nebula-autoconfigure/src/main/java/io/nebula/autoconfigure/ai/AgentRuntimeConfiguration.java:152) |
| 写工具限制 | [ToolCatalogSnapshot.java:28](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/tool/ToolCatalogSnapshot.java:28) |
| 工具并行、预算预留 | [ToolExecutor.java:65](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/tool/ToolExecutor.java:65) |
| 模型调用与收据 | [AgentModelExecutor.java:64](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/context/AgentModelExecutor.java:64) |
| 事件内容 | [AgentEvent.java:8](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/event/AgentEvent.java:8) |
| 过期恢复边界 | [DefaultAgentRunRecovery.java:61](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/recovery/DefaultAgentRunRecovery.java:61) |
| RAG 桥接 | [AgentRagExecutionContexts.java:18](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/AgentRagExecutionContexts.java:18) |
| MCP 工具桥接 | [McpAgentToolSource.java:89](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/mcp/McpAgentToolSource.java:89) |
| MCP 能力限制 | [SpringAIMcpClientService.java:188](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/mcp/SpringAIMcpClientService.java:188) |
| 确定性示例 | [DeterministicModelGateway.java:47](/Users/andy/DevOps/SourceCode/nebula-projects/nebula/examples/agent-example/src/main/java/io/nebula/examples/agent/port/DeterministicModelGateway.java:47) |
| SIA 真实入口 | [DeepAnalysisApplicationService.java:61](/Users/andy/DevOps/SourceCode/vocoor-projects/source-insight-ai/source-insight-llm/source-insight-llm-service/src/main/java/com/vocoor/insight/llm/agent/application/DeepAnalysisApplicationService.java:61) |
| SIA 任务装配 | [SiaRunBindingFactory.java:68](/Users/andy/DevOps/SourceCode/vocoor-projects/source-insight-ai/source-insight-llm/source-insight-llm-service/src/main/java/com/vocoor/insight/llm/agent/application/SiaRunBindingFactory.java:68) |
| SIA 跨运行材料导入 | [SiaRunPreparation.java:63](/Users/andy/DevOps/SourceCode/vocoor-projects/source-insight-ai/source-insight-llm/source-insight-llm-service/src/main/java/com/vocoor/insight/llm/agent/application/SiaRunPreparation.java:63) |
| SIA 模型网关 | [Hy3AgentModelGateway.java:195](/Users/andy/DevOps/SourceCode/vocoor-projects/source-insight-ai/source-insight-llm/source-insight-llm-service/src/main/java/com/vocoor/insight/llm/agent/model/Hy3AgentModelGateway.java:195) |
| SIA 存储适配 | [MatchingAgentRunStoreAdapter.java:36](/Users/andy/DevOps/SourceCode/vocoor-projects/source-insight-ai/source-insight-llm/source-insight-llm-service/src/main/java/com/vocoor/insight/llm/agent/persistence/MatchingAgentRunStoreAdapter.java:36) |
