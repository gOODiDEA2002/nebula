# Nebula Agent 模块总体与详细设计

> 2026-09-12 H1 历史折叠及兼容性增量见[本地验收](../verification/agent-runtime/2026-09-12-local-implementation.md)；本页保留原设计基线。

> 实现分册：[Nebula Agent 模块详细实现文档](agent-framework-implementation.md)，按 2026-09-06 已确认的顺序推进；分册展开模块、接口、迁移和工作包，不把实施授权当作验收通过。

> 状态：设计 v1.2，2026-09-06 实施时点修订；按用户要求基于实现分册进入正式模块，剩余验证同步迁入，F0 与发布门槛未通过。采用 A 作为唯一实现方向；现有基础代码不等于完整 Runtime。既有证据见 [F0 执行探针](../verification/agent-runtime/2026-09-05-f0-runtime-probe.md)。
> 版本记录：v1 的核查基线为 `b81ec4d1`；本轮工作区基线为 Nebula `58ebd3f0`，仍为 `2.1.1-SNAPSHOT`、Java 21、Spring Boot 4.1.0、Spring AI 2.0.0。基线更新不代表构建或生产通过。
> 并行变更：[RAG 小修](rag-followup-fixes-design.md)已进入当前源码版本，本轮不重做其实现与验收。Agent 设计文件仍未提交，实施前需记录设计提交和不可变依赖制品。
> 首个业务消费者：SIA；v1.1 核查基线为 `7171bd9e`，本轮工作区 HEAD 为 `5ad8213c`。本次定向核对依赖、模型适配与重排实现，未重做完整业务源码或生产核查。业务配套：仓库 `source-insight-ai`，路径 `docs/design/30-nebula-agent-sia-deep-analysis-design.md`，v1.2。
> 评审与回复：同一 SIA 仓库的 `docs/ai/2026-09-05-nebula-agent-sia-deep-analysis-design-review.md`、`docs/ai/2026-09-05-nebula-agent-sia-deep-analysis-design-review-reply.md`。原审批状态不因本次修订改变。
> 用户方向：基础能力下沉框架，SIA 聚焦业务。Nebula 统一承载接入与治理；执行内核优先复用，F0 比较后只选择一个生产实现，不预设全部自研。第二轮评审文件为 SIA 仓库 `docs/ai/2026-09-05-nebula-agent-sia-deep-analysis-design-review-v2.md`，历史评审原文保持不变。

## 1. 目标与设计边界

新增 `nebula-ai-agent`，提供可嵌入业务服务的统一 Agent 契约与治理入口。它规定「模型提出下一步 → 受控工具执行 → 更新上下文和制品 → 判断是否继续」的执行语义；循环可由通过 F0 的第三方扩展实现或最小自研内核驱动。业务应用提供工具、任务规则、模型接入和存储适配器。

框架的交付标准是：另一个业务应用可以通过实现稳定接口接入，不需要复制 SIA 的编排器，也不需要理解供应商、物资编码或 Vocoor 的认证规则。

本设计包含执行适配、工具目录与执行、预算、上下文、事实与制品协议、运行状态、事件、指标、自动配置、MCP 适配及接入验收。先复用已满足契约的能力，仅实现经验证的缺口；功能清单不等于自研清单。业务推荐算法、供应链角色卡、主站权限规则、业务数据库和 UI 留在应用侧。

当前需求使用单运行时即可。多 Agent 协商、通用图编排产品、长期记忆、无人值守写操作、通用低代码编排器均无已确认需求，不进入本次范围；不排除所选库内部用图实现执行。服务端重启后的任意步骤自动续跑也不作为首版承诺；首版必须保留已提交结果并明确中断原因。已有检查点能力不自动成为业务续跑承诺。

### 1.1 保留的价值与明确的不足

- 保留价值：复用 Java/Nebula 的模型、RPC 和 RAG；统一目录版本、字段投影、权限、预算及业务完成入口。相对于新增跨语言服务可减少部署边界，但相对于其他 Java 方案的成本优势尚未证明。
- 业务资产：候选连续性、认证和产品语义、Claim 校验与报告模板属于 SIA，可迁移到不同执行实现；不得作为必须自研循环的理由。
- 当前不足：Agent 模块尚未实现，首版不支持任意步骤故障续跑，缺少本模块实际运行、追踪和评估证据。只读运维诊断的文字走查不能证明通用性已被第二个业务验证。
- 待验证假设：自研代码更少、性能更好、成本更低或更易维护，均需 §15.1 的同口径证据；没有数据时不使用优于行业框架的结论。

## 2. 最新实现核对

下表是源码事实，不能代替对应依赖已经发布、SIA 生产已经启用的证明。

| 能力 | 当前事实 | 对新设计的影响 |
|---|---|---|
| Chat 工具协议 | `ChatRequest.tools/toolChoice`、`ChatResponse.toolCalls`、`ChatMessage.assistantToolCalls/toolResponse` 已存在 | 复用 `nebula-ai-core` 模型，不复制 SIA 的消息 DTO |
| 同步工具结果 | `SpringAIChatService` 映射工具定义和结果；`DeclaredToolCallback.call` 抛错，禁止隐藏执行 | 可作为通用模型适配器的基础，仍需真实模型契约测试 |
| 流式工具协议 | `ChatStreamChunk` 明示并行多工具拼装不保证；该类型没有 usage 字段 | 不能直接替换 SIA 已有完整轮次聚合通道 |
| RAG | `DefaultRagPipeline` 已包含查询变体、混合检索、重排、清洗、上下文、生成、引用与指标 | Agent 调用已有 RAG，不再实现检索与重排管线 |
| 仅检索 | `RagQuery.generateAnswer=false` 跳过最终答案生成 | 可用于证据工具；查询改写或 LLM 重排仍可能调用模型 |
| 索引治理 | `IndexingPipeline`、`ReindexPipeline`、多 Sink 与版本切换已存在 | 文档版本与原文定位由索引/业务元数据提供 |
| 默认安全和引用 | `RagAutoConfiguration` 可装配 Noop 清洗、Noop 引用处理、Noop 重排 | 配置声明不等于启用，更不等于语义正确性保证 |
| MCP Client | `SpringAIMcpClientService` 仍是空目录和空 JSON 的占位实现 | 新 Agent 不得接到该占位实现上 |
| MCP Server | 有 Spring AI Server 依赖；`McpServerService` 为内存注册，`McpToolAdapter` 未见实际注册消费点 | 依赖存在不能当成工具已经对外发布 |
| Agent 核心 | 当前未发现 `nebula-ai-agent` 模块或 `AgentRuntime` 实现 | 本文是新增模块设计，不是已有能力说明 |

代码依据见附录 A。已有 [RAG R4 设计](rag-optimization-r4-detailed-design.md)与 [RAG 示例设计](rag-example-design.md)继续作为 RAG 的设计来源。

### 2.1 行业方案与本次候选

下表是 2026-09-05 官方资料与本地依赖的比较，不是本项目的运行验收。A/B 为 F0 必须评估的直接候选；C 为条件候选。其余为能力参考，不增加本次跨语言服务或并行生产内核。

| 编号 / 方案 | 已有能力或设计状态 | 本次用途与限制 |
|---|---|---|
| A：Spring AI 扩展 | 已有工具循环、执行管理和扩展机制；2.0.0 API 提供 ToolCallingAdvisor 装配控制与执行管理器注入 | 优先验证；通过扩展承载统一治理，不预先否定 SDK 循环，也不直接采用未经治理的默认工具执行。[参考](https://docs.spring.io/spring-ai/reference/api/tools.html)、[2.0.0 API](https://docs.spring.io/spring-ai/docs/2.0.0/api/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.Builder.html) |
| B：Spring AI Alibaba Agent / Graph 适配 | 已有 Agent、Hook、检查点与人工介入 | 直接 Java 对照候选；锁定具体制品后验证 Boot 4.1 / Spring AI 2.0 / Jackson 3 / Hy3，当前不声称兼容。[参考](https://java2ai.com/en/docs/frameworks/agent-framework/advanced/human-in-the-loop/) |
| C：最小自研内核 | 本文 v1.1 的循环方案，仅有设计 | 仅在 A/B 存在已验证的硬缺口或显著维护代价时评估；复用模型、MCP、Schema、观测基础，不自研协议栈；与 A/B 接受相同验收 |
| LangChain4j Agentic | 工作流、持久化与恢复；官方仍标实验性 | Java 备选参考；引入另一套 AI 抽象的迁移成本待评估，本次不默认增加第四个执行实现。[参考](https://docs.langchain4j.dev/tutorials/agents/) |
| LangGraph | 检查点、人工介入与故障恢复 | 用于识别恢复能力差距；采用 Python 服务不在本轮范围。[参考](https://docs.langchain.com/oss/python/langgraph/persistence) |
| PydanticAI | 类型化输出与自定义结果校验 | 用于校验设计参考；结构有效不等于业务事实正确，不能替代 SIA 语义规则。[参考](https://pydantic.dev/docs/ai/core-concepts/output/) |

Spring AI 默认参考页当前显示 2.0.1，本项目为 2.0.0。文档足以证明存在复用途径，不足以证明具体 Hook 时机、并发、重试和流式语义满足本文；这些由实际依赖源码与契约测试决定。其余框架当前文档也不能代替候选版本锁定。

## 3. 模块与依赖

```mermaid
flowchart TB
    APP["业务应用：SIA<br/>任务规则、工具、报告、存储适配"] --> AG["nebula-ai-agent<br/>统一契约与治理端口"]
    APP --> RAG["nebula-ai-rag<br/>检索与索引治理"]
    AG --> CORE["nebula-ai-core<br/>Chat 与工具消息模型"]
    RAG --> CORE
    SPRING["nebula-ai-spring<br/>Spring AI / MCP / 入选执行适配"] --> CORE
    SPRING -. "可选依赖" .-> AG
    SPRING -. "已有可选依赖" .-> RAG
    AUTO["nebula-autoconfigure<br/>集中装配"] --> AG
    AUTO --> SPRING
```

模块职责如下；第三方执行适配的具体包与制品布局由 F0 冻结，不为未入选内核提前建模块：

| 位置 | 提供什么 | 不得包含什么 |
|---|---|---|
| `infrastructure/ai/nebula-ai-agent` | 公共契约、工具治理、预算、上下文投影、事件与指标端口；仅 C 入选时提供最小自研驱动 | Spring AI/MCP/Graph SDK 类型、Servlet、Redis/RPC 客户端、SIA 类 |
| `infrastructure/ai/nebula-ai-core` | 复用现有 Chat 消息、工具声明与调用模型 | 供应商、角色卡、报告 DTO |
| `infrastructure/ai/nebula-ai-spring` | MCP 真实客户端、Spring AI 桥接；A 入选时的执行适配，B 的依赖隔离布局在 F0 确定 | SIA 工具绑定、Vocoor 字段与权限逻辑；未入选内核的强制依赖 |
| `autoconfigure/nebula-autoconfigure` | `AgentAutoConfiguration`、可选 MCP 子配置、资源生命周期 | 默认连接生产服务、默认放开所有工具 |
| `examples/agent-example` | 中性业务示例，展示完整调用、澄清、失败、取消、结果重放 | SIA 企业样例、凭证、声称已验证的生产供应商 |
| SIA | `Hy3AgentModelGateway`、业务策略、RPC/REST 工具、证据映射、Redis/任务存储和 SSE 适配 | 第二套通用循环、第二套 RAG |

公共签名不泄漏第三方类型。通用治理的无供应商依赖实现可以与契约同模块；第三方驱动放在适配侧，不能为了满足旧包布局而重写现成循环。`nebula-ai-spring` 对 Agent 为可选依赖，不形成 `agent -> spring -> agent` 环。若 B 的依赖无法在现有模块安全隔离，F0 必须说明单独适配制品的必要性和装配方式，再冻结布局。

`AgentRuntime` 是业务唯一入口，不要求其实现类包含手写 while 循环。运行时只绑定一个执行驱动；F0 的候选测试不进入生产自动选择或失败切换。首版不建设通用多内核插件平台，不维护未入选实现。既定序列与治理不变量由所选实现证明，不能同时由第三方驱动和外围自研循环各自重试、推进或宣布完成。

`nebula-starter-ai` 不强制携带 Agent 模块；业务显式声明依赖，配置 `nebula.ai.agent.enabled=true` 后装配。单纯引入 JAR 不启动线程、网络或中间件连接。

RAG 与 Agent 是并列模块。当前由 SIA 的知识工具连接二者；没有第二个通用消费者前，不新增 `agent-rag` 桥接模块。

## 4. 通用机制与业务决策

| 通用机制：Nebula | 业务决策：应用 |
|---|---|
| 适配入选执行驱动，保证一轮的受控语义 | 当前缺什么资料，下一阶段允许哪些能力 |
| 校验工具目录、输入结构、执行预算 | 企业是否满足目标品类、认证与地域要求 |
| 保存类型化事实与引用关系 | 哪种来源能证明认证，评分是否可比较 |
| 调用任务策略确认是否可结束 | 某张卡的最小交付物和完整完成条件 |
| 执行允许的条件修改提议 | 哪些采购条件不可放宽、哪些偏好可调整 |
| 生成通用事件和状态 | UI 文案、供应商表格、推荐理由和操作入口 |
| 调用原子提交端口 | 数据放在哪个业务库、保留多久、谁可以删除 |

阶段和规则通过应用实现的 `AgentTaskPolicy` 执行。框架不解释任意 YAML 表达式，也不提供字符串脚本规则引擎；应用可把自己的 YAML 编译为类型化任务定义，并拒绝无人消费的配置字段。

## 5. 核心契约

以下为首版建议签名和字段语义，状态是「拟新增」。辅助值类型在同一模块定义，均不可变；不表示当前已可编译调用。它们描述业务入口、治理与模型边界，不冻结驱动内部结构；F0 可合并重复的内部适配层，但不能删除验收约束或把 SDK 类型传给业务。

```java
public interface AgentRuntime {
    AgentRunResult execute(AgentRunRequest request, AgentExecutionContext context);
}

public interface AgentModelGateway {
    ChatResponse nextTurn(ChatRequest request, AgentExecutionContext context);
}

public interface AgentTaskPolicy {
    TaskAssessment assess(AgentRunView run);
    TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result);
    FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal);
    TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason);
}

public interface AgentToolSource {
    ToolCatalogFragment discover();
    AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context);
}

public interface AgentToolPolicy {
    ToolDecision authorize(AgentRunView run, ResolvedTool tool, ToolInvocation invocation);
}

public interface AgentRunStore {
    BeginRunResult begin(AgentRunRequest request, AgentExecutionContext context);
    CommitResult commit(String runId, long expectedRevision,
                        AgentRunSnapshot snapshot, AgentExecutionContext context);
    Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context);
}

public interface AgentEventSink {
    void accept(AgentEvent event);
}

public interface AgentRunRecovery {
    RecoveryResult markExpired(String runId, long expectedRevision,
                               AgentExecutionContext context);
}
```

`AgentRunRequest` 包含 `runId/sessionId/messageId/taskDefinitionId/taskDefinitionVersion`、应用输入与先前快照引用。业务身份来自服务端 `AgentExecutionContext`，不能采信用户消息或工具参数中的身份字段。

`TaskAssessment` 返回 `CONTINUE / CLARIFY / FINALIZE / FAIL`、允许工具 ID、缺失证据描述和允许的预算档案。它不能提高运行时已经固定的总预算或身份权限。

其中 `allowedToolIds` 是本阶段的上限。每次调用还必须通过 `AgentToolPolicy.authorize`，后者只能收窄，不能开放阶段外能力；有效集合为「本次目录 ∩ 身份权限 ∩ 阶段允许 ∩ 调用级允许」。任意一层拒绝即不执行。`gaps` 是通用的缺失输入/任务要求列表，证据只是 SIA 的一种要求，不强制所有消费者建立事实账本。

`acceptToolResult` 只将已校验结果转换为业务状态和制品，不允许直接调用另一个工具。下一轮仍通过唯一执行器。这样业务策略可以自由演进，工具治理不会被绕过。

`finalizeResult` 返回经业务校验的制品与 `COMPLETE / PARTIAL / REJECTED`。模型停止调用工具只表示提出终稿，不代表业务完成。拒绝时返回可补齐的原因；运行时只能在既定预算内继续，不能无限修复。

COMPLETE 映射为 run 的 COMPLETED，PARTIAL 映射为 PARTIAL；REJECTED 不是终态。所有策略方法只作确定性判断与状态转换，不直接调用模型或业务工具；需要补充输入/证据时通过下一轮允许工具表达。

框架按任务注册的 `ProposalSchema` 解析模型终稿，先完成结构校验，再生成 `ValidatedProposal(schemaId, schemaVersion, payload)`；这只证明结构，不证明事实正确。非法 JSON、额外字段、超长内容按统一拒绝原因进入有限修复循环。`finalizeResult` 负责语义与完成条件，不再接收裸 `ChatResponse`。SIA 的结构化建议是其中一种 payload。

`finishWithAvailableResult` 不调用模型或工具，从已提交或当前已校验状态生成 `PARTIAL / FAILED / CANCELLED` 决定。它用于预算耗尽、通道失败和恢复收尾，不把最后一段未校验模型文本当成部分制品。`CLARIFIED` 由 `assess` 的结构化追问提交；正常完成仍走 `finalizeResult`。

`AgentRunStore` 表示业务持久提交端口，不绑定 Redis。`begin` 按应用作用域和 `sessionId/messageId` 幂等；同一键不同输入摘要必须拒绝。`commit` 使用版本比较，终态不可被后续写入覆盖。

存储端口显式接收服务端上下文，适配器检查身份与数据范围；不能仅凭模型可见的 runId 授权读取或提交。历史读取使用新的受信上下文，不依赖原执行线程的隐式身份变量。

### 5.1 字段契约与 F0 产出

以下是 v1.2 必须落实的字段集合；F0 将其转换为完整 JSON Schema/Java 值类型与可执行示例，不得只生成同名空类。ID 使用非空字符串，时间使用 UTC 时间戳，时长使用毫秒整数，金额/评分等业务数值由应用定义单位。必填字段不能以 null 代替；可选与未知必须分别表达。

| 类型 | 必填字段及类型 | 可选字段 / 校验 |
|---|---|---|
| `AgentRunRequest` | runId/sessionId/messageId/taskDefinitionId/version：ID；input：JSON object；inputHash：string | previousSnapshotRef；所有输入限长由任务 Schema 固定 |
| `TaskAssessment` | decision：上述四态；phase：ID；allowedToolIds：去重 ID 数组；gaps：RequirementGap 数组 | clarification：仅 CLARIFY 必填；预算只能收窄 |
| `RequirementGap` | requirementId/code：ID；kind：INPUT/OUTPUT/EXECUTION；blocking：boolean；allowedRemedies：ID 数组 | 无补救能力时数组为空；不包含可执行脚本 |
| `AgentToolDescriptor` | 四级标识、input/output schema、readOnly、requiredScopes、limits、projectionPolicyVersion | 每个绑定声明批量模式、分页及嵌套调用成本 |
| `AgentToolResult` | invocationId、status、modelView、artifacts、coverage、usage、sourceTrace | error：失败类必填；不得以空列表替代失败 |
| `ValidatedProposal` | schemaId/schemaVersion；payload：已校验 JSON object | 业务 Schema 版本必须属于当前任务定义 |
| `TaskUpdate` | schemaVersion/runId；state：JSON object；artifacts；entities：类型化实体索引 | state/payload 仍须通过应用版本的 Schema；不得携带 SDK 会话或凭证 |
| `FinalizationResult` | schemaVersion；outcome：COMPLETE/PARTIAL/REJECTED；artifacts；requirementResults；reasons：原因码数组 | 接受必须有制品，REJECTED 无制品且须有原因；结构通过不代表业务完成 |
| `TerminalDecision` | outcome、reasonCode、artifacts、requirementResults | 没有有效制品不得 PARTIAL；取消允许保留已提交制品 |
| `AgentRunSnapshot` | runId、revision、status、task/catalog/schema 版本、输入引用、预算计数、制品/实体索引 | 运行期租约；终态只增审计记录，不覆盖结果 |
| `RecoveryResult` | outcome：FINALIZED/NOOP/CONFLICT；runId、observedRevision | FINALIZED 含已提交终态；NOOP 表示未过期或已有终态；CONFLICT 只允许重读，不启动模型/工具；身份/存储错误沿用标准错误通道 |

F0 的每份 Schema 必须给出 required、枚举、字符串/数组/字节上限、未知字段行为、合法与非法示例。G-SCHEMA 优先评估 SIA governance 已使用的 networknt `3.0.6`；当前有实际依赖和调用，不等于本模块的草案、资源限制、Boot 4/Jackson 3 兼容矩阵已通过。

F0 持久协议实施细节（2026-09-06）：`RunProtocol.Request/Snapshot` 是上述请求/快照的可执行契约候选，不是已发布 API。快照保存原请求、六项策略版本、完整已选工具描述、预算档案/计数/修复次数、阶段、业务状态、制品与实体索引、租约/执行截止和最新事件位置；不保存凭证、线程对象或模型会话。公共值类型只使用不可变标准 JSON 数据，不暴露 Jackson/SDK 对象。外壳拒绝未知字段及必填 null；input/state/制品 payload 的应用字段由相应版本的业务 Schema 校验，显式业务 null 不被序列化器删除。

请求摘要按 `taskDefinitionId/taskDefinitionVersion/input/previousSnapshotRef?` 排序对象键、保留数组顺序、精确规范化十进制后计算 SHA-256；run/session/message 与受信身份分别参与运行和存储幂等，不混入可变客户端数据。该算法是本协议版本的约定，不声称实现 RFC 8785；大小写、Unicode 和数组顺序不作语义猜测。原输入改变必须拒绝复用，25.00 与 25 等价但高精度差值不得丢失。

候选资源边界为每个 input/state/制品 payload 1 MiB UTF-8、快照外壳 4 MiB、JSON 深度 32/节点 65,536、目录/制品各 128 项、实体/证据引用各 2,000 项。运行序号受既定 JavaScript 安全整数限制；预算计数保持 Java long 精度，已观测 Token 超界只允许附 TOKEN_BOUND_VIOLATION 保存，不能为符合上限而改成零。边界已有 F0 本地拒绝用例，不是已测生产容量。正常工具轮和拒绝修复轮先提交完整快照，再开始下一模型轮；中间快照不增加用户历史 turn。中断仅由原版本策略收尾，不依据快照自动恢复模型/工具调用。

已提交预算不等于完整持久尝试账本；下次提交前中断的尝试可能未记录，不允许从旧计数推导未发送或费用为零。读取端除了核对存储镜像，还须按原版本校验应用状态/制品。实体索引按类型化身份集合核对，不能依赖 Map 迭代顺序；业务候选和报告数组保持原顺序。完整快照确认也必须包含预算和目录，同报告不代表同一次提交。以上机制的实际六卡轮次和中断证据见[执行记录 §2.8](../verification/agent-runtime/2026-09-05-f0-runtime-probe.md#28-完整请求与实际轮次快照)。

F0 结果协议实施顺序（2026-09-06）：继续把表中工具结果、策略判断、结构化提议、状态更新和终结决定转为封闭外壳，复用同一 JSON 编解码、制品与资源校验。`coverage` 保存完整请求主体、返回/模型可见数量和完整性原因；`usage` 保存本调用实际远端/模型次数、已计 Token 与估算次数；`sourceTrace` 区分范围检查、是否已分发、来源状态和已知/未知版本。拒绝、超时、失败与取消必须有错误码，不以空记录冒充 EMPTY；未分发不得声称发生实际调用。

模型只接收该结果的显式投影，不接收制品、完整来源追踪或使用量外壳。工具结果总计沿用 SIA 256 KiB，模型回复包括状态/覆盖等元数据在内沿用 16 KiB；投影后再次检查，最小元数据不适配时明确拒绝。业务记录和 Evidence 仍由 SIA Schema 校验，公共外壳不证明真实源身份、认证或来源穷尽。提议只能经当前任务登记的 Schema 生成 `ValidatedProposal`，结构失败不得调用语义评估。首版策略不返回可调高预算的字段，预算保持运行受理时的固定档案。

上述为已批准契约的可执行候选细化，不是新增生产接口或门禁通过声明。已在 F0 `ExecutionProtocol` 实现六种外壳，SIA 同一 SDK 的正常、意图、拒绝和失败分支实际消费；各业务状态和终结判定仍由 SIA 决定。新增框架 32 项、SIA 52 项及原六卡两入口三结果的消费断言通过，详见[执行记录 §2.9](../verification/agent-runtime/2026-09-05-f0-runtime-probe.md#29-公共执行结果协议)。来源追踪目前是映射后夹具的一次聚合读取，不表示真实双源分区健康、跨 run 授权或完整持久尝试账本已验证。

## 6. 工具目录与执行

### 6.1 标识与快照

- `toolId`：稳定领域能力 ID，例如 `knowledge.search`。
- `bindingId`：具体来源与版本，例如 `mcp.knowledge.search.v1`。
- `wireName`：本次发给模型的唯一调用名。
- `catalogRevision`：本次运行固定的完整目录版本。

目录必须深复制工具 Schema 和绑定元数据。远端 `tools/list_changed` 只能生成下一版目录；正在运行的工具定义、绑定和结果解析器不随之变化。

同一 `toolId` 多来源绑定在目录生成时选定一个，或由应用显式定义不同语义的工具。不能把两个不同数据口径的同名工具同时交给模型随机选择。

### 6.2 描述字段与验证

`AgentToolDescriptor` 包含标识、说明、input/output schema、读写性质、所需权限、数据等级、超时档案和返回上限。Schema 使用标准 JSON 数据表示，公共接口不泄漏 Jackson `JsonNode` 或 MCP SDK 对象。

字段投影也随目录换版：`ProjectionPolicy` 包含 `modelFields/artifactFields` 的字段路径、允许数据等级、字段上限和 `maskingRuleId`；未列字段默认拒绝。数据等级统一为 PUBLIC/DELEGATED/INTERNAL/SECRET：PUBLIC 仍需用途检查，DELEGATED 需当前用户授权，INTERNAL 仅内部处理，SECRET 不进入模型、制品和普通日志。自定义转换器需有稳定 ID 与测试，不能在工具里随意序列化原始响应。

Schema 校验器是执行器的必要依赖。标准草案版本、未知关键字、引用解析与超深 JSON 的行为必须固定：首版禁止网络 `$ref`，不支持的 Schema 在目录发布时拒绝，不能静默忽略。具体校验库需要通过 Boot 4/Jackson 3 兼容性探针后冻结，列入 §15 的 G-SCHEMA；不自行宣称手写字段检查等价于完整 JSON Schema。

F0 登记候选规则（2026-09-06）：首批全部 26 份 SIA Schema 实测最大为 17,976 字节、314 个节点；原探针 256 节点上限不足。候选调整为每份 64 KiB、512 个 Schema 节点、4,096 个保守展开节点，原引用循环/外部引用拒绝不变；这不是业务制品体积上限。先进行资源与受支持关键字检查，再用库内置 Draft 2020-12 元 Schema 检查规则本身，最后编译，禁止按未知关键字成功登记。后续 SIA 状态/搜索快照各 1 份、框架恢复/事件 3 份、请求/快照 2 份和执行结果 6 份，当前 39 份规则全部使用同一登记器。

引用身份仅允许本地 `$defs` 与规范 JSON Pointer 转义 `~0`/`~1`；百分号编码和其他波浪号转义拒绝，避免登记预检与库解析使用不同目标。`format` 首版只允许启用断言的 `date-time`，未知格式拒绝，不允许无效格式名静默降为注释。

`pattern` 仅评估有界 ASCII 子集：首尾锚定，首个字符类固定一个字符，可接第二字符类的有限 `{min,max}` 重复；字符类仅字母、数字、下划线、末尾连字符与同类升序范围。表达式不超过 128 字符，匹配长度不超过 256，且 Schema 显式声明 `type=string` 和相容的 `maxLength`。分组、选择、反向引用、转义类、否定类、无界重复和其他模式拒绝，不声称支持任意正则或完整 ECMA-262。业务仍使用原句柄规则，不删除它以规避框架检查；实际校验由 networknt 执行。该候选须通过全部业务 Schema、有效/无效制品及恶意规则验证，尚不等于 G-SCHEMA 整体通过。

### 6.3 唯一执行顺序

1. 解析 `wireName`，匹配当前快照中的工具。
2. 检查当前身份、任务阶段和数据权限。
3. 校验 Schema、分页、数组和字符串上限。
4. 计算剩余预算，取得来源并发许可。
5. 对允许复用的只读调用去重；调用具体绑定。
6. 校验输出结构，应用来源专属字段映射和数据分级。
7. 收集标准事实、制品、模型可见数据和状态。
8. 在调度线程合并结果、提交快照，再推进业务阶段。

同轮模型明确返回的互不依赖调用可以并发；结果按调用顺序处理。两个有数据依赖的调用必须跨轮执行，不能猜测另一工具尚未返回的 ID。

去重键至少包括运行 ID、绑定版本、规范化参数与身份/数据范围摘要。缓存不能跨用户复用私有结果，失败不作为成功缓存；确需重新读取时通过策略允许的刷新标记实现。

结果状态区分 `OK / EMPTY / PARTIAL / DENIED / SCOPE_REJECTED / FAILED / TIMED_OUT / CANCELLED`，其中 `SCOPE_REJECTED` 是独立状态：调用被允许但请求的数据不在本次运行范围内，派发前拒绝且不计用量；`DENIED` 指调用权限本身被拒。`EMPTY` 只表示成功查询后为空；来源失败不能伪装成零条命中。部分来源不可用要保留来源状态。

`coverage` 固定包含 `requested/returned`、`totalKnown?`、`complete`、`reason`、`nextCursor?` 和每个请求主体的状态。`reason` 为 NONE/PAGE_REMAINING/ITEM_LIMIT/BYTE_LIMIT/SOURCE_PARTIAL；`complete=false` 的成功类结果为 PARTIAL，EMPTY 要求查询范围已穷尽。分页返回可有有效数据，但单页 OK 不代表整个查询完成。`modelView` 必含同一覆盖摘要，不能只把截断信息留给 UI。

批量工具不得吞掉内部成本：计数分别为模型提出的 invocation、实际 RPC/HTTP 请求、模型子调用。服务端多次请求组成的一次工具调用必须声明成本上界并逐次扣账；上界不可知的无限翻页不允许。结果数组未返回某个请求 ID 时，不能静默减少分母，也不能仅因遗漏就生成 EMPTY；只有来源明确证明该主体在约定范围内查询成功且为空，才允许 EMPTY。协议遗漏生成 FAILED，限额或未完成分页生成 DEFERRED，并保留具体原因。

首批工具只读。描述为只读不等于可信，应用显式绑定决定能力；MCP annotations 仅作参考。写工具的确认和补偿不在首版实现范围内。

## 7. 事实、制品与上下文

### 7.1 基础事实模型

```text
EntityRef: namespace + entityType + entityId
Evidence: evidenceId + subject + predicate + typedValue + unit
          + sourceRef + sourceVersion + observedAt + validAt
          + evidenceKind + dataClass + scopeRef
Artifact: artifactId + type + schemaVersion + payload + evidenceRefs
          + completeness + createdAt
```

`entityType/predicate` 的业务词汇由应用注册。框架的「主体关联」仅指 subject 是本 run 已登记的 `EntityRef`、字段值类型匹配及引用存在；是否属于候选池、证明了哪种认证或目标产品，由 SIA 的 `acceptToolResult/finalizeResult` 判断。

`Evidence.evidenceKind` 为 SOURCE_RECORD/SOURCE_EXCERPT/DERIVED；三类证据的原始来源、文档片段或推导输入必须可追溯。`dataClass` 沿用 §6.2；`scopeRef` 为服务端权限范围引用，模型不可修改。`Artifact.completeness` 为 COMPLETE/PARTIAL，表示本制品而非整个 run 的完成度。来源未知用显式 unknown 状态，不能伪造 version/validAt。

事实追加保留版本，冲突不按最后返回者覆盖。计数必须关联其查询范围或候选集合，不能拿另一轮查询的数量支持当前报告。`typedValue` 保留数字、布尔、文本和日期的类型，缺失值以显式状态表达。

业务计算得出的比较结论需携带输入证据 ID、比较范围和规则版本。框架保存其血缘；它不判断某个供应链评分规则是否合理。

### 7.2 双载荷升级

当前 SIA 的 `cloudPayload/localPayload` 转为职责清楚的两条通路：

- `modelView`：经过允许字段、长度、身份与模型数据策略检查的数据，只用于模型上下文。
- `artifacts`：经过用户可见字段校验的结构化制品，用于持久化、SSE 和报告。

原始内部结果由具体工具适配器管理。内部字段不应因为处于 `localPayload` 就自动变成用户可见制品。凭证永不属于上述任何载荷。

模型上下文从 `modelView`、允许的事实和完整成对的工具历史构造。不能直接序列化 `AgentRunSnapshot`，否则存储字段和私有制品可能泄漏到模型。

### 7.3 上下文预算

保留用户当前约束、当前候选集合摘要、必要证据句柄和成对工具消息。超限时压缩旧工具明细或分页读取事实，记录被省略的范围；禁止通过截断 JSON、删除一半工具消息或截成前几家来隐藏丢失。

首版由框架的确定性上下文投影器执行「字段裁剪 + 引用句柄 + 旧轮次明细移出上下文」，不调用模型生成摘要。应用提供字段优先级，输入/输出均按 Token 预算检查；无法容纳最小输入时返回 CONTEXT_LIMIT，而不是继续截断。未来模型摘要必须另立显式策略，并计入同一个模型调用与 Token 账本。

投影器接收不可删除的必需 JSON、具有稳定 ID/优先级的可省略整块，以及模型绑定提供的计量器。计量必须覆盖实际发送的全部消息、工具定义和输出预留；先检查最小输入，再按稳定次序尝试加入明细，保留省略引用。候选含义和块到企业的映射属于应用，不进入框架。每次发送前重新计量；后续轮次超限不抹去先前成本。无已验证 tokenizer/上界时，本机字节计量只能作为测试证据，不能作为生产 Token 档案。当前 F0 helper 仅实现这一必需/可选块机制，旧轮次工具明细的成对投影仍须验证。

框架提供引用解析和投影检查；供应商对比表与自由文本推荐校验留在 SIA。现有正则式 `ReportGrounder` 不整体迁入框架，以免将业务缺陷固化为通用能力。

## 8. 循环、预算与取消

### 8.1 单轮执行序列

本图中的策略属于应用，执行器、Schema 校验和顺序控制属于 Nebula 治理契约；Runtime 可由入选框架驱动。一个 run 的状态转换串行提交，只有一个逻辑执行所有者；不强制第三方异步实现固定在同一物理线程。下文「调度线程」均指这一串行化执行边界，所有候选必须证明相同可观测顺序。

```mermaid
sequenceDiagram
    participant R as Runtime
    participant P as TaskPolicy
    participant M as ModelGateway
    participant T as ToolExecutor
    participant S as RunStore
    participant E as EventSink
    R->>S: begin 幂等受理 / load
    loop 尚未提交终态且有执行预算
        R->>P: assess(run)
        alt CLARIFY 或 FAIL
            P-->>R: 追问或失败决定
            R->>S: commit 终态
            R->>E: 已提交终态事件
        else CONTINUE 或 FINALIZE
            R->>M: nextTurn，FINALIZE 不携带工具
            alt 返回工具调用且本阶段允许
                R->>T: 目录/权限/Schema/预算检查后执行
                T-->>R: 有序结果与实际成本
                R->>P: acceptToolResult，逐项合并
                R->>S: commit 本轮快照与制品
                R->>E: 已提交制品事件
            else 返回终稿
                R->>R: ProposalSchema 解析与结构校验
                R->>P: finalizeResult(ValidatedProposal)
                alt COMPLETE 或 PARTIAL
                    R->>S: commit 终态与报告
                    R->>E: 已提交终态事件
                else REJECTED 或结构校验失败
                    R->>S: commit 拒绝原因与本轮计数
                    Note over R,P: 有预算则回到 assess；否则确定性收尾
                end
            end
        end
    end
    Note over R,S: 预算/取消/通道失败：finishWithAvailableResult 后提交；不再调用模型
```

明确分支规则：

1. 幂等 begin 发现已有终态直接返回，不再进入图中循环；已有活跃执行由租约与版本拒绝重复驱动。
2. `assess` 在每轮和已合并工具结果后调用。每次 FINALIZE 决定只允许一次无工具终稿提议；修复通过重新 assess 发起，累计修复不超过 `maxProposalRepairs`，并受总模型/时间/Token 预算限制。模型仍返回工具调用时按 POLICY_VIOLATION 拒绝，不执行。
3. 同轮所有调用先按原始顺序占用预算，再并发执行获准项；拒绝项也返回配对 tool response。调度线程逐项执行 `acceptToolResult`，一轮合并完成后提交。
4. 结构失败不调用 `finalizeResult`，直接记录拒绝原因；语义失败由 `finalizeResult` 返回。两者共用 `maxProposalRepairs`，不能各自无限重试。
5. REJECTED 先保存原因与计数，再回到 assess；新阶段可继续取证，但不得侵占收尾/提交预留。COMPLETE/PARTIAL 提交成功即退出循环。
6. 任意提交结果不确定时只做同一提交的读回/幂等确认；暂停后续模型和工具。事件失败不重新执行业务。追问与失败决定也先通过结构和最小制品校验。

### 8.2 状态与多维预算

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> RUNNING: 幂等受理与上下文装载
    RUNNING --> RUNNING: 模型与工具、提交中间结果
    RUNNING --> CLARIFIED: 业务信息不足并提交追问
    RUNNING --> COMPLETED: 满足业务完成条件并提交
    RUNNING --> PARTIAL: 已有最小制品并提交
    RUNNING --> FAILED: 无有效交付物
    RUNNING --> CANCELLED: 用户取消
```

一次消息对应一次 run；追问回复是同 session 的新 run。`CLARIFIED` 对本 run 是终态，不是后台等待。

预算同时限制时间、Token、模型请求、工具调用、工具内部远端请求与修复次数。配置值是硬上限，不等于完成度承诺；消费方在 F0 形成实测档案，不能将以下符号当成默认无限：

```text
runDeadline = executionDeadline + finalizationReserve + commitReserve
callBudget = min(bindingBudget, executionDeadline - now)
leaseTtl > serverStreamTimeout > runBudget
modelCalls <= maxModelCalls
toolInvocations <= maxToolCalls
remoteCalls <= maxRemoteCalls
chargedTokens + reservedTokens <= maxTokens
proposalRepairs <= maxProposalRepairs
```

最终生成不再开放业务工具。无法完成完整报告时，应用用已有证据生成部分制品；不能抢占提交预留时间再发一次长模型请求。重试只允许发生在未提交该操作、无外部副作用且仍有预算时。

开始执行前保留一次终稿模型调用及对应 Token 配额；执行区间不能占用。每次发起调用必须满足 `remainingExecutionMs >= binding.minStartBudgetMs`，且其最坏输出 Token/内部调用预算已预留。优先采用模型支持的输出上限；usage 不可用时计入预留上界并标为估算，不能按零计。提供者可能额外计费的推理 Token 纳入模型能力门禁，无法限制或保守计量的通道不进入要求硬 Token 上限的档案。RAG 改写/重排等模型子调用同样扣账；额度不足时在发起前拒绝。

| 停止原因 | 处理 |
|---|---|
| QUOTA_EXHAUSTED / CIRCUIT_OPEN | 当前 run 不自动重试；已有有效制品则 PARTIAL，否则 FAILED；附应用允许的 retryAfter |
| MODEL_TIMEOUT / TRANSPORT_ERROR | 只在适配器声明可安全重试、未提交该操作且预算允许时有限重试，所有尝试计费；否则确定性收尾 |
| TOKEN_LIMIT / CALL_LIMIT / CONTEXT_LIMIT / DEADLINE | 停止取证，使用预留完成一次合法终稿或直接确定性收尾；预留不足不得再调用模型 |
| CANCELLED | 不生成新报告文字，保留已提交制品，按 CAS 提交取消 |

FAILED/PARTIAL 的 reasonCode 与 retryability 独立；可重试不等于自动重试。取消与已成功终态竞争仍以持久状态为准。

`AgentExecutionContext` 提供截止时间、取消信号、服务端身份引用、事件出口和追踪 ID；其凭证解析能力只能由适配器使用，不能序列化进请求。

所有执行线程只能返回结果，不能直接更新运行状态。超时、取消、旧版本、终态后的迟到结果均丢弃。取消与成功提交竞争时，由持久版本比较决定唯一结果；已提交成功不能再显示为取消。

取消表示停止当前执行和接收后续结果。远端 RPC/MCP 是否真正停止必须由适配器说明，客户端 timeout 不视为远端执行已终止。忽略中断的调用占用的资源由有限并发池隔离，不再无限增加线程。

## 9. 存储、事件和重放

框架定义 `AgentRunStore` 和 `AgentEventSink`，不规定数据库。示例可以显式采用内存存储，生产装配必须提供持久适配器，禁止缺依赖时自动退回内存。

用户可见制品、追问与终态先通过 store 提交，再发送事件；过程通知可以不逐条持久化，但必须明确属于运行提示。事件含 `runId/revision/sequence/type`，客户端按版本去重。

事件在 run 调度线程按顺序编号，再写入有界串行发送队列；实际网络 I/O 不阻塞调度线程。sequence 在同一 run 内严格递增，允许丢失提示事件导致跳号。已提交事件的编号与制品 revision 一并保存；重放保留原编号。拥塞可丢弃过程提示，制品/终态改由快照同步；发送失败记录投递状态，不撤销业务提交、不重跑工具。发送线程不能更新业务状态。

`commit` 响应超时不意味着提交失败。调用方按相同 run 和版本读取状态，或幂等重试同一提交；不能重新跑模型来「补交」同一结果。持久化故障时不宣告成功。

保证范围是「同一消息幂等受理、同一提交至多一个终态、已提交结果可以读取」。不承诺网络和进程故障下模型与远端工具调用恰好执行一次。首版不自动重放不确定的远端调用；中断 run 保留最后提交制品，并由应用显示部分完成或失败。

若入选驱动含检查点，它只保存内部执行状态，不能成为报告成功状态的第二权威源。F0 验证其与 `AgentRunStore` 的关联、版本和清理责任；首版禁用未经批准的自动续跑与外部调用重放。检查点已完成但业务提交不确定时，只读回同一业务提交，不再发起模型或工具。未来启用长任务恢复、审批后继续或跨进程续跑需另行评审，不能因库已支持就默认开启。

过期收尾由应用扫描触发，框架提供拟新增 `AgentRunRecovery.markExpired(runId, expectedRevision, context)` 语义：重读持久状态，确认 lease 和 runDeadline 均过期，再以 CAS 调用不访问模型的收尾策略。查找过期 run、扫描频率和分布式锁由应用负责；一次读取也可触发相同检查。策略版本无法加载时保持已有制品只读，记为 FAILED/POLICY_VERSION_UNAVAILABLE，不用新策略重新解释旧结果。记录 expired_unfinalized 数量和最老滞留时长。

活动运行截止与恢复准入是两项不同约束：达到 runDeadline 后不得开始新调用或接收迟到结果；恢复器仍须等待租约也过期，避免与原所有者的提交确认竞争。扫描候选和提交前重检都使用 AND，续租不能延长 runDeadline；只过期一项不得恢复收尾。此处明确既有 §8.3/本节语义，不将首版改为租约接管或自动续跑。

F0 恢复实施细节（2026-09-06）：恢复器只持有受信存储与原版本确定性策略，不接收模型/工具端口。存储读取恢复视图时携带数据库观察时间、原版本组合、输入摘要、原始状态与已提交制品；视图不是完整公共运行快照。定时与读取触发调用同一个入口，状态/版本重检后仍由同一提交事务作最终 AND/CAS 检查。版本不可加载或制品未通过原版本校验时只记明确失败，原状态和制品不覆盖、不升级可信度；确认丢失仅读回本次终态、原因、原载荷与事件位置。

事件编号采用 revision 区间：`sequence = revision * 2^20 + offset`，持久事件 offset 为 0，提示为 1 至 `2^20-1`；初始 revision 为 0，不发布其持久事件。恢复终态进入下一 revision 区间，始终大于中断前可能已发送但未保存的提示。超出区间拒绝继续发提示，不能绕回；revision/sequence 受 JavaScript 安全整数范围约束。此实现利用本节已允许的跳号，不保存每条提示，也不承诺重放提示历史。

### 9.1 版本与复用

制品、任务、工具目录和投影策略各自版本化。新程序只读取已声明支持的 Schema，旧版本通过显式、纯数据迁移器读取；未知版本返回 UNSUPPORTED_ARTIFACT_VERSION，不尝试猜测字段。迁移前的原始制品保留且不能升级证据等级。任务版本变化不影响旧结果展示，但旧 run 的确定性重放必须有对应策略/目录与录制输入。

读取兼容不等于继续允许旧客户端提交成果。应用必须明确旧写协议的退役与排空策略，不能按客户端省略运行标识绕过 `AgentRunStore` 的身份、校验和提交边界；应用回退也不能自动恢复已退役的写权限。部署暂停新请求和历史报告只读属于应用及发布配置，不下沉为供应链专属框架状态或新旧驱动开关。SIA 已于 2026-09-06 获准排空旧任务、关闭浏览器正文回写、新报告由服务端保存，具体顺序和回退受限行为由其业务设计 §9.4/10.1 规定，尚未实施或验收。

追问建立新 run 和新目录快照，不跨 run 复用调用去重缓存。应用可授权导入前一 run 已提交且仍有效的事实，保留原 evidenceId、来源、版本和 observedAt，并记录 importedFromRunId；授权、条件或来源版本不符时重新查询。目录版本不同不自动禁止展示旧证据，但禁止直接把旧工具响应当作新绑定的校验结果。

## 10. RAG 接入与必要增量

业务工具调用 `RagPipeline`，再将返回的引用映射为 `Evidence`。框架不把 `RagAnswer.answer` 自动升级为可引用事实。

现有 `RetrievalResult.source` 表示 vector/keyword/graph 等检索方式，不能代替业务数据来源。文档 URI、原始文档 ID、分块 ID、内容版本、更新时间、主体标识和数据范围须由索引/业务元数据提供；缺失时标记未知，不能伪造时间或来源。

为可靠接入 Agent，本次设计包含三项与现有 RAG 兼容的增量，实施前完成详细签名测试：

| 增量 | 现状限制 | 建议契约 |
|---|---|---|
| 调用级执行上下文 | `query` 没有总截止时间，`HybridRetrievalEngine` 使用 common pool 和独立超时 | 新增 `RagExecutionContext` 与重载入口；默认管线向改写、检索、重排、生成传递剩余预算，使用受管理的有界执行资源 |
| 检索执行状态 | 单路异常被转为空表，调用方难分辨无结果和来源失败 | 新增结构化 retrieval trace，包含来源/变体的状态、实际返回数、耗时、错误分类；旧 list 接口作为兼容投影 |
| 受支持的数据范围 | 各 Retriever 的 filter 语义不一致，默认 SearchServiceRetriever 只支持三个键 | Retriever 声明支持的约束键；HybridRetrievalEngine 分发前校验，拒绝项记 SCOPE_REJECTED，禁止进入异步执行或 fallback |

`SearchServiceRetriever.applyFilter` 抛出的不支持键异常，当前被 `retrieveAsync.exceptionally` 转为空表。这证明拒绝状态丢失，不证明该检索器已经越权查询；SIA 关键词检索忽略 filter 是另一条需要单独修复的路径。

新受控入口按以下顺序处理范围：解析服务端 requiredScope → 对全部候选 Retriever 做能力预检 → 仅向合格集合分发查询变体 → 记录每路 trace → 合并。fallback 只能从该合格集合选择，保持原必需约束；集合为空时返回 SCOPE_REJECTED，不执行查询、改写或生成。检索器仍保留防御性校验，异常分类不能再丢失。

能力预检至少包含约束键、操作符和值类型，不只比较键集合。现 `SpringAIVectorStoreService` 将 List/Boolean/Number/null 全部字符串化为 EQ，不代表支持 IN、布尔/数值等值或 IS NULL；不允许用这种转换满足更强的必需约束。`DefaultRagPipeline` 当前先改写后检索，新受控重载必须先得到不可变的合格来源集合，再允许改写/变体与后续分发，避免范围被拒绝前已有模型调用。

实际 SIA 上下文还验证了同类型 Bean 的退让风险：仅新增具名 `RagPipeline` 会替换普通门面的默认候选。应用可用独立类型的具名绑定持有私有管线及协作者，保留普通自动配置；不得向容器泄漏私有 Retriever/Reranker/Transformer/属性而改变普通 RAG。框架不引入应用业务名或第二套检索算法。上述为已批准隔离约束的接线细节；本地正反例见 [SIA 接入核对](../../../../vocoor-projects/source-insight-ai/docs/verification/agent-framework-foundation/2026-09-06-rag-admission.md)，不表示受控 RAG 或生产范围门禁已完成。

`RetrievalTrace.status` 固定为 OK/EMPTY/SCOPE_REJECTED/TIMED_OUT/FAILED/CANCELLED；含 retrieverId、variantId、scopeCheck、returnedCount、elapsedMs、errorCode。异常处理解包原因并保存 trace，不能统一转为「0 条」成功；SCOPE_REJECTED 的 `dispatched=false` 必须可断言。查询是否达到业务完整性由应用声明的必需来源/证据决定，可选来源失败不自动否定已有充分证据。

G-RAG-SCOPE 通过前，本次 Agent 绑定及其可访问索引仅允许经确认的公开资料；不得向这些索引加入非公开资料，也不得启用既有私有索引绑定。本约束不授权清理其他应用的索引。全部路由、查询变体、重试和 fallback 均需测试，不能只验证正常向量查询。

旧 `RagPipeline.query(RagQuery)`、`Retriever.retrieve(...)`、已有构造函数和返回字段保留。新方法不能用简单 default 委托后声称已支持截止时间或隔离：旧实现进入新受控入口前须被标为能力不足，由显式适配器提供约束，或拒绝执行。

RAG 不依赖 Agent 包；`RagExecutionContext` 由 Agent 适配器转换，通用取消原语确有两个消费者时才放入 `nebula-ai-core`。不能为省一个小值类型引入反向依赖。

2026-09-06 F0 受控取证签名增量已在[独立探针 §2.12](../verification/agent-runtime/2026-09-05-f0-runtime-probe.md#212-受控-rag-取证契约)执行：首版仅确定性 Trim、单变体、既有 RRF，无聊天改写、重排、生成或自动重试。来源按固定顺序经有界 worker 执行；顺序调度是本次签名探针的选择，不是来源并发能力或性能已完成的结论。上下文传入同一单调时钟、绝对截止、取消和实际尝试计量回调，不建立第二份预算。每次嵌入或查询都消耗已预留的工具许可；局部截止只收窄总截止。

能力声明和必需条件以不可变的键/操作符/类型组合预检；目前可执行子集为 STRING/BOOLEAN/NUMBER 的 EQ/IN，数值使用精确 BigDecimal，不支持 null 或隐式字符串化。旧 Retriever 不自动适配。范围拒绝没有来源任务或远端尝试；资源拒绝、成本不足和源返回协议错误保留 FAILED 及独立错误码，不扩展或混用既定六种 trace 状态。融合排名与各路原记录同时返回，以便应用识别同一 ID 的版本/内容冲突；不让 RRF 保留首份 metadata 的行为代替证据裁定。原 RetrievalResult 仍为可变 DTO，此 F0 签名不承诺深不可变证据快照，正式映射须经既有 Evidence/Artifact 冻结与校验边界。

该增量不修改现有 RAG 生产接口或普通问答行为，也未接真实后端过滤、网络有界读取、权限/语料目录、业务必需来源判定或生产配置。禁止将探针中的显式能力声明视为源端真实实现证明；仍需按完整 G-RAG-SCOPE 验收。

权限规则和源元数据映射留在应用。框架的正则清洗不能证明没有提示注入，必须结合最小工具权限、数据/指令分离与输出结构校验。

## 11. 模型适配与 Spring AI

公共消息复用 `ChatRequest/ChatResponse/ChatMessage/ToolDefinition/ToolCall`。`AgentModelGateway` 增加调用级截止、取消、模型能力与使用量解释，不再定义一组与现有 Chat 模型同义的消息对象。

SIA 首次迁移使用自身 `Hy3AgentModelGateway` 包装 `Hy3Client`，保留 `AGENT_SESSION` 场景路由、配额、失败语义和完整分片聚合。此处留在应用，是因为现有客户端含 SIA 场景策略，不宜直接搬进框架。

Nebula 可提供基于 `ChatService` 的同步参考适配器。正式替换 SIA 传输前，必须验证多轮消息、并行 tool calls、usage、结束原因、错误、超时与取消。当前 `ChatStreamChunk` 不足以承诺这些能力；8 月的探针结果保留为历史证据，不能直接宣称今天的候选版本已经通过或仍然失败。

G-MODEL 分两份证据：框架 ChatService 参考适配器的契约测试，以及 SIA 实际 Hy3 适配器的契约和业务验收。前者不作为后者的生产证明。完整多工具响应可在适配器内部聚合，接口返回一个完整轮次；不要求通用 Runtime 自行拼装供应商分片。

Spring AI 可以承担模型/MCP 适配，也可以在 A 入选时驱动循环。生产只装配一个实际驱动组件，禁止把「唯一治理入口」误解为必须禁用一切框架循环：

| 入选路径 | 循环与工具执行权 |
|---|---|
| A / B | 由入选框架驱动；注册的可执行工具仅为委托 Nebula 唯一 ToolExecutor 的受控适配。框架的直接工具、自动发现、独立重试和隐藏模型调用不得形成旁路；无法通过扩展实现这些约束时记录为候选缺口 |
| C | 由最小自研驱动；模型入口只声明工具并返回完整轮次，关闭 SDK 的另一套工具循环；现有 DeclaredToolCallback 只声明模式可用于此路径 |

A/B 需要的 `ChatModel` 等 SDK 模型接口由适配器桥接现有 `AgentModelGateway`/Hy3，不以替换生产模型传输作为选型前提。当前 `SpringAIChatService` 的声明型回调不能直接当成 A/B 的可执行桥接；F0 必须证明请求/工具响应转换、usage、错误和截止语义。若需复制 Hy3 场景逻辑或绕开它的配额，则不算低成本复用。具体 API 以 2.0.0 实际源码与契约测试为准，不照搬 1.x 或 2.0.1 选项。

官方依据：[Tool Calling](https://docs.spring.io/spring-ai/reference/api/tools.html)、[MCP Client](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-client-boot-starter-docs.html)。2026-09-05 复核的默认参考页显示 2.0.1；本仓依赖仍为 2.0.0，具体 API 不能无验证套用。

## 12. MCP 基础能力

MCP 适配位于 `nebula-ai-spring`，使用真实 Spring AI MCP Client 完成发现、调用、连接和关闭。新 Agent 使用 `AgentToolSource`；旧 `McpClientService` 保留兼容入口并适配到真实客户端，不继续维护一条返回空结果的成功路径。

`McpToolBinding` 明确远端服务、工具名、版本、Schema、允许数据与结果映射器。发现但未绑定的工具不可调用。结构化结果按 output schema 校验；纯文本结果只能由已注册映射器解释，不能把任意文本直接纳入事实。

原始 MCP ToolCallback 的自动暴露关闭，由执行器显式调用。A/B 可注册委托执行器的受控 ToolCallback，不直接注册远端自动发现结果；不得为兼容某个驱动绕过目录冻结、权限或字段投影。远程部署优先 Streamable HTTP；本地契约测试可用 STDIO。客户端生命周期由容器管理。

首版不声明 sampling、elicitation、roots 能力，也不安装自动响应回调；远端发起不支持的反向请求应明确拒绝，不能触发模型调用、用户弹窗或本地文件访问。实际 SDK 的关闭/拒绝方式在接入契约测试中验证，未通过不得启用该 MCP 绑定。这是启用门禁，不是可省略的增强项。

服务身份、用户委托身份和数据 scope 由应用的凭证/授权提供者实现。Token 不出现在模型参数、事实、事件和普通日志中；MCP 连接不继承浏览器登录就自动获得权限。[MCP 授权规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization)

Vocoor Gateway 位于 Vocoor 业务边界，复用主站领域服务。是否建设及首批工具由 SIA 整体设计定义；Nebula 不实现公司、认证或产品接口。

## 13. 自动配置与公共 API

1. 新模块在根 POM 和框架依赖管理中登记，应用显式引入。
2. `AgentAutoConfiguration` 集中注册；`nebula.ai.agent.enabled` 默认 false。
3. 明确启用却缺少任务策略、模型入口、Schema 校验器、持久 store 等必需依赖时启动失败；不给假成功的默认实现。
4. MCP 可选依赖在嵌套配置类隔离，缺 SDK 时不得因方法签名内省失败。
5. 资源复用应用线程池/客户端，框架创建的资源有关闭钩子。
6. 同类型多个实例通过明确限定名装配，不能靠 Bean 顺序决定模型、RAG 或工具来源。
7. 配置摘要显示入选驱动及精确制品版本、策略版本、绑定来源、能力和预算，不显示凭证；发现多个驱动或无入选驱动时启动失败。
8. 新公共 API 首版标注实验性；发布使用可追踪且不可变的版本或构建坐标。仅记录 `2.1.1-SNAPSHOT` 不足以定位实际制品。

「实验性」只表示尚不承诺跨版本源兼容，不降低生产验收要求。SIA 固定精确制品并持有匹配的协议/Schema 兼容测试；升级必须重新通过这些测试，禁止自动追随浮动 SNAPSHOT。推广为稳定 API 前记录破坏性变更与迁移方案。

`nebula.ai.agent.enabled` 是框架的装配条件，不用于 SIA 线上新旧逻辑分流。SIA 上线保持单一生产运行时。

## 14. 指标与验收

框架负责 run/model/tool 的时延、失败、超时、取消、提交失败和 Token 使用量；应用负责任务完成率、候选覆盖、证据不足及推荐正确性。runId、企业 ID 不作为指标标签，避免高基数；可放在受控追踪记录中。

复用现有 Micrometer/追踪设施及入选驱动的观测扩展，不因选型新增必须依赖的 SaaS 或自研 Studio。F0 记录每项观测来自驱动还是 Nebula 补充，要求模型子调用、预算拒绝、工具投影、业务提交均可关联同一 run；工具原文与凭证不得自动进入外部追踪。质量评估由 SIA 的全部规则/历史回放和真实模型验收负责，不能由框架运行成功率代替。

| 验收面 | 必须覆盖 |
|---|---|
| 循环 | 多轮、多工具、无工具终稿、追问、拒绝终稿后继续、工具失败、预算收尾 |
| 目录 | 重名、未知工具、目录更新、旧快照、输入与输出 Schema、不支持的 Schema |
| 并发 | 调用上限、排队计时、去重、无依赖并发、超时迟到、忽略中断资源占用 |
| 数据 | 双载荷不串用、引用不存在、跨实体引用、冲突事实、无效计数范围、上下文超限 |
| 提交 | 幂等输入冲突、重复消息、提交响应丢失、重连、取消竞争、进程中断 |
| 装配 | 默认关闭、显式启用、显式关闭、缺类、自定义覆盖、多个 Bean、关闭资源 |
| RAG | 新旧 API/构造器兼容、范围拒绝、来源失败与空结果、截止传播、旧适配器能力不足 |
| MCP | 真实测试 Server 的发现、手动调用、错误、Schema、目录变更、身份隔离、超时 |
| 消费者 | SIA 六张卡的全部迁移分支和全部可用回放；示例只证明通用接入，不代替 SIA 验收 |

本次文档设计未执行这些测试。后续实现应先验证最小相关单元，再运行受影响模块全部测试与集成检查；所有必需验收完成后统一交付，不能以单卡或部分案例通过宣布完成。

框架循环、状态、提交、事件和预算使用脚本化 `AgentModelGateway` 与工具夹具做确定性测试，不依赖真实模型碰巧返回某个分支；真实模型另做 G-MODEL 契约及 SIA 的业务效果验收。服务端接口和浏览器验收不能由模型契约通过替代。

第二类消费者文字走查：只读运维诊断任务输入服务名称，缺名称返回 CLARIFIED，工具查询状态和指标，结果为诊断制品而不是供应商报告。`gaps` 表示缺少诊断要求，`ProposalSchema` 定义诊断结果，事实账本可以为空；权限、预算、失败、提交沿用本模块。首版不实现第二套业务应用，此走查仅检验公开接口没有强制供应商/报告语义。

## 15. 实施顺序、假设与红队

下列是一个整体变更内的依赖顺序，不是逐批交付范围，也不意味着已授权实施。

| 顺序 | 内容 | 可独立验证的结果 |
|---|---|---|
| F0 | 冻结跨仓契约并完成 A/B 与条件候选 C 的选型验证、Schema 和版本基线 | G-RUNTIME 决策记录、G-SCHEMA、消息序列化、源数据映射与存储提交契约可执行 |
| F1 | Nebula 公共契约与治理、仅入选驱动的适配、工具/状态端口、自动配置 | 无 SIA 依赖；完整执行与装配矩阵通过；无未入选生产实现 |
| F2 | SIA 六卡接入框架，移除生产旧循环；补 RAG 受控接口 | 六卡迁移、来源状态与截止语义通过 |
| F3 | Vocoor/SIA 业务工具、候选上下文、证据与报告 | SIA 业务设计定义的全部验收通过 |
| F4 | 全量回放、浏览器、发布/回退验证与不可变制品 | 框架和业务分别有完成证据；整体发布获准后执行 |

待验证项不能当成当前能力：

- G-RUNTIME：按 §15.1 完成同口径验收证据，固定唯一驱动、精确版本、扩展点和维护范围；剩余验证进入 A 的正式模块，未通过不得最终启用或发布，不自动退回自研。
- G-SCHEMA：优先探针 networknt `3.0.6`，验证草案、Boot 4/Jackson 3、复杂度与恶意 Schema 限制；不因 governance 已使用就跳过新协议矩阵。
- G-MODEL：真实模型通道的完整工具/usage/取消矩阵；不阻断沿用 SIA Hy3 适配器的设计。
- G-MCP-AUTH：生产服务身份、委托身份、资源受众、过期和越权验证，加上反向能力拒绝测试；不通过则不可发布对应生产工具。
- G-RAG-SCOPE：业务所有检索器执行必需范围条件，并保留文档来源/版本；不能只测向量一路。
- G-ARTIFACT：实际制品体积和存储提交耗时；预算依据实测结果设置，不将虚构的 p95 写入配置。

| 反例 | 设计响应 |
|---|---|
| 框架只搬了 DTO，业务仍维护旧循环 | F2 验收要求 SIA 生产只调用 Nebula Runtime |
| 为了证明自研必要而禁止第三方接管循环 | A/B 允许驱动循环，唯一工具治理与业务完成规则仍须可执行验证 |
| 第三方内部重试、检查点与外围循环各执行一次 | 唯一执行所有者；全部尝试入同一预算，检查点不代表业务提交成功 |
| 只验证工具 Demo 就认定框架已选定 | G-RUNTIME 覆盖完整契约和六卡协议夹具；F0 不代替真实业务验收 |
| Runtime 内出现 supplier、Vocoor、scene 1 等判断 | 依赖与源码架构检查拒绝，迁回业务策略 |
| 新框架原封不动带入有问题的 ReportGrounder | 仅迁通用事实结构；推荐与语义校验单独重设计 |
| RAG `generateAnswer=false` 却仍有云端调用 | 改写/重排各自声明数据流和模型路由，计入预算 |
| 原始 MCP 输出或网页指令混进系统提示词 | 来源绑定、字段投影和权限校验；工具结果仅作为数据 |
| 进程重启后重新执行同一工具并称恰好一次 | 首版不自动续跑不确定调用；已提交结果可读，中断明确可见 |
| Snapshot 漂移导致无法复现 | 记录依赖制品、策略/工具目录/输入/证据版本与时间 |

### 15.1 G-RUNTIME：执行内核选型门禁

2026-09-06 实施时点修订：用户已要求基于两份实现文档完整实现。A 为唯一实现方向，不再扩建 B/C 对照系统；保留既有失败及未执行项，R01–R09 在正式模块完成。下文「齐全后进入 F1」保留为原流程记录，不再阻塞已明确契约的编码；检查范围和发布条件没有减少，新增重大设计分支仍须单独评审。

F0 先固定共同契约和夹具，再评估 A/B；不是先实施两套业务系统。若某候选在依赖或执行权硬门禁失败，记录可复现失败及其余项「因前置失败未执行」，不能记为通过。C 只有在 A/B 的实际缺口或有证据的维护代价被记录后进入同一验证；全部候选不满足硬约束时暂停 F1，提出具体设计调整，不默认自研可解决。

| ID | 必须取得的证据 | 不通过情形 |
|---|---|---|
| R01 依赖与版本 | Java 21、Boot 4.1.0、Jackson 3、Spring AI 2.0.0 的依赖树、编译/装配、许可证与升级影响；候选精确坐标和源码 revision | 仅依据官网默认页；靠未获准升级全栈或私有 fork 才能接入 |
| R02 执行权 | 唯一驱动、唯一受控工具入口；未知/越权工具、自动发现、同名、多工具、并发、重试的完整夹具 | 直接调用原始绑定、外围与 SDK 双循环、隐藏重试不计费 |
| R03 策略与结果 | §8.1 全部分支、Schema→语义判定、有限修复、无工具终稿、无模型收尾；记录每个扩展点的调用时机 | 模型停止即报告成功；拒绝终稿后无法继续；为迁就框架降低最小成果 |
| R04 数据与权限 | 目录深快照、服务端身份、modelView/artifacts 分离、投影和跨 run 隔离；授权拒绝时远端调用数为 0 | 原始工具结果/检查点/日志绕开投影进入模型或外部追踪 |
| R05 模型与预算 | Hy3 场景、完整工具轮次、usage/估算、结束/错误、时间和取消；所有模型、工具内部尝试与预留对账 | 靠更换生产模型规避兼容性；独立配额使子调用绕过总额 |
| R06 持久与事件 | 幂等、提交响应丢失、CAS/取消竞争、进程中断、重连、迟到结果；检查点到业务状态的映射 | 第二权威终态、报告未提交即成功、未批准的自动续跑/远端重放 |
| R07 六卡与可迁移性 | 相同六卡输入/提议/工具协议夹具、全部阶段及异常；SIA 规则和 payload 不引用驱动类型 | 单卡或样例通过即接受；把企业、认证、模板塞入框架 |
| R08 可观测与运行成本 | 同规模录制输入/并发/预算下的调用与 Token 账本、调度/提交耗时及资源占用；获授权真实通道的使用量与耗时另列 | 把录制回放当真实账单；用模型偶然响应差异推断框架性能；无同口径测量却宣称更快 |
| R09 维护与结论 | 实际扩展点、需自维护的代码/适配清单、测试与升级责任、依赖/运维增量及带依据的工作量估计 | 只比较首轮代码量，忽略 SDK 升级、故障测试或自研长期维护 |

R01–R07 为不可降级的硬约束。R08/R09 用于在硬约束通过者之间决策；若证据相当，优先复用现有 Spring AI，减少额外依赖。B 或 C 入选须说明 A 的具体缺口或成本差异，禁止按框架知名度、功能数量或主观星级打分。某项实际运行数据不可取得时写明缺口，不能将该项优势作为选择依据。

录制回放用于比较调度开销和验证计量一致性，不证明真实模型耗时、费用或业务质量。真实请求按相同模型、任务范围、工具/来源版本与预算另行记录，保留模型非确定性与数据缺失说明；不自动复制生产私有请求。维护工作量的估计也须注明假设，不能当成已发生工时。

选型记录与 C01–C18 一同提交 F0 契约评审，至少包含 `candidate/version/status`、逐项证据与未执行原因、唯一循环/工具执行权图、持久状态映射、复用/自建清单、预算基线、维护责任、最终选择与未选理由。SIA 以 C19 引用此记录，不复制另一套选型规则。评审确认后同步冻结本节、§3 和 §11 的入选实现细节，才可进入 F1；本次文档修订不产生入选结论。

2026-09-05 F0 增量：A 的 8 项真实 SDK 扩展点、networknt 的 9 项兼容/限制及模型端口桥接的 6 项探针通过，共 23 项；B `2.0.0-M1.1` 在锁定 Spring AI `2.0.0` 下出现 `NoSuchMethodError`，R01 不通过。SIA 另有独立 MySQL 8.0.43 事务探针 14 项通过，不等于正式存储集成通过。详见上方记录。A 尚未完成 R01–R09，C 尚未启用；这些结果不能替代完整契约和生产验证。尤其要显式实现 `ChatModel.getOptions()` 的工具选项类型，否则 Advisor 可跳过工具治理钩子；不能沿用已弃用的 `getDefaultOptions()` 假设。

## 附录 A. 当前源码证据

以下链接位于 Nebula 仓库，原核查基线 `b81ec4d1`、本轮源码基线 `58ebd3f0`；方法名用于后续行号变化时定位。SIA 的 networknt 依据为 `source-insight-governance/source-insight-governance-service/pom.xml` 和 `discovery/schema/DiscoverySchemaValidator.java`。

- [ChatRequest](../../infrastructure/ai/nebula-ai-core/src/main/java/io/nebula/ai/core/model/ChatRequest.java)：工具声明与兼容构造器。
- [ChatResponse](../../infrastructure/ai/nebula-ai-core/src/main/java/io/nebula/ai/core/model/ChatResponse.java)：工具调用、usage、finishReason。
- [ChatStreamChunk](../../infrastructure/ai/nebula-ai-core/src/main/java/io/nebula/ai/core/model/ChatStreamChunk.java)：流式并行工具能力边界。
- [SpringAIChatService](../../infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/chat/SpringAIChatService.java)：同步工具映射、`toChunks`、回调流式适配。
- [DefaultRagPipeline](../../infrastructure/ai/nebula-ai-rag/src/main/java/io/nebula/ai/rag/pipeline/DefaultRagPipeline.java)：`query`、`retrieveAndSanitize`、`queryStream`。
- [HybridRetrievalEngine](../../infrastructure/ai/nebula-ai-rag/src/main/java/io/nebula/ai/rag/pipeline/HybridRetrievalEngine.java)：各路执行状态、超时和 fallback。
- [SearchServiceRetriever](../../infrastructure/ai/nebula-ai-rag/src/main/java/io/nebula/ai/rag/retriever/SearchServiceRetriever.java)：`applyFilter` 允许键。
- [RagAutoConfiguration](../../autoconfigure/nebula-autoconfigure/src/main/java/io/nebula/autoconfigure/ai/RagAutoConfiguration.java)：默认 Noop、索引状态、HTTP 重排与指标条件。
- [SpringAIMcpClientService](../../infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/mcp/SpringAIMcpClientService.java)：占位连接和调用。
- [自动配置指南](../framework/AUTO_CONFIGURATION_GUIDE.md)：集中装配、可选依赖和四类条件测试。
