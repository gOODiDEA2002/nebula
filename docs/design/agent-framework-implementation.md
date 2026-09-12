# Nebula Agent 模块详细实现文档

> 2026-09-12 H1 历史折叠及兼容性增量见[本地验收](../verification/agent-runtime/2026-09-12-local-implementation.md)；本页保留原设计基线。

> 版本：0.23，2026-09-07；Nebula 框架实现分册。定义模块边界、公共接口、执行机制、RAG/MCP 适配、NB-01–09 工作包及框架验收；SIA 业务规则和接入实现由配套分册维护。
> 本文件定义完整实现目标；既有开发进度与验证记录单独维护，不能以文档完成推定实现完成。剩余验证进入对应正式模块，不再扩建独立探针。
> 核对基线：Nebula `58ebd3f0`，Java 21、Boot 4.1.0、Spring AI 2.0.0、框架 `2.1.1-SNAPSHOT`。
> 上位规范：[Agent 总体设计 v1.2](agent-framework-design.md)。证据：[F0 执行记录](../verification/agent-runtime/2026-09-05-f0-runtime-probe.md)。
> 配套业务文档：[SIA 接入实现](../../../../vocoor-projects/source-insight-ai/docs/design/33-sia-agent-integration-implementation.md)。跨仓链接按当前工作区布局解析，仓库移动时按文件名定位。

实现导航：

| 实现内容 | 详细章节 | 对应工作包 |
|---|---|---|
| 模块、公共 API 与跨仓契约 | [目录与依赖](#2-目录与依赖)、[源码接口索引](#21-正式源码接口索引)、[公共契约](#3-公共契约与双方责任)、[契约归属](#32-跨仓契约的唯一归属) | NB-01 |
| 单一驱动、工具治理与调用预算 | [执行驱动](#4-唯一执行驱动)、[工具边界](#5-工具治理与数据边界)、[预算与取消](#6-预算上下文与取消) | NB-02–04 |
| 初始化、制品交接、提交和恢复 | [初始化](#34-每次运行的装配与初始化)、[多制品交接](#36-多个业务制品的原子交接)、[受理读取](#37-受理读取与-agent-取证的边界)、[持久机制](#7-状态持久提交与恢复) | NB-01/04/05 |
| 受控检索、可选远端协议与应用装配 | [RAG / MCP](#8-rag-与-mcp-独立适配)、[自动配置](#9-自动配置与可观测性) | NB-06–08 |
| 迁移、逐项验收与制品交付 | [迁移安排](#10-既有成果的迁移去向)、[工作包](#11-工作包与结束标准)、[待决项](#12-待决项与交接清单) | NB-09；汇总 NB-01–08 |

本册中的「实现要求」定义目标；「已有实现」须附源码或对应版本的验证记录；「待决项」只阻塞表中明确依赖它的工作。阅读已有测试记录时，不将当时通过的局部能力推定为整个工作包已经完成。

## 1. 交付范围与实施状态

交付一个可嵌入业务服务的 Agent 库：业务实现任务策略、模型和存储端口，框架负责唯一执行入口、工具治理、预算、上下文、运行状态和事件。框架不认识企业、物资编码、认证、六张角色卡或供应商报告。

本文按 A（Spring AI 扩展）作为唯一正式实现方向，不新增自研循环或第二个生产驱动。A 的扩展点已有本地证据；B 的已记录版本兼容失败保留为未选依据，不能据此把 A 的未验项目标为通过。

本文只定义框架实现，业务实现单独在 SIA 分册维护。现有工作区中的实现和测试记录保留，不因本次文档整理重判为完成。原 C01–C19/R01–R09 和发布条件不减少。两仓旧文档的 F2/F3 名称不同，实施以 NB/SIA 工作包的显式依赖协调，不按阶段名称猜测职责。

阅读顺序：§2–3 确定模块与交接契约，§4–9 按执行顺序实现，§10 迁移已有成果，§11–12 核对工作包与未决项。SIA 的企业、认证、六卡和报告规则仅在配套文档维护，不进入本模块。

### 分册职责与实施入口

本分册回答「业务应用如何获得可复用、受约束的 Agent 执行能力」。实现人员可以按下表定位正式产出，不必重新阅读框架比较或重建验证工程。

| 交付单元 | 本仓必须实现 | 详细契约与工作包 | 与业务的交接边界 |
|---|---|---|---|
| 公共接口与版本 | 请求、快照、工具结果、事件、Schema 及扩展端口 | §2–3；NB-01 | SIA 引用公共定义，只定义自己的业务 payload |
| 唯一运行路径 | SDK 扩展、工具许可、统一预算、上下文与取消 | §4–6；NB-02–04 | SIA 提供模型传输和确定性任务策略，不再实现循环 |
| 可靠保存与收尾机制 | 提交确认、版本冲突、事件发布、无模型恢复 | §7；NB-05 | 框架定义协议；数据库、事务、访问校验由 SIA 实现 |
| 可选取证适配 | 受控 RAG 与真实 MCP Client | §8；NB-06/07 | 框架约束查询和传输；真实来源、权限及事实含义由 SIA 定义 |
| 应用装配与交付 | 默认关闭、资源生命周期、指标、中性示例和正式制品 | §9–11；NB-08/09 | 框架验收与 SIA 接入验收分别记录 |

实施起点是 NB-01 的公共契约及现有正式模块，不是新建 Agent 服务。NB-06 可按独立契约推进；MCP 生产授权未完成不阻塞已获准的 RPC/REST 接入。涉及 NB-D02/03 的未冻结字段只阻塞其依赖项，不通过 SIA 私有兼容层提前定案。

本分册的完成标准是 §11 的正式框架产出及对应验收全部满足，不包含企业推荐效果、SIA 数据库迁移或上线操作。框架通过不代表业务通过；业务可运行也不能反向证明未验的框架机制正确。

本次分册整理仅更新文档。已有未提交实现和历史证据保留；后续改动公共语义时先更新本册契约及双方消费测试，不能在两仓各写一份同名接口。业务语义变化仅更新 SIA 分册，除非确实需要新增通用能力。

### 1.1 必须交付

- `nebula-ai-agent`：公共协议、受控工具执行、预算、投影、恢复与事件机制。
- `nebula-ai-spring`：唯一 A 驱动、公共模型端口桥接、真实且可选的 MCP Client 适配。
- `nebula-ai-rag`：兼容的受控取证入口、来源状态、范围预检及截止传播。
- 集中自动配置、默认关闭、资源关闭、架构约束与契约测试。
- 中性示例、使用说明及可追溯制品；SIA 接入不复制通用实现。

不交付 Agent 微服务、图编排产品、多 Agent 调度、长期记忆、写工具、自动采购、任意步骤续跑。生产 MCP 授权不属于「引入客户端」自然获得的能力。

### 1.2 当前事实与可复用基础

| 当前事实 | 实现处理 |
|---|---|
| 已提交基线尚无 Agent 模块；当前工作区的 [根 POM](../../pom.xml) 已登记未提交的 [正式模块](../../infrastructure/ai/nebula-ai-agent/pom.xml)，含公共协议、预算/上下文、目录、工具执行器与事件通道 | 保留既有改动，按本文逐项补齐和验收；模块存在不等于完整 Runtime 可用；[独立工程](../../tools/agent-runtime-probe/pom.xml) 不作为应用依赖 |
| [Chat 模型](../../infrastructure/ai/nebula-ai-core/src/main/java/io/nebula/ai/core/model/ChatRequest.java) 已有 tools、toolChoice 与成对消息 | 复用，不另造同义消息协议 |
| [Spring 适配模块](../../infrastructure/ai/nebula-ai-spring/pom.xml) 已可选依赖 RAG | Agent 采用同样的可选依赖隔离，不制造环依赖 |
| 流式 Chunk 不足以承载已要求的完整工具轮次和 usage | 公共模型端口返回完整轮次；SIA 继续使用自己的 Hy3 传输 |
| MCP Client 已是基于 MCP Java SDK 的真实实现（NB-07），默认关闭 | 发现、调用、拒绝与关闭按 §8.2 落地；失败不得返回空成功；本地真实 Server 契约测试见 [N5 验收](../verification/agent-runtime/2026-09-08-n5-mcp-client.md) |
| 独立工程中多数通用实现位于 `src/test/java/io/nebula/verification` | 逐类迁移并去掉测试依赖，不能只改包名就宣称生产可用 |

### 1.3 Agent 自主决策的边界

自主性体现在「根据当前证据缺口，选择下一次获准查询及参数」，不是自行定义权限、事实或完成标准。阶段约束不等于固定工具流水线；同一任务可以因已有证据不同而跳过查询、选择不同批次，或提前提出终稿。

| 决定 | 决定者 | 框架执行要求 |
|---|---|---|
| 当前缺什么、哪些结果足以完成任务 | 业务 TaskPolicy | 确定性评估，不隐藏模型或网络调用 |
| 在允许集合中下一步查什么、查询词和批次如何组织 | 模型 | 输出结构化调用或终稿提议，不直接执行来源请求 |
| 调用是否获准、是否还有预算、结果能否接收 | Nebula | 每次执行前后校验；模型与业务都不能绕过 |
| 事实含义、比较规则、报告内容是否成立 | 业务策略与校验器 | Schema 通过不替代语义校验 |
| 何时可以向用户宣布完成 | 持久提交结果 | 只有已确认终态；流结束或模型自述完成均不足 |

运行记录保存动作、参数、来源、拒绝原因与结果，不依赖模型输出隐式推理文本作为审计证据。首版不增加规划器、评价器等额外 Agent；后续只有出现可验证缺口时再评估。

## 2. 目录与依赖

下列目录及类名是完整目标，不是现有 API 清单；当前已有部分以 §1.2 为准。

```text
infrastructure/ai/nebula-ai-agent/
  src/main/java/io/nebula/ai/agent/
    api/          AgentRuntime, AgentModelGateway, AgentTaskPolicy
                  AgentRunStore, AgentRunRecovery, AgentEventSink
    model/        AgentRunRequest, AgentRunSnapshot, AgentRunResult
                  AgentExecutionContext, TaskAssessment, TaskUpdate
                  ValidatedProposal, FinalizationResult, TerminalDecision
    tool/         ToolCatalogSnapshot, ToolExecutor, AgentToolPolicy
                  AgentToolSource, ToolInvocation, AgentToolResult
    budget/       ExecutionBudget（含 ModelPermit、ToolPermit 嵌套类型）
    schema/       SchemaRegistry, ProtocolCodec
    context/      ContextProjector, ModelInputMeter
    artifact/     EntityRef, Evidence, Artifact
    recovery/     DefaultAgentRunRecovery
    event/        RunEventChannel
  src/main/resources/agent/schema/   公共协议 Schema
infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/
  agent/          SpringAiAgentRuntime, GovernedToolCallingAdvisor
                  GovernedToolCallingManager, GatewayChatModel
  mcp/            真实客户端与 AgentToolSource 适配
autoconfigure/nebula-autoconfigure/.../ai/
                  AgentAutoConfiguration, AgentProperties
examples/agent-example/
```

`agent → ai-core`；`ai-spring → ai-core + optional agent`；`rag → ai-core`。Agent 与 RAG 不互相依赖。自动配置对可选类的引用放在条件隔离的配置类中；单纯引入 JAR 不启动网络、线程或服务发现。

根 POM 增加模块；依赖管理增加 `com.nebula-projects:nebula-ai-agent`。A 使用 `org.springframework.ai:spring-ai-client-chat:2.0.0`，校验器采用已验证候选 `com.networknt:json-schema-validator:3.0.6`，版本统一管理。`nebula-starter-ai` 不默认开启或强制传递 Agent。消费方固定不可变构建坐标与摘要，不能只记录浮动 SNAPSHOT 名称。

公共签名只含 JDK 值类型和 `nebula-ai-core` 消息模型，不出现 Spring AI、Jackson、MCP、Servlet、Redis 或业务 RPC DTO。JSON 对象由不可变标准值构成，序列化库作为内部实现。

### 2.1 文件级交付要求

每个工作包交付正式源码、资源和直接引用正式类的测试；下表是放置规则，不声明目录中的所有目标已经实现。

| 交付位置 | 必须交付的内容 | 检查方式 |
|---|---|---|
| `nebula-ai-agent/src/main/java` 与 `src/main/resources/agent/schema` | §3 的公共端口、不可变值类型、版本化公共 Schema；§5–7 的通用机制 | 正反例读写测试；公共签名和 Maven 依赖不含 SDK 或 SIA 类型 |
| `nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent` | §4 的唯一驱动与消息桥接 | 测试真实 SDK 扩展时序，不能用独立循环替代受测对象 |
| `nebula-ai-rag/src/main/java/io/nebula/ai/rag` | §8.1 的受控入口、上下文、来源能力和逐路结果 | 新入口的范围/失败测试与既有普通 RAG 回归分别执行 |
| `nebula-ai-spring` 的 MCP 适配及对应测试 | §8.2 的真实客户端、固定目录映射与资源关闭 | 本地真实 Server 契约测试；不依赖生产凭证 |
| `autoconfigure/nebula-autoconfigure` | 属性类、条件配置、自动配置注册及资源所有权 | 启动矩阵覆盖默认关闭、正确启用、缺依赖、歧义与关闭 |
| `examples/agent-example` 及模块使用说明 | 中性任务、显式测试存储、模型/策略/store 接入示例 | 仅依赖正式模块；没有企业、认证或六卡规则 |

公共协议样例放在对应模块测试资源中，与 Schema 一起版本化；业务报告样例只由 SIA 维护。正式实现不依赖 `tools/*-probe`，也不把探针工程发布为应用依赖。

### 2.1 正式源码接口索引

下表是本次读取工作区后整理的实现入口，不是另一份 API 定义，也不表示已发布。上面的目标目录用于分工，实际类名、包名和签名从下列正式文件读取；不存在的目标类不能按目录示意推定为可调用接口。

| 实现入口 | 当前职责及消费方式 | 实施章节 |
|---|---|---|
| [AgentRuntime](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentRuntime.java) | `execute(request, context)` 是业务执行入口；SIA 不调用 SDK 内部会话 | §4；NB-04 |
| [AgentTaskResolver](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentTaskResolver.java) | `resolve` 装配本次绑定，`resolveSnapshot` 核对原策略版本；业务提供定义及初始化 | §3.4；NB-01/04 |
| [AgentTaskPolicy](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentTaskPolicy.java) | 四个确定性方法消费公共运行视图；查询和模型请求不放入策略 | §4；NB-04 |
| [AgentModelGateway](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentModelGateway.java) / [AgentModelExecutor](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/context/AgentModelExecutor.java) | Gateway 由应用实现单次实际传输；Executor 统一取得预算和取消上下文，主模型与工具子模型复用 | §6；NB-03 |
| [ExecutionBudget](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/budget/ExecutionBudget.java) | `ModelPermit`、`ToolPermit` 是该类的嵌套类型，不存在同名顶层源文件；Gateway 使用本次上下文许可，不另建账本 | §6；NB-03 |
| [AgentToolSource](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/tool/AgentToolSource.java) / [ToolExecutor](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/tool/ToolExecutor.java) | 来源提供发现与调用，Executor 负责受控执行；企业字段解释仍由业务处理 | §5；NB-02 |
| [AgentRunStore](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentRunStore.java) | 应用实现三参数 `begin`、带预期 revision 的 `commit` 和受权 `load` | §7；NB-05 |
| [AgentRecoveryStore](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentRecoveryStore.java) / [AgentRunRecovery](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentRunRecovery.java) | 过期读取、条件提交、事件读回与 `markExpired` 独立于活跃执行；应用负责恢复授权 | §7.2；NB-05 |
| [SpringAiAgentRuntime](../../infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/SpringAiAgentRuntime.java) | 唯一正式驱动的实现位置；不把其中 Advisor 或会话类型暴露给 SIA | §4；NB-04 |
| [AgentRuntimeConfiguration](../../autoconfigure/nebula-autoconfigure/src/main/java/io/nebula/autoconfigure/ai/AgentRuntimeConfiguration.java) | 八类应用端口与受控资源的装配入口；缺少真实端口不能用测试替身消除启动失败 | §9.2；NB-08 |

修改时先定位接口的实际消费者，再补对应契约测试。`internal` 包不是业务扩展接口；通用能力缺口在 Nebula 解决，SIA 不复制其中实现。此索引只核对文件与职责，测试通过和制品发布仍按 §11 单独记录。

## 3. 公共契约与双方责任

接口语义沿用总体设计 §5。以下签名用于明确职责，辅助类型须与 Schema 同步实现，不是可直接粘贴的完整 Java 文件。

```java
interface AgentRuntime {
    AgentRunResult execute(AgentRunRequest request, AgentExecutionContext context);
}
interface AgentModelGateway {
    ChatResponse nextTurn(ChatRequest request, AgentExecutionContext context) throws Exception;
}
interface AgentTaskPolicy {
    TaskAssessment assess(AgentRunView run);
    TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result);
    FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal);
    TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason);
}
interface AgentRunStore {
    BeginRunResult begin(AgentRunRequest request, AgentRunSnapshot initialSnapshot,
                         AgentExecutionContext context);
    CommitResult commit(String runId, long expectedRevision,
                        AgentRunSnapshot snapshot, AgentExecutionContext context);
    Optional<AgentRunSnapshot> load(String runId, AgentExecutionContext context);
}
```

`AgentToolSource.discover/invoke`、`AgentToolPolicy.authorize`、`AgentEventSink.accept`、`AgentRunRecovery.markExpired` 沿用总体设计签名。取消信号属于执行上下文，浏览器取消端点不进入框架。

`begin` 的三参数形式与当前未发布的 [AgentRunStore](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/api/AgentRunStore.java) 一致，是对总体设计二参数简写的实施细化：Runtime 初始化并校验完整快照，store 原子保存，不由 SIA 再生成另一份初始状态。公共 API 冻结时同步总体设计、传输 DTO 与双方契约测试；当前源码存在不等于兼容性验收通过。

| 契约 | Nebula 保证 | 业务必须提供 |
|---|---|---|
| Request | run/session/message、任务 ID/版本、inputHash、输入及前一快照引用 | 合法输入、服务端身份、业务 Schema；不从模型参数取用户身份 |
| ExecutionContext | 截止、取消、身份/范围引用、追踪和执行资源 | 已验证身份、凭证解析器；凭证永不序列化 |
| TaskAssessment | CONTINUE/CLARIFY/FINALIZE/FAIL、阶段与允许工具 | 缺失项、业务完成条件；不得提升权限或总预算 |
| TaskUpdate | 不可变状态/制品/实体索引，先校验后替换 | 原子地接收合格事实；禁止在策略内隐式查工具或模型 |
| ToolResult | 冻结的八状态（见 5.2）、双载荷、覆盖、成本和来源追踪；来源追踪可标注复用来源（NB-D03） | 源 DTO 白名单映射、逐主体状态和业务证据 |
| Proposal | 当前登记 Schema 通过后才构造 ValidatedProposal | 判断事实、比较与成果是否有效 |
| Snapshot | 输入、目录、策略/Schema 版本、预算、阶段、状态、制品、事件位置 | 持久存储、业务状态原版本校验和保留策略 |
| RunResult | 只返回已确认提交的结果或明确存储故障 | 不把网络流结束转换为业务成功 |

### 3.1 协议实现规则

- `schemaVersion=1.0` 是现有候选协议的版本；冻结时统一字段目录与读写测试。公共外壳在 Nebula 维护，SIA 只扩展业务 payload，不复制公共 Schema。
- ID 使用非空字符串；UTC 时间与持续时间分开；数组顺序保留；数字精度不得经 double 丢失；未知值和可选缺省分别表达。
- inputHash 采用既有候选算法：对象键排序、数组保序、十进制精确规范化后 SHA-256；不是 RFC 8785 的实现声明。身份和消息幂等另行校验。
- 公共外壳拒绝未知字段及必填 null；业务 input/state/artifact 由原版本业务 Schema 校验。序列化不能删除有业务意义的 null。
- 目录换版不改变在途快照；历史读取不依赖旧线程上下文；任何模型可见 runId 都不是授权凭证。

### 3.2 跨仓契约的唯一归属

同一契约只维护一份定义；另一仓通过依赖或消费测试引用，不复制实现。发生不兼容变更时先更新契约版本与双方测试，再切换消费者。

| 契约 | 定义归属 | 消费方验收责任 |
|---|---|---|
| 公共 Request、Snapshot、ToolResult、事件及错误分类 | Nebula `nebula-ai-agent` | SIA 能按固定版本读写，未知版本明确拒绝 |
| 模型消息 | Nebula `nebula-ai-core` | Hy3 保留完整工具轮次、精确 usage 与失败语义 |
| 工具执行、预算、取消、上下文及提交端口 | Nebula | SIA 所有实际主/子调用经过许可，不能旁路 |
| 受控 RAG 上下文、范围预检和逐路 trace | Nebula `nebula-ai-rag` | SIA 提供真实来源能力、身份范围和证据映射 |
| 业务输入/状态/报告 payload 的 Schema 与跨服务读取校验 | SIA `source-insight-llm-api` | SIA 两个服务消费同一份资源；Nebula 只提供公共外壳和通用校验能力 |
| 任务定义、来源字段、完成规则和报告模板 | SIA `source-insight-llm-service` | Nebula 执行注册的策略，不内置业务判断；matching 不重新生成报告 |
| matching RPC、数据库事务和任务所有权 | SIA matching | 框架 store 契约测试由真实适配实现通过 |
| 浏览器 API、SSE 适配与历史只读展示 | SIA llm / Showcase | 仅显示已提交结果，不反向提交权威正文 |

NB-01 与 SIA-01 的首次交接至少包含字段定义、Schema 版本、正反例、错误分类和版本兼容约定。NB-09 的最终交接再增加正式制品坐标、构建摘要、受影响测试结果和不支持项。中间交接允许继续依赖内侧的正式实现与测试，不能当作生产启用许可。

交接测试分为以下两侧：框架证明机制，业务证明实际适配和业务含义。同一公共协议直接引用 Nebula 正式类型与资源，不为独立分册复制测试循环或公共 Schema。

| 交接对象 | Nebula 测试必须证明 | SIA 消费测试必须证明 |
|---|---|---|
| Runtime / TaskPolicy | SDK 扩展时序、拒绝后的有界继续、确定性收尾；不依赖企业规则 | 六卡配置确实影响任务行为；入口只调用一个 Runtime；成果满足对应 minimum/full |
| ToolResult / Evidence | 请求与响应配对、权限先于分发、覆盖和未知值不丢失 | 原候选、企业/产品类型、主站认证及条件含义正确；具体反例见 SIA §13.3 |
| ModelGateway / ExecutionBudget | 主/子调用共用许可，超时与取消停止后续发送，未知用量不计为零 | Hy3 的实际每次请求、重试和 usage 与账本一致，不用测试计量器替代模型档案 |
| RunStore / Event / Recovery | 按确认结果推进、CAS 冲突停止、恢复不调用模型或工具 | 实际 matching 事务和所有权校验成立；已提交制品可读回；浏览器无权保存正文 |
| RAG / MCP 适配 | 范围预检、逐路失败记录、真实协议客户端和资源关闭 | 来源确实执行声明的过滤和权限；主站事实映射不随 RPC/REST/MCP 传输变化 |

双方分别记录直接受测的正式组件、固定版本和结果。任一侧使用替身时明确其证明边界；框架测试通过不勾选 SIA 业务验收，SIA 原故障回归通过也不勾选未验的框架机制。

### 3.3 端口实现清单

每个端口同时交付值类型、版本化 Schema、成功/失败样例和消费测试。下表是字段责任，不另建一份可漂移的序列化协议；最终字段以本模块登记的 Schema 为准。

| 对象或端口 | 必须保留的信息 | 调用与修改权限 |
|---|---|---|
| AgentRunRequest | 运行/会话/消息标识、任务定义及版本、不可变输入、输入摘要、前一快照引用 | 应用构造；模型不能改写身份、摘要或起点 |
| AgentRunView | 当前已接受状态、阶段、缺失项、实体/制品索引、版本和预算视图 | 策略只读；不能从此对象获得可绕过执行器的源客户端 |
| TaskAssessment | 本轮动作、阶段、允许工具、缺失项与澄清项 | 策略生成；Runtime 检查合法动作及权限只能收窄 |
| TaskUpdate | schemaVersion/runId、校验后的 state、artifacts、entities | 接收器返回不可变更新；业务要求检查结果放入业务 state，不新增同义公共字段 |
| ToolInvocation / AgentToolResult | 本次调用与运行标识、固定绑定、参数或双载荷、状态、逐主体覆盖、用量和来源 | 执行器核对请求与响应对应关系，失败也必须配对返回 |
| ValidatedProposal | 提议 Schema ID/版本及已通过结构校验的 payload | 仅登记的校验入口构造；不代表业务语义已通过 |
| FinalizationResult / TerminalDecision | 业务决定、原因及可保存的制品 | 策略判断内容；Runtime 负责提交，不自行把无工具输出判成成功 |
| AgentRunSnapshot | 输入、状态、目录和规则版本、预算、制品、revision、租约、截止及事件位置 | Store 按受信身份与 CAS 提交；事件和返回值引用已确认版本 |

调用顺序固定为：`begin → assess → 获准执行 → accept/finalize → commit → publish`。其中 `assess/accept/finalize` 不执行网络或模型调用；需要取证时返回阶段和缺失项，由同一 Runtime 驱动工具。应用可实现确定性业务计算，但不能在策略内隐藏实际外部成本。

### 3.4 每次运行的装配与初始化

框架接收业务注册的任务绑定，不通过全局可变 Bean 保存某次运行状态。当前正式目录已有下列未发布候选接口，NB-01 负责冻结其公共契约：

| 组件 | 输入与产出 | 约束 |
|---|---|---|
| AgentTaskResolver | request 与受信 context → 固定 AgentTaskBinding | 按任务 ID/版本解析；历史读取按原策略版本，不自动改用最新配置 |
| AgentTaskBinding | 策略、初始阶段、工具绑定、输入/状态/制品 Schema、提议规则和模型档案 | 固定本 run 的版本组合；不携带 Spring AI 类型或业务连接池 |
| initializer | request/context → 初始 TaskUpdate | 应用可组合受信的既有输入读取与确定性状态初始化；新事实取证走工具，读取限制见 §3.7 |
| AgentPromptFactory | 当前只读状态与 assessment → 获准消息 | 只生成白名单输入，不直接暴露完整快照；历史消息由框架统一管理 |
| AgentModelExecutor | 完整公共请求、档案、执行阶段 → 完整响应 | 检查上下文上限、预留额度、先写尝试账本再有界执行、按收据协议核销 usage；应用 Gateway 负责真实传输 |
| AgentAttemptLedger | 每次模型尝试的 opened/settled 记录 | 应用实现持久账本（NB-D04）；`opened` 失败即 `ATTEMPT_LEDGER_UNAVAILABLE` 且不发送，`settled` 失败不改变运行结果 |

初始化顺序为：校验请求与身份 → 解析并固定绑定 → 校验业务输入 → 受信读取既有输入并确定性初始化 → 校验状态 → 构造 revision=0、status=CREATED 的完整快照 → begin 确认。确认前不得请求模型或进行新事实取证；授权及已存输入读取按 §3.7 执行，不属于模型可选工具。初始快照包含输入、规则和目录版本、预算档案、状态、制品及截止，凭证和活跃线程对象除外。

身份与租约所有者分开：用户/服务身份控制访问，执行所有者标识控制同一 run 的写入竞争。执行标识由可信服务端生成并经 store 绑定，不因模型知道 runId 就获得写权限；传输方式在 SIA 的内部 RPC 中定义，不进入模型输入。

初始化交接需要同时验证结构、调用顺序与数据边界，不能只测试构造器可返回对象：

| 验收情形 | Nebula 的责任 | 业务的责任 |
|---|---|---|
| 业务输入版本未知或结构不合法 | 拒绝进入 SDK 执行；模型和取证调用数均为 0 | 提供对应版本 Schema，不将损坏输入降级为无条件任务 |
| initializer 返回其他 run 的更新或无效业务状态 | 校验 TaskUpdate 的 runId、状态及制品 Schema，不保存为合法初始快照 | 只生成本 run 的不可变状态，不持有其他 run 的句柄或可变容器 |
| 输入合法，但有待确认条件或未知事实 | 保留业务状态，不替应用填值或决定任务成功 | 明确记录未知、冲突与缺槽位，交由已登记策略判断下一步 |
| 初始快照保存失败或确认不确定 | 不请求模型或业务源，按存储确认规则处理 | 真实 store 不伪装成保存成功，不改用浏览器或内存保存 |
| 同消息重复受理 | 以 begin 的幂等结果决定返回或运行，不产生第二个驱动 | 保持消息键与输入摘要稳定，不刷新原观测时间来制造新输入 |
| 模型上下文投影 | 只消费已登记的提示与状态投影，不序列化完整受信 Context | 源 ID 映射、凭证和内部字段留在服务端；业务句柄仅用于引用，不用于授权 |

这里不新增企业、产品、认证或「条件未知」的公共字段。业务初始状态的内容及六卡差异由 [SIA 分册 §4.5](../../../../vocoor-projects/source-insight-ai/docs/design/33-sia-agent-integration-implementation.md#45-六卡初始化与未知状态的交接契约) 定义；双方通过公共 TaskUpdate 和已登记业务 Schema 交接。初始化测试通过只证明该边界，不代替任务解析、真实 store、来源权限及完整执行验收。

### 3.5 三层状态与判定责任

来源请求、工具调用和整个任务是三个不同的判定对象。不得共用一个「成功」布尔值，也不能通过同名枚举直接转换。

| 层次 | 记录对象 | 判定者及消费方式 |
|---|---|---|
| 来源层 | 每次真实来源尝试的范围检查、是否分发、返回数、完整性和失败原因 | 来源适配器记录，框架核验；被拒绝的来源即使没有执行也必须可见 |
| 工具层 | 一次 invocation 的结果、所有来源记录、逐主体覆盖与成本 | ToolExecutor 校验聚合结果；部分来源有数据不能抹去其他来源失败 |
| 任务层 | 已接受事实是否满足当前任务的 minimum/full，以及最终提交是否确认 | 业务 TaskPolicy 判断成果，Runtime 提交；工具 OK 不直接产生 COMPLETED |

具体枚举以各层登记的 Schema 为准。NB-D02 已冻结：三层共用同一八状态表，`SCOPE_REJECTED` 是独立状态而非 DENIED 的原因；来源层 `SCOPE_REJECTED` 恒 `scopeCheck=REJECTED` 且 `dispatched=false`，且 `scopeCheck=REJECTED` 只能配 `SCOPE_REJECTED`。该决定不授权业务将拒绝解释为空结果。

任务完成不表示每个业务对象均合格。有充分依据的排除或范围穷尽后的有效负结果，可以由业务策略判定为完整成果；证据未知、查询未完成不能据此变成成功。框架只执行并提交策略决定，不内置「有推荐才算成功」或「查询成功即评估完成」的规则。具体的排除依据、检查适用性与负结果条件由业务分册定义并测试。

跨层测试至少包含：必需来源失败但其他来源有数据、所有来源拒绝且远端调用为零、工具查询成功但业务证据不足、业务成果有效但提交未确认。四者均不得向用户发布无条件的完成结果；业务已达 minimum 时是否可保存 PARTIAL，由原版本策略决定。

### 3.6 多个业务制品的原子交接

一次业务成果可以包含多个相关制品，例如结构化结果及其展示投影。框架不定义二者的业务字段，也不把展示正文加入公共协议；业务通过同一个 `FinalizationResult.artifacts` 返回完整集合。

当前正式 [FinalizationResult](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/model/FinalizationResult.java) 没有 state 更新字段；[AgentRunSession](../../infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/AgentRunSession.java) 接收提议后校验并提交返回的制品，不会再读取业务策略的私有状态。消费方不能在 finalize 中只修改本地 state 或 Bean 字段，再期待 store 自动获得这些内容。

| 责任方 | 实现要求 | 必需验收 |
|---|---|---|
| 业务策略 | 在返回前生成、校验全部相关制品及其交叉引用；类型与 Schema 由业务登记 | 缺少配对制品、引用其他运行、版本或内容摘要不一致时拒绝，不返回半份成果 |
| Nebula Runtime | 校验集合中的每个制品及整个快照容量，使用同一 revision 提交；不逐个保存、不为节省容量丢弃其中一个 | 第二个制品无效或集合超限时，不提交第一个制品对应的成功终态 |
| 业务 store | 按同一快照原子保存制品与所需业务投影；提交响应丢失后确认原摘要 | 原子性、确认丢失、重复提交与读取后内容一致 |

`TerminalDecision.artifacts` 遵守相同规则，但无模型恢复只保留原版本已接受的成果，不为补齐展示内容重新生成报告。框架执行收据不能替代业务制品，也不能作为 minimum 的依据。

持久消费者通过 `ProtocolCodec.validateExecutionRecord` 校验已存框架收据，传入原版本的工具结果限制解析器及业务制品校验器即可；不需要 ToolBinding、活跃来源或内部 RuntimeArtifacts 类型。驱动仍复用同一内部校验实现。该端口不能用统一默认限制替代原目录版本解析，也不把业务报告含义迁入框架。

本节只细化现有公共集合的使用方式，不增加第二个保存回调或执行循环。SIA 的具体报告配对字段由 [SIA 分册 §8.2](../../../../vocoor-projects/source-insight-ai/docs/design/33-sia-agent-integration-implementation.md#82-报告与正文的提交载荷) 独立定义；NB-04/05 证明原子机制，SIA-06/07 证明内容及持久映射。

### 3.7 受理读取与 Agent 取证的边界

「begin 前不取证」不等于禁止校验用户或读取指定的已存输入。框架保持传输无关，应用负责这些读取；不把 HTTP 请求、业务 RPC DTO 或凭证提供者的实现加入公共协议。

| 操作 | 责任与发生位置 | 必须满足的边界 |
|---|---|---|
| 身份与输入归属校验 | 应用受理层；需要时在来源端复验 | 服务身份与用户范围分别验证，不能使用请求体声明的所有者 |
| 读取指定的已存输入或前一已提交快照 | 应用准备函数；可在 initializer 回调中组合 | 只读、精确引用、有截止和资源上限；不得重搜、补取新事实或改用最新输入 |
| 从已加载输入生成 TaskUpdate | 应用确定性初始化器 | 无模型和源查询；保持原观测、未知项、主体及版本 |
| 查询新证据或重新核实旧事实 | begin 确认后的 Agent 工具 | 经过统一许可、范围检查和模型/远端预算；不能藏入准备函数 |

受理读取的耗时、真实请求及失败仍须由应用记录，等待受同一总截止约束；它不占模型提议工具次数，也不是不受限制的免费查询通道。重试、嵌套鉴权请求和取消行为由具体传输适配验收，不凭一个逻辑调用推定只有一次物理请求。任何读取失败都不得产生空成功输入。

应用绑定保持调用级身份隔离，凭证不写入 Request、Snapshot、Artifact、事件或模型消息。HTTP、gRPC、MCP 分别验证身份传播和服务注册；一个传输通过不证明另一个也安全可用。实际配置、头字段及业务读取 DTO 只在消费方分册维护。

NB-01/04 验证「输入准备失败时模型与取证调用为 0，begin 不保存无效状态」；消费方验证真实授权、指定输入读取、传输注册及并发身份隔离。SIA 的具体原轮次绑定见配套分册 §5.3；两侧测试不能相互代替。

## 4. 唯一执行驱动

```mermaid
sequenceDiagram
    participant A as 业务入口
    participant R as SpringAiAgentRuntime
    participant P as TaskPolicy
    participant T as ToolExecutor
    participant M as ModelGateway
    participant S as RunStore
    A->>R: execute(request, trustedContext)
    R->>S: begin / 确认幂等与所有者
    loop 未提交终态且预算允许
        R->>P: assess
        R->>M: 完整轮次，FINALIZE 不带工具
        alt 获准工具调用
            R->>T: 统一许可、调用、投影
            R->>P: 按原调用顺序 acceptToolResult
            R->>S: commit 中间快照
        else 终稿提议
            R->>R: Schema 校验
            R->>P: finalizeResult
            R->>S: commit 终稿或拒绝记录
        end
    end
    R-->>A: 已提交结果；事件从提交后发布
```

图中 CLARIFY/FAIL、取消及预算耗尽直接走无模型收尾；不是每轮都必须调用模型。已终结的幂等请求直接读取，活跃所有者拒绝第二个驱动。

### 4.1 Spring AI 适配边界

复用 SDK 的 ToolCallingAdvisor 循环，治理放在同一驱动的扩展中；外部不再包一层 while/retry。官方 2.0.0 提供 [Manager/Eligibility 注入](https://docs.spring.io/spring-ai/docs/2.0.0/api/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.Builder.html) 和 [ToolCallingManager](https://docs.spring.io/spring-ai/docs/2.0.0/api/org/springframework/ai/model/tool/ToolCallingManager.html)。本地 [Advisor 扩展探针](../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/AdvisorExtensionProbeTest.java) 是 Hook 时序的依据，不能拿文档 API 存在代替运行验收。

| 适配位置 | 唯一职责 | 必须防止 |
|---|---|---|
| GatewayChatModel | Spring 消息与公共消息转换，调用应用 Gateway，保留 usage/finishReason/工具顺序 | getOptions 返回不支持工具的类型导致治理 Hook 被跳过；自行更换模型传输 |
| doBeforeCall | 调用策略、固定本轮工具、检查上下文和预留预算 | 模型自定阶段、FINALIZE 仍携带工具 |
| GovernedToolCallingManager | 将真实工具调用委托 ToolExecutor，生成完整成对结果 | 默认回调旁路、自动发现原始工具、重复执行 |
| doAfterCall | 消费已由统一模型执行器核销的轮次，处理提议验证与拒绝状态，配合 Manager 完成工具轮提交 | 重复核销、usage 缺失按零计、未提交就开始下一轮 |
| doFinalizeLoop | 将确认提交的终态映射为响应 | SDK 停止循环直接视为业务完成 |
| EligibilityChecker | 支持无工具提议被拒绝后按预算继续 | 虚构工具调用来驱动修复 |

这些类名是目标组织方式；迁移时保留已验证时序，不要求照搬探针内嵌类。Builder 复制不得共享 run 的可变状态。只装配一个治理 Advisor/Manager，核对自动注册行为，防止 SDK 再自动添加一套循环。

### 4.2 分支约束

1. 同轮全部工具按原顺序预留；仅互不依赖且获准的调用并发，合并和提交串行。
2. 所有拒绝调用都有配对工具响应；未知工具、越权及非法参数不得到达源端。
3. 结构失败不调用业务 finalize；结构与语义拒绝共用修复次数。拒绝先持久化，再进入下一轮。
4. FINALIZE 返回工具时记录 POLICY_VIOLATION，不执行。有效终稿只在提交确认后结束。
5. 提交确认丢失只核对同一提交，不重跑模型或远端。取消、超时、旧 revision 的迟到结果不合并。

### 4.3 必须实现的失败分支

| 触发条件 | 执行器或 Runtime 的行为 | 可断言的验收结果 |
|---|---|---|
| 未知工具、无权调用、非法参数 | 返回配对拒绝结果，不分发源请求 | 源端调用次数为 0，拒绝原因可追踪 |
| 模型输出结构无效 | 保存拒绝原因，按剩余修复额度继续或确定性收尾 | 不调用业务 finalize；不伪造工具调用推动循环 |
| 提议结构合法但业务不成立 | 接受 REJECTED，不提交成功报告 | 修复耗同一预算；拒绝提交后才进入下一轮 |
| 源成功但范围未穷尽或发生裁剪 | 返回 PARTIAL 及真实覆盖 | 请求主体分母不变，EMPTY/complete 不被误置 |
| 超时、取消、源异常 | 关闭本地资源，结算实际尝试，拒绝迟到值 | 失败不变为空成功；未知 usage 不按 0 计 |
| 并发工具交错完成 | 独立记录各调用成本，按原调用顺序接收 | 不以全局计数差推算单工具成本；无串账、重复合并 |
| 持久提交失败或确认不确定 | 核对同一 run/revision/提交摘要，不重发模型 | 未确认前没有成功制品事件；无重复历史 |
| SSE 断线或提示队列满 | 不改业务终态；允许丢提示，结果从快照读取 | 已提交制品可读，不要求浏览器重新生成或保存 |

普通资源释放与强制终止应区分：父调用正常退出不能无记录地丢弃已获许可的子调用；超时/取消必须停止后续发送，并对已发送但未确认的子调用作保守结算。行为须由预算与取消的联合测试证明，不能只验证计数器或线程中断其中一项。

## 5. 工具治理与数据边界

### 5.1 目录及唯一入口

目录固定 `toolId/bindingId/wireName/catalogRevision`、Schema、只读属性、所需 scope、批量/分页能力、调用成本上界及投影版本。发现不等于授权；同一能力的实际绑定在建目录时决定，不能把口径不同的同名来源交给模型随机选。

执行顺序：解析本轮名称 → 身份/阶段/调用权限交集 → Schema 与参数边界 → 预算和有界资源许可 → 可复用只读结果检查或源调用 → 结果 Schema/白名单/范围检查 → 业务接收 → 快照提交。任何一层只能收窄权限。

去重范围仅限同 run；键含绑定版本、规范化参数、身份/数据范围摘要。失败不缓存为成功；重新读取须经策略允许。每次命中仍复验权限与时效，当前 invocation 计一次，实际远端次数为零，释放未使用的预留。

正式执行器的整轮入口先按调用顺序预检与预留，再分发；仅明确独立的调用并发，结果仍按原顺序交给 Runtime。单批最多 128 个调用等待者，实际来源另受有界池控制；SIA 的工具和候选上限继续取更严格值。同 invocationId 重复提交不再次执行来源，这不同于同参数只读取证的复用。

若完整失败覆盖本身超过绑定回复限额，抛出 `ToolResultLimitException`，停止这一轮而不删除主体或发送超限内容；Runtime 应作无模型收尾，不能无预算重试。批量预检中途失败时释放前面所有预留，不能留下未分发的额度占用。

**NB-D03（已冻结，2026-09-07）：** SourceTrace 以可选字段 `reusedFromInvocationId` 表达「复用同 run 内更早调用的来源观测」。复用条目恒 `dispatched=false`、`scopeCheck=PASSED`（命中时重新复验范围）、状态仅限 `OK/EMPTY/PARTIAL`、`errorCode` 为空，`returnedCount` 沿用原观测；不得指向本次 invocationId。复用条目只能由执行器在去重命中时标注，来源自行声明复用按 `FAILED/SOURCE_REUSE_CLAIMED` 拒绝。去重命中的实际执行属 NB-02，本决定只冻结字段与不变量。

### 5.2 结果与投影

结果状态冻结为八个：`OK/EMPTY/PARTIAL/DENIED/SCOPE_REJECTED/FAILED/TIMED_OUT/CANCELLED`（NB-D02，2026-09-07）。总体设计写的「至少七个」是下限，本分册以八状态表为准，两仓不得各自转换。

| 状态 | 含义 | 派发 | 不变量 |
|---|---|---|---|
| OK | 查询成功且覆盖完整、有数据 | 是（或复用） | 覆盖 complete，returned>0 |
| EMPTY | 查询成功、范围已穷尽、无数据 | 是（或复用） | 覆盖 complete，returned=0，所有来源 EMPTY |
| PARTIAL | 有数据但覆盖不完整 | 是（或复用） | 覆盖 complete=false |
| DENIED | 调用权限被拒：身份/目录/阶段/策略/重复调用，或来源自报权限失败 | 可前可后 | 携带错误码；派发前用量为零 |
| SCOPE_REJECTED | 数据范围在派发前被拒 | 否 | 所有来源 scopeCheck=REJECTED、未派发，用量为零，主体全部 SCOPE_REJECTED |
| FAILED | 执行失败，含派发后才发现的范围问题（LATE_SCOPE_REJECTION） | 可前可后 | 携带错误码 |
| TIMED_OUT | 超时 | 可前可后 | 携带错误码 |
| CANCELLED | 取消 | 可前可后 | 携带错误码 |

DENIED 与 SCOPE_REJECTED 的区别：前者是「不允许你调用」，后者是「允许调用但请求的数据不在本 run 范围内」；后者按主体落到 `SubjectCoverage.state=SCOPE_REJECTED`，业务可据此追问而不是重试。EMPTY 必须证明查询成功且约定范围已穷尽。覆盖记录包含原请求主体、源返回数、模型可见数、完整性与分页；遗漏主体是协议错误或明确 DEFERRED，不缩小分母。

`reason` 区分 `NONE/PAGE_REMAINING/ITEM_LIMIT/BYTE_LIMIT/SOURCE_PARTIAL`。同一覆盖摘要进入模型与用户可见制品。实体记录与其证据成组投影，被省略证据不能继续用于模型提议校验；保存内部白名单记录不等于允许模型使用。

数据分级为 PUBLIC/DELEGATED/INTERNAL/SECRET；未列字段默认拒绝。模型只接收 modelView 和获准引用，不接收原始响应、完整 Snapshot 或凭证。Artifact 也必须经过用户可见白名单，不是任意 localPayload 的新名字。

正式运行收据沿用 Artifact 外壳，使用框架保留类型 `AGENT_EXECUTION_RECORD`、版本 `1.0` 与 `kind/value` 载荷，保存合格工具结果、拒绝和完成决定。业务不得创建新的 `AGENT_` 类型；收据不算业务最小成果，不自动进入模型输入或报告。完整批次收据先保留，再逐项接收业务状态。历史读取同时校验公共收据协议与其中引用的原版本业务制品；容量与崩溃窗口仍须按 NB-03/05 验收。

### 5.3 Schema 与资源限制

复用登记器的 Draft 2020-12 元 Schema 检查；先验规则资源和支持关键字，再编译。禁止网络引用和循环引用；仅允许已约定的本地 `$defs`、date-time 断言及有界 ASCII pattern 子集，不声称支持所有 JSON Schema 语法。

候选边界沿用已有证据：单 Schema 64 KiB/512 节点/4,096 展开节点；JSON 深度 32；input/state/单 payload 各 1 MiB，快照 4 MiB。它们是本地协议边界，不是生产容量保证。工具结果/模型回复上限来自业务绑定，SIA 的 256 KiB/16 KiB 不写成所有应用不可配置的常量。

## 6. 预算、上下文与取消

ExecutionBudget 持有唯一账本：时间、主/子模型调用、模型提议工具数、实际远端请求、Token、修复次数。所有适配器取得同一账本的许可，不建立第二份独立额度。

1. 受理时固定档案和绝对截止，预留终稿与提交空间。任务策略只允许收窄。
2. 发起调用前预留最坏输出与内部请求成本；每次真实尝试分别登记，包括首块前重试、嵌入和重排。
3. usage 已知按真实值核销；未知但已发送按保守上界计并标 ESTIMATED/UNKNOWN。没有安全上界的模型档案不得上线。
4. 持久计数只代表最后提交，崩溃窗口未确认尝试不能解释为零费用。完整尝试记录经 `AgentAttemptLedger` 持久化（NB-D04，2026-09-07 交付）：执行器在排队和发送之前写入 `opened`，结清后写入 `settled`；只有 `opened` 的记录按 Token 上界计成本。仍不声称 exactly-once。
5. 队列等待占用预算；局部 timeout 只能缩短总截止。忽略中断的任务占用有界池，不无限补线程。
6. 取消停止后续调用和结果接收，关闭本地传输；远端是否停止单独记录。成功/取消竞争以存储 CAS 为准。

上下文投影保留必需输入和完整工具调用/响应对，可选明细按稳定优先级整块省略，并保留引用。计量覆盖全部消息、工具 Schema 与输出预留；不能截断 JSON、删除原对象或隐式调用摘要模型。最小输入超限返回 CONTEXT_LIMIT；旧轮次成对投影仍需迁移验证。

框架接收业务提供且已验证的 ModelInputMeter，测试字节函数不作为生产 tokenizer。时间/Token 数值由消费方实测档案给出，不提供「无限」默认值。

模型许可的预留、实际发送和结算分开：统一模型执行器预留额度，应用 Gateway 在实际发出请求前登记开始，执行器收到响应后统一核销；未发送的取消不计为已发尝试。隐藏重试必须禁用或逐次申请许可，不能一个许可覆盖多个实际请求；主模型、子模型和终稿使用同一账本，避免 SDK Hook 与 Gateway 重复扣账。

远端收据协议按 D-2 冻结，结算以 `ExecutionBudget.Settlement`（`basis` 为 ACTUAL/ESTIMATED/UNKNOWN/NOT_DISPATCHED）表达：许可已按收据结清后再次结算拒绝为 `RECEIPT_DUPLICATE`；许可因超时、异常或取消已按上界结清后到达的迟到收据返回 `accepted=false`，不改写账本，不触发重试，也不改写终态报告。工具的远端请求计数在派发时登记于同一账本，来源自报的用量不被采信。模型档案准入封顶为上下文 8,388,608 Token、输出 1,048,576 Token、单次超时 30 分钟，超出即拒绝。

## 7. 状态、持久提交与恢复

模型调用失败须保留发生位置。正式 `AgentModelExecutor` 在供应商回调边界将非取消类运行时异常标记为 `MODEL_FAILED`，先复核当前预算与取消；框架自身的模型档案、计量、预算及调用后结算检查仍在该边界之外。否则 SDK 将普通运行时异常当成 `TASK_FAILED`，业务策略无法按「模型不可用」使用已有事实收尾。该行为已由 SIA 产品取证后的第二次模型失败用例覆盖；是否足以形成部分报告仍由业务 minimum 判定，不在框架生成报告或降低业务标准。

状态为 CREATED、RUNNING，以及终态 CLARIFIED/COMPLETED/PARTIAL/FAILED/CANCELLED。CLARIFIED 结束本 run，用户回复新建 run。框架不定义「供应商报告」完成条件。

- begin：按应用/所有者/session/message 幂等；相同键不同摘要拒绝；已有终态直接返回。
- commit：携带 expectedRevision 和不可变完整快照，由业务在一个本地事务中检查所有者、父资源、租约与终态，保存快照及相关业务历史。
- 确认不确定：读回完整提交摘要、revision、预算、制品及事件位置。相同报告文字不证明相同提交。
- 发布：已提交的制品与终态先存后发；投递失败不回滚业务，不再执行工具。
- 读取：新受信身份复验权限；按原 Schema/策略版本解释。不支持版本明确拒绝，不自动猜测或升级证据。

存储端口的返回决定后续动作，不通过空值或异常文本猜测成功：

| 返回或故障 | Runtime 的下一步 | Store 的责任 |
|---|---|---|
| begin CREATED | 核对已保存的初始快照后开始运行 | 初始快照、幂等键和执行所有者同事务保存 |
| begin EXISTING，已终态 | 原版本校验后直接返回已提交结果 | 不新建历史，不刷新旧证据 |
| begin EXISTING，仍活跃 | 返回运行中或占用冲突，不启动第二个循环 | 不把相同请求视为租约接管许可 |
| commit COMMITTED / ALREADY_COMMITTED | 核对完整提交身份和摘要后发布 | 同一提交返回相同持久结果，不只返回一段报告文字 |
| commit CONFLICT | 停止当前写入，不覆盖胜出的版本 | 明确区分 revision、所有者、终态等冲突原因 |
| 提交响应丢失 | 只读回核对同一提交；无法确认则返回存储故障 | 提供完整快照和事件位置，不触发模型或业务源重放 |

存储故障不应再次进入业务失败收尾并盲目提交另一个终态；先确认前次提交是否成功。持久化测试必须覆盖初始快照保存失败、终稿提交后响应丢失和确认载荷被篡改三个不同窗口。

`DefaultAgentRunRecovery` 只依赖存储与确定性策略，不注入模型或工具。业务负责扫描，框架重读后仅在 `leaseExpired && runDeadlineExpired` 时收尾；缺原策略记录 POLICY_VERSION_UNAVAILABLE，保留旧制品只读。恢复不是接管并续跑步骤。

当前未发布的 [AgentEvent](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/event/AgentEvent.java) 外壳使用 `schemaVersion/runId/revision/sequence/type`，type 为 HINT 或 SNAPSHOT_COMMITTED；提示携带 code，提交事件携带 status/snapshotRef，不提供任意 payload 插槽。应用页面的报告、追问和终态展示由已提交快照映射，不要求框架新增业务事件类型。NB-01/05 冻结时统一 Schema 与消费端，不能同时维护两套同名公共事件。

编号使用 `sequence=revision*2^20+offset`，持久事件 offset=0，提示占其后区间，受 JavaScript 安全整数限制。队列有界，提示可丢，制品/终态可从快照同步；读取最后快照不承诺重放全部提示。

### 7.1 容量不足时仍可确定性结束

快照、单制品和索引限制必须联合计算。当前未发布的 [AgentRunSnapshot](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/model/AgentRunSnapshot.java) 还限制最多 128 个制品、2,000 个实体；业务制品与框架收据共用制品额度。不能只检查某次工具回复大小，等终态提交时才发现没有空间。

- 初始化时验证完整输入、固定目录和初始状态能保存，并为无模型失败/取消收尾保留空间。预留大小由实际序列化结果和登记的载荷上限计算，不以固定经验字节数代替。
- 调用前检查整批回复上界及必要收据的可容纳性；接受状态更新前，暂存并校验新快照，不先修改当前有效状态。
- 接近容量上限时停止追加可选查询，由业务对已接受内容判断 PARTIAL 或 FAILED；保留原对象分母和真实缺口。不能删除必需对象、静默丢弃证据或只保留前几项以便提交。
- 已发送尝试的结果或收据无法接收时，明确记录容量原因和已知成本；未提交内容不得宣称已经保存。存储确认失败仍按 §7 处理，不反复请求模型补救。

NB-03/05 的验收增加「刚好到边界、超出一项、整批超限、终稿大于剩余空间、取消与容量耗尽同时发生」。要证明最后已提交状态不损坏、停止后没有新来源请求、用户不会收到虚假完成事件。若现有协议无法在限额内表达必要失败记录，先修正协议或准入边界，不能隐式扩大限制。

正式 `SnapshotCapacity` 已对初始化、整批工具收据、状态接收和拒绝提交检查容量，为无模型失败/取消保留一个收据及序列化空间；可变元数据按数字及 JSON 转义上界计量。容量失败使用 `SNAPSHOT_LIMIT`，不混同于模型上下文 `CONTEXT_LIMIT` 或工具回复 `TOOL_RESPONSE_LIMIT`。业务收尾制品仍超限时保留已接受状态，以紧凑 FAILED/CANCELLED 终态结束；不再次调用策略或模型。真实业务规模及未提交尝试审计仍需独立验收。

### 7.2 确定性恢复的正式端口

恢复与活跃运行的提交权限不同，因此不冒用已过期的执行所有者调用普通 commit。以下端口已进入正式模块，公共签名不依赖模型、SDK 或业务 DTO：

| 端口或对象 | 职责与限制 |
|---|---|
| AgentRunRecovery.markExpired | 按 runId/expectedRevision 和新的受信上下文发起恢复；不是租约接管或步骤续跑 |
| AgentRecoveryStore.loadForRecovery | 授权后返回完整已提交 Snapshot 与数据库 observedAt |
| AgentRecoveryPolicyResolver / AgentRecoveryPolicy | 只解析原 TaskPolicyVersion，确定旧制品是否达到业务 minimum；不补取事实 |
| AgentRecoveryStore.commitExpired | 在同一事务重新验证身份、完整预期快照、双重过期和 CAS，保存终态及事件 |
| AgentRecoveryStore.committedEvent | 读回已提交事件，与完整终态摘要共同确认；单个 boolean 确认不证明成功 |
| RecoveryView / RecoveryDecision / RecoveryResult | 复用完整快照；结果为 FINALIZED/NOOP/CONFLICT，只有 FINALIZED 附带确认后的 PARTIAL/FAILED 快照 |

CREATED 与 RUNNING 均可发生受理后崩溃，均按数据库时间的 AND 条件处理；已有终态不重新判断。缺原版本明确 FAILED/POLICY_VERSION_UNAVAILABLE；策略注册服务不可用不伪装成版本不存在。恢复只改变 revision、终态、原因和事件位置，原输入、状态、目录、预算、实体、制品及时间保持原值。框架收据不能作为业务 minimum。

新增 `recoveryView/recoveryDecision/recoveryResult` 三份 `1.0` Schema，嵌套 Snapshot 仍使用同一公共快照协议校验。响应丢失只读回核对，不重复策略或写入；事件失败不回滚确认结果。存储替身覆盖事务契约；真实进程中断已由 §7.3 的子进程测试覆盖，实际数据库授权与过期扫描仍由 SIA 持久适配补齐。

### 7.3 真实进程中断、生产容量与历史策略

进程级中断不用替身模拟。`nebula-ai-spring` 的 `ProcessInterruptionRecoveryTest` 以 `ProcessBuilder` 启动独立子 JVM 跑正式 SDK 循环：子进程完成第一轮工具调用并提交 RUNNING 快照，在第二次模型请求已写入尝试账本、尚未发送时写下标记并永久阻塞，父进程 `destroyForcibly` 后只凭共享目录里的快照与账本继续。父进程验收的事实：

- 磁盘快照为 RUNNING、revision 1，含业务制品与工具收据，预算计数与中断前一致；账本恰有一条只 opened 未 settled 的记录，成本为预留上界，不为零。
- 同一消息再次到达，`begin` 返回活跃 EXISTING，运行时抛 `RUN_ALREADY_ACTIVE`，模型与工具调用为零；不存在接管续跑。
- 恢复按数据库观察时间判断：租约与截止期都未到 NOOP；只有截止期到 NOOP；两者都到才按原策略版本收尾为 PARTIAL。终态只改 revision、status、reasonCode 与事件位置，输入、目录、预算、状态、制品、实体与时间全部等于中断前。
- 恢复路径没有模型网关与工具源：账本文件在恢复前后逐字节相同，策略解析器只收到原版本；恢复后重复恢复为 NOOP，重复消息按原终态返回且不调用模型。

`FileRunStore`/`FileAttemptLedger`/`InterruptedRunMain` 仅存在于测试目录，快照与事件写同一文件并以原子改名替换；它们不是持久化实现，自动配置不会选择它们。

生产容量与历史策略归应用存储，框架只定义可执行的上限与读取规则：

| 项目 | 规则 |
|---|---|
| 快照信封 | 单快照序列化不超过 4,194,304 字节；目录、制品各不超过 128 项，实体不超过 2,000 项；超限 `INDEX_LIMIT`/`SNAPSHOT_LIMIT`，由 `SnapshotCapacity` 在初始化、整批收据、状态接收与拒绝提交前检查 |
| 修订与事件位置 | `revision * 2^20 + offset`，上限受 JavaScript 安全整数约束；单 run 最多约 8.6e9 次修订，实际由预算的模型/工具上限先行截断 |
| 终态归档 | 终态快照是幂等键的权威结果：归档或迁移后 `begin` 仍须能按同一幂等键返回 EXISTING 终态，否则重复消息会启动新循环并重复计费。归档窗口内不得删除 `schemaVersion=1.0` 快照的任何字段 |
| 策略版本保留 | 只要存在引用某 `TaskPolicyVersion` 的 CREATED/RUNNING 快照，该版本的恢复策略就必须可解析；下线后到期的运行记 `FAILED/POLICY_VERSION_UNAVAILABLE` 并保留旧制品只读，框架不猜测替代版本 |
| 账本保留 | 只 opened 未 settled 的记录在归档前一直按上界计入成本；应用可在确认对应 run 已终态后把它结清为 UNKNOWN，不得改写为零或删除 |
| 不支持版本 | 读取到未知 `schemaVersion` 明确拒绝（快照 `RUN_PROTOCOL_VERSION`、事件 `UNSUPPORTED_EVENT_VERSION`），不自动升级或猜测字段 |

## 8. RAG 与 MCP 独立适配

三者不是替代方案，禁止因引入 MCP 再造一套运行、预算或业务证据协议：

| 能力 | 解决的问题 | 不负责 |
|---|---|---|
| Agent Runtime | 根据状态选择并执行下一步获准动作 | 判断特定企业认证或产品适配 |
| RAG | 从获准语料中检索可定位、可追溯的材料 | 用生成答案替代权威字段，或自行扩大数据范围 |
| MCP | 用标准协议发现和调用已授权的远端能力 | 决定业务真实性、授予访问权限或绕开统一执行器 |

结构化 API、RAG 与 MCP 的业务选用规则由消费方定义。框架仅验证绑定、权限、成本和结果契约；同一业务能力更换传输方式不能改变其事实口径。

### 8.1 受控 RAG

`nebula-ai-rag` 已增加调用级 `RagExecutionContext`，正式入口为 `RagPipeline.retrieveEvidence(RagEvidenceQuery, RagExecutionContext)`，返回 `RagEvidenceResult`；保留现有 query/构造器的兼容行为。新增类型在 `io.nebula.ai.rag.evidence`，不引用 Agent 类型；真实来源绑定与生产范围验收尚未完成。

上下文含截止、取消、受信必需范围和实际尝试计量回调。返回融合结果、融合前各路记录及 RetrievalTrace；业务再作 Evidence 映射。

处理顺序固定为范围能力预检 → 合格来源快照 → 变体/查询 → 各路状态 → 融合。能力包括键、操作符和值类型；不把 IN 或布尔/数值强制转换为字符串 EQ。所有 fallback 仅在合格集合内，范围拒绝在分发及改写前发生。

Trace 状态为 OK/EMPTY/SCOPE_REJECTED/TIMED_OUT/FAILED/CANCELLED；含 retrieverId、variantId、scopeCheck、dispatched、返回数、耗时和错误码。保留当前检索器的防御性校验，但引擎不再将范围异常吞成空成功。

首版 Agent 取证采用 Trim 单变体、既有融合算法、无答案生成、无 LLM 改写/重排；SIA 的独立类型绑定保证不改变普通问答。旧 Retriever 没有真实能力证明时不得自动包装为支持受控范围。

受控入口的实现步骤与结束标准：

1. 校验并冻结本次来源目录、必需范围、查询与上限。所有来源先完成能力预检；被拒绝来源记录 `SCOPE_REJECTED/dispatched=false`，没有工作线程提交、嵌入或源请求。合格集合为空时仍返回拒绝记录，不调用旧入口。
2. 对合格来源传播同一总截止和取消信号；来源局部 timeout 只能缩短总截止。每次实际嵌入、检索或获准重试经过同一计量回调，不把一次逻辑检索视为固定一次远端请求。
3. 校验每路返回的 ID、正文、数量、范围与 metadata 白名单。按网络接收上限限制读取，再对接受的标准值深冻结；返回后修改源 DTO 不得改变结果。禁止以下载后裁剪宣称网络内存有界。
4. 在融合前保留来源 ID、原分值、文档/片段与观测信息，再复用既有融合算法。相同文档 ID 的不同来源观测不可仅因融合去重而从审计材料消失；检索分值不成为业务评分。
5. 对每路分别返回成功、空、拒绝、超时、失败或取消，拒绝迟到结果；不因存在少量命中就抹去其他路失败。整个业务任务是否完成由消费方的必需来源规则判断。

RAG 的接口定义截止、取消和计量所需的中性能力；Agent 侧适配到同一账本，不在 RAG 内再建立一套 Agent 预算。来源执行资源必须有界；若工具已占用外层来源线程，不能把内层 RAG 子请求排入同一满载池再同步等待。执行资源及关闭责任在装配时明确，不能仅靠超时掩盖线程饥饿。

旧实现没有受控能力时，新接口应明确拒绝，而不是默认委托 `query` 并假称已支持范围或取消。测试须同时证明旧构造器/普通调用保持兼容，以及新入口不进入旧的无范围 fallback；不因修复 Agent 路径无意改变普通问答的降级策略。

本次正式实现使用 `RagSourceBinding` 固定能力/权重/timeout/网络上限及 metadata 白名单，`RagResultLimits` 限制来源和整体 JSON 字节。`RetrievalTrace.returnedCount=-1` 表示来源返回数未知，`retainedCount` 单独表示保留数；`dispatched` 表示真实远端尝试已登记。融合失败保留逐路材料，并通过 `fusionErrorCode` 表达，不转换成全源 EMPTY。

`AgentRagExecutionContexts.create` 位于 ai-spring，适配当前 ToolPermit 与有界 RAG 池，不自行创建或关闭应用资源。正式入口、值边界和真实 SDK 消费已有 [72 项增量验收](../verification/agent-runtime/2026-09-06-formal-controlled-rag.md)；来源过滤、权限和应用配置仍是 NB-06/SIA-04 的剩余交付条件。

失败组合以笛卡尔积验收：三个启用来源各取 11 种结局（OK、EMPTY、SCOPE_REJECTED、SOURCE_FAILURE、TIMED_OUT、CANCELLED、UNMETERED、INVALID_RESULT、RESULT_LIMIT、RESPONSE_LIMIT、RESOURCE_REJECTED）共 1,331 种组合，每种组合逐路核对状态、错误码、attempts、dispatched、returnedCount/retainedCount，远端尝试数与资源提交数只来自合格来源，融合引用恰为成功路命中，存在失败路时结果不可读作空成功；六种必需范围变体（EQ/IN × STRING/BOOLEAN/NUMBER 及复合）× 六种来源声明关系（完全一致、超集、操作符不同、值类型不同、键不同、部分声明）验证只有完全覆盖或超集才分发，值按原始类型传给来源。见 [N4 验收](../verification/agent-runtime/2026-09-07-controlled-rag-failure-matrix.md)。

### 8.2 MCP Client

真实客户端位于 ai-spring，通过 AgentToolSource 接入相同执行器。只连接显式配置且获准的服务；目录发现不能自动暴露工具；固定远端 schema/映射版本。纯文本结果由已登记映射器解释，不能直接成为事实。

连接、断线、目录变更、错误和关闭均有契约测试。首版不声明 sampling/elicitation/roots，不注册反向自动回调；不支持的请求明确拒绝。反向请求策略固定在 `io.nebula.ai.spring.mcp.McpReverseRequestPolicy`：初始化握手声明的 `ClientCapabilities` 全部为空，`sampling/createMessage`、`elicitation/create`、`roots/list` 一律回 `METHOD_NOT_FOUND` 与 `MCP_REVERSE_REQUEST_UNSUPPORTED`，只回显请求 id，不回显参数；协议保活 `ping` 不属于反向请求。真实客户端（NB-07）装配时必须以该策略的能力声明初始化，不得另行注册回调。令牌由应用凭证提供者解析，禁止进入参数/事件/普通日志。

本地真实测试 Server 验收属于框架交付；生产 Vocoor MCP 仍须单独通过 G-MCP-AUTH。SIA 的 RPC/REST 接入不依赖生产 MCP 开通。

真实实现位于 `io.nebula.ai.spring.mcp`：`SpringAIMcpClientService` 只连接应用显式登记且 `approved=true` 的服务器，连接时按 `McpServerRegistration` 一次冻结目录（`McpDirectorySnapshot`），远端多出的工具不暴露、登记但 schema 不一致的工具不暴露，运行期远端目录变化不改写本次快照；`McpAgentToolSource` 把冻结目录接到既有 `ToolExecutor`，远端尝试计入同一 `ToolPermit`，与本地工具共用执行器、预算与取消语义。未获准服务器、未登记工具、超出声明范围与已关闭客户端一律显式拒绝且零远端请求；远端失败按稳定错误码抛出，不转成空成功。首版不登记资源解释器，`listResources`/`readResource` 直接拒绝。

装配在 `AIAutoConfiguration`：开关沿用 `nebula.ai.mcp.client.enabled`（默认 false），开启后仍要求应用提供唯一一个 `McpServerRegistration` Bean，凭证由可选的 `McpCredentialProvider` 解析；服务器地址不再从配置文件读取，`nebula.ai.mcp.client.server-url` 若被设置即启动失败。类路径缺少 MCP SDK 时该 Bean 不装配、上下文照常启动；出现多个 `McpClientService` 实现时启动失败。上下文关闭释放框架自建客户端，外部注入的客户端由注入方负责。依赖只取 `org.springframework.ai:spring-ai-mcp`（optional），不引入 `spring-ai-starter-mcp-client-*`，避免自动配置把远端工具直接注册成可调用的 ToolCallback。

## 9. 自动配置与可观测性

`nebula.ai.agent.enabled=false` 为默认值。明确启用时必须同时具备唯一驱动、任务策略注册、模型入口、Schema、受信持久 store 和资源配置；缺失或歧义启动失败，不自动退回内存存储。中性示例可显式选择内存 store，不能成为生产缺省。

AgentProperties 只管理通用资源及硬边界；卡预算与来源档案由 SIA 传入。框架开关不是线上旧/新逻辑切换开关。容器关闭释放框架创建的队列/池/客户端，外部注入资源的所有权明确标记。

Micrometer 记录 run/model/tool/commit 的耗时和状态、已知/估算 Token、预算拒绝、队列拥塞、来源失败和 expired_unfinalized。标签只用有限枚举和绑定类别；runId、企业 ID、原文、凭证不作为指标标签或自动外发追踪。

实现落在 [MicrometerAgentMetrics](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/metrics/MicrometerAgentMetrics.java)：每个标签值按冻结白名单取值，未列入的一律记为 `other`，因此外部字符串（运行标识、企业名、模型返回的错误文本）无法扩散成新时间序列。指标名如下。

| 指标 | 类型 | 标签 |
|---|---|---|
| nebula.agent.run.duration | Timer | status、reused |
| nebula.agent.model.duration | Timer | purpose、basis |
| nebula.agent.model.tokens | Counter | purpose、basis、estimated |
| nebula.agent.tool.duration | Timer | status、code、dispatched |
| nebula.agent.source.failures | Counter | status |
| nebula.agent.commit.duration | Timer | outcome |
| nebula.agent.budget.rejections | Counter | stage、code |
| nebula.agent.pool.rejections | Counter | pool |
| nebula.agent.pool.active / queued | Gauge | pool |
| nebula.agent.ledger.failures | Counter | operation |
| nebula.agent.recovery.duration | Timer | outcome |
| nebula.agent.recovery.expired_unfinalized | Counter | outcome |

### 9.1 配置交接与启动检查

下表定义配置责任。NB-08 的资源属性已在 [AgentProperties](../../autoconfigure/nebula-autoconfigure/src/main/java/io/nebula/autoconfigure/ai/AgentProperties.java) 实现；模型档案、身份、来源权限和业务持久化仍由应用提供，不能用资源配置代替。

| 配置项 | 提供方 | 验证与失败处理 |
|---|---|---|
| 驱动、任务解析器、模型和持久端口 | 应用显式装配，框架检查 | 明确启用却缺少或出现歧义时启动失败；不补测试替身 |
| 模型/来源并发、队列、事件容量及关闭超时 | 框架配置，应用按部署容量赋值 | 正值和上界校验；应用限制不得被适配器放宽 |
| 时间、Token、调用次数和修复预算 | 应用提供版本化档案 | 缺安全模型上界时拒绝该档案准入，不用无限值代替 |
| 工具范围、凭证和来源映射 | 应用提供，框架执行检查 | 缺必要 scope 不分发；凭证不写快照、普通日志或模型消息 |
| Schema、目录、策略和投影版本 | 各自定义方 | 启动校验当前组合；历史版本缺失只阻塞对应读取/恢复，不猜测兼容 |
| 可选 RAG / MCP | 独立绑定 | 未启用不连接；启用却缺类或缺受信绑定时报配置错误，不静默换源 |

NB-08 测试须证明「默认关闭无副作用、启用缺依赖失败、正确装配只有一个 Runtime、关闭释放自建资源」四种情况；指标另按「关闭、启用、缺 Micrometer 类、缺 MeterRegistry Bean、多实现、关闭资源」六类验证。生产日志与指标不自动保存完整提示词或来源正文；如需原文审计，由业务另行配置访问、脱敏与保留策略。

资源键统一位于 `nebula.ai.agent`；以下默认值是进程资源默认值，不是生产任务预算：

| 后缀 | 默认值 | 校验与作用 |
|---|---|---|
| enabled | false | 只接受 true/false；yes/on/1 明确拒绝，防止绑定开启但条件装配未开启 |
| model-pool.concurrency / queue-capacity | 1 / 16 | 模型池并发 1–256，队列 0–65,536；0 为不排队 |
| source-pool.concurrency / queue-capacity | 4 / 16 | 外层来源及存储的有界执行资源，同上限 |
| rag-pool.enabled | false | 只配置独立 RAG 资源，不注册普通 RagPipeline 或连接来源 |
| rag-pool.concurrency / queue-capacity | 4 / 16 | 启用后校验同上限，不能与外层来源池或模型池共用对象 |
| events.capacity / drain-timeout | 128 / 100ms | 容量 1–1,024；退出等待 0–5 秒，不能无限等待事件消费者 |

资源 Bean 名和八个必需应用端口见 [模块接入说明](../../infrastructure/ai/nebula-ai-agent/README.md)。容器关闭和启动失败释放自建池；已关闭的外部池、端口歧义与错误资源共用拒绝启动。

§9 指标已实现：中性端口 `AgentMetrics` 由执行路径调用，缺省装配 `NoopAgentMetrics`；类路径存在 Micrometer 且应用已注册 `MeterRegistry` 时自动换成 `MicrometerAgentMetrics`（`nebula.ai.agent.*` 指标名，池水位表随上下文关闭注销）。不额外提供指标开关，也不自建注册表；`AgentAutoConfiguration` 必须排在 Boot 的 `CompositeMeterRegistryAutoConfiguration` 之后求值，否则条件过早判定会静默退化为 Noop。

### 9.2 应用接入的装配顺序

装配按实际依赖建立，不以一个包含全部端口的聚合 Bean 作为每个组件的前置。正式 [AgentRuntimeConfiguration](../../autoconfigure/nebula-autoconfigure/src/main/java/io/nebula/autoconfigure/ai/AgentRuntimeConfiguration.java) 按下表组织；应用真实端口和生产配置仍需由消费方验证。

| 顺序 | 装配内容 | 依赖与责任 |
|---|---|---|
| 1 | 属性、公共 Schema 与可选依赖检查 | 默认关闭不创建执行资源；显式启用却缺少所需类或配置时失败 |
| 2 | 模型、来源及可选的独立 RAG 有界资源池 | 只依赖资源配置，不依赖任务解析器、模型执行器或 Runtime |
| 3 | AgentModelExecutor | 依赖应用 Gateway、ModelInputMeter、模型池和 AgentAttemptLedger，不依赖任务注册器 |
| 4 | 应用工具绑定、业务 Schema 和 AgentTaskResolver | 需要子模型的工具可依赖同一个模型执行器；需要 RAG 的工具使用独立资源，不反向依赖 Runtime |
| 5 | SpringAiAgentRuntime | 注入任务解析器、模型执行器、受信 store、来源池和事件端口；不自行发现另一套执行循环 |
| 6 | DefaultAgentRunRecovery 与最终装配检查 | 恢复只注入存储、原版本策略、事件和有界资源；检查必需端口唯一且资源角色无错误共用 |

应用还需提供 AgentRecoveryStore、AgentRecoveryPolicyResolver、AgentEventSink 和 AgentAttemptLedger；框架不根据普通 store 猜测恢复权限，也不把日志输出当作持久事件。单例组件只持有不可变配置与线程安全依赖；每次 run 的上下文、预算、阶段、工具目录快照和取消注册单独创建。

禁止形成 `TaskResolver → 工具 → AgentModelExecutor → TaskResolver` 的依赖环。验收须包含「任务解析器间接依赖模型执行器」的真实装配，不能只用互不相关的空替身证明应用可启动。

资源所有权随装配记录：框架创建的资源由容器关闭；应用共享资源由应用管理，不因一个 run 结束而销毁。嵌套 RAG 请求不能排入正在同步等待它的外层来源池。MCP 客户端单独声明所有者，连接配置不等于授权或任务受理；关闭时未确认的远端执行仍保留未知结果，不声明远端已取消。

## 10. 既有成果的迁移去向

下表列出旧探针到正式模块的迁移安排；当前已有的部分基础类见 §1.2，不能把整行目标标成完成。同一逻辑只维护一份；正式迁移后测试直接依赖正式类，不继续维护两份源码镜像。

| 现有位置（均在 tools 下） | 目标 | 必须补的生产条件 |
|---|---|---|
| RunProtocol/ExecutionProtocol 及 Schemas | agent/model、schema、公共资源 | API 命名与字段冻结、源码兼容、完整原版本读取 |
| SchemaRegistration | agent/schema | 配置边界、错误分类、拒绝规则的稳定版本 |
| ToolCatalogSnapshot | agent/tool | 启动注册和执行时身份复验、去重语义 |
| ExecutionBudget | agent/budget | 实际模型上界、尝试持久记录边界、资源所有权 |
| ContextProjection | agent/context | 成对历史、真实请求计量器，不保留测试字节计量默认值 |
| RunRecovery/RecoveryProtocol | agent/recovery | 受信 store、原版本策略加载，无模型依赖 |
| RunEventChannel | agent/event | 业务 SSE 适配、有界队列、真实断线测试 |
| AdvisorExtension/BudgetedSdk/ModelPortBridge 探针 | ai-spring/agent 的实现与测试 | 拆除内嵌模拟存储/工具，单一装配 |
| ControlledRagProbe | ai-rag 的受控取证能力 | 真实后端能力、网络响应上限、深冻结 |
| SIA 的规则、Hy3、报告和 JDBC 探针 | 不迁入 Nebula | 由 SIA 配套文档负责 |

## 11. 工作包与结束标准

这些工作包覆盖整个模块，不把示例通过当作最终交付。按已确认的实施顺序推进，只暂停依赖未决定契约或未验证事实的部分。

| ID | 输入依赖 | 具体产出 | 当步验收 / 原门禁 |
|---|---|---|---|
| NB-01 | 契约与实施路径评审 | POM、公共值类型、Schema、端口、版本说明 | 序列化/非法输入/架构无业务依赖；R01/R07/G-SCHEMA |
| NB-02 | NB-01 | 目录、许可、执行器、双载荷、去重协议 | 越权零调用、同名/变版/并发/分页/字节；R02/R04 |
| NB-03 | NB-01 | 统一预算、上下文和取消 | 全部尝试计量、拒绝先于发送、迟到丢弃；R05 |
| NB-04 | NB-02/03 | A 驱动和 Gateway 桥接 | 多轮、无工具终稿、拒绝修复、无模型收尾；R02/R03/R05 |
| NB-05 | NB-01/03/04 | 版本提交、恢复和事件 | CAS/确认丢失/真实进程中断/重连；R06 |
| NB-06 | 受控 RAG 契约 | RAG 新入口与兼容适配 | 全部启用来源/变体/失败与范围；G-RAG-SCOPE |
| NB-07 | NB-01/02 | 真实可选 MCP Client | 测试 Server 发现/调用/拒绝/关闭；不替代生产授权 |
| NB-08 | NB-04/05，可选 NB-06/07 | 自动配置和资源生命周期 | 关闭/启用/缺类/缺 Bean/多个实现/关闭资源 |
| NB-09 | NB-01–08 | 中性示例、接入指南、受影响构建和不可变制品 | R01–R09 汇总；SIA 消费契约兼容；不宣称业务已上线 |

每项只追加对应变更的验证；已有无变化且可追溯证据可引用，正式模块迁移后必须重跑直接受影响测试。遇到新缺口先说明其阻塞的工作包，不把所有未来验收重新前置为独立工程。

以下是正式模块的验证入口，不是执行记录；示例模块须在完成后再运行对应命令。实际命令、源码版本和结果写入验证记录：

```bash
mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring -am test
mvn -pl infrastructure/ai/nebula-ai-rag,autoconfigure/nebula-autoconfigure -am test
mvn -pl examples/agent-example -am verify
```

发布前按实际改动缩定完整受影响 reactor，执行项目要求的构建/测试；不是重跑全仓无关模块。源码提交、制品发布、SIA 部署和生产验收分别记录。

### 11.1 框架交付包

框架交接不能只提供本分册或一个可运行示例。NB-01–09 最终交付以下文件与证据，SIA 按公共接口消费，不复制框架实现：

1. **契约包**：公共 Java 类型、版本化 Schema、合法与拒绝样例、兼容说明。NB-D02/03 的字段决定须反映在同一份契约和双方消费测试中，不能只写在评审意见里。
2. **正式实现与测试**：Agent、Spring AI 适配、受控 RAG、可选 MCP、自动配置及中性示例。测试直接引用正式类；已有且未变化的验证记录可以引用，未完成项不得以探针通过替代。
3. **接入说明**：八类应用端口、资源与关闭责任、配置示例、错误处理、预算与模型计量要求、已知限制。SIA 的数据库、六卡、认证含义和报告模板不进入此包。
4. **发布清单**：不可变依赖坐标与摘要、源码版本、公共协议版本、R01–R09 证据索引及未支持能力。生成本地包不等于已发布，发布框架也不等于 SIA 已上线。

单个工作包只有在正式产出存在、对应必需测试通过、消费者契约无未处理差异时才可标记完成。缺少某项时记录准确缺口及受阻消费者，不重新建立独立验证系统，也不缩减完整交付目标。

## 12. 待决项与交接清单

| ID | 尚未完成的决定或证据 | 建议处理 / 阻塞范围 |
|---|---|---|
| NB-D01 | 已确认 A 为唯一实现方向及 F0 验证迁入正式模块；完整 R01–R09 未通过 | 不阻塞正式迁移，不再扩建对照系统；全部验收仍为最终启用和发布前置条件 |
| NB-D02 | 已冻结（2026-09-07）：SCOPE_REJECTED 为独立工具状态，三层共用八状态表；三参数 begin、公共事件、TaskUpdate 已核对 | 决定与样例见 [公共契约冻结记录](../verification/agent-runtime/2026-09-07-public-contract-freeze.md)；实验性 API 版本随 NB-D06 发布坐标一起处理 |
| NB-D03 | 已冻结（2026-09-07）：SourceTrace 可选字段 `reusedFromInvocationId` 及不变量，来源自报复用被拒 | 去重命中执行归 NB-02；字段说明见 5.1 与同一冻结记录 |
| NB-D04 | 实际模型 Token 上界、崩溃窗口尝试账本 | NB-03 与 SIA 模型/持久适配联合决定；缺证据阻塞对应生产档案 |
| NB-D05 | RAG 真实来源能力及 MCP 反向请求拒绝 | 分别阻塞对应绑定；不得用替身声明通过 |
| NB-D06 | 不可变发布坐标、N/N-1 可读协议 | NB-09 与 SIA 发布清单共同冻结；不擅自改全仓版本或发版 |

### 12.1 未决项的处理顺序

不把所有未决项统称为「F0 未完成」并阻塞整个项目。按依赖处理，已经确认的 A 方向不重新选型。

| 类型 | 对应项 | 本分册要求的具体产出 | 阻塞边界 |
|---|---|---|---|
| 公共协议决定 | NB-D02/03 | 唯一字段及状态表、原版本 Schema、合法与拒绝样例、SIA 消费测试；拟议字段与已冻结字段分开 | 阻塞依赖这些字段的兼容交接与去重启用，不阻塞确定性业务规则和原快照保存 |
| 运行安全证据 | NB-D04/05 | 模型档案上界、尝试记录语义、逐来源能力与失败记录 | 阻塞对应模型或来源的准入；不得用假计量器、假过滤能力补齐生产配置 |
| 发布与兼容证据 | NB-D06 | 不可变坐标、构建摘要、受影响测试、N/N-1 读取及拒绝行为 | 阻塞制品发布和生产启用，不阻塞正式模块中的受影响测试 |

每项记录决定、责任仓库、受影响消费者和验证结果。发现实际 API 与设计不同，先明确差异及影响，再统一定义；不能由适配器静默容错掩盖。需要改变业务规则或已确认的切换方式时，仅暂停相关部分并请求确认，不重复申请已批准的同范围工作。

交给 SIA 的最小接口包包含：公共 Schema、值类型、单一 Runtime、策略/模型/store 端口、工具目录与许可、错误码、事件/恢复协议、预算档案要求、正式测试制品及构建摘要。SIA 不需要掌握 Advisor 的内部实现。

文档与正式实现记录分开：最新装配证据见 [启动装配验收](../verification/agent-runtime/2026-09-06-formal-auto-configuration.md)，取证入口见 [正式受控 RAG 验收](../verification/agent-runtime/2026-09-06-formal-controlled-rag.md)；恢复、容量及 Runtime 的实现过程分别见 [恢复与容量验收](../verification/agent-runtime/2026-09-06-formal-recovery-capacity.md)、[Runtime 增量验收](../verification/agent-runtime/2026-09-06-formal-sdk-runtime.md)。完整完成情况仍须逐项核对 NB-01–09；既有 [执行器与事件增量记录](../verification/agent-runtime/2026-09-06-formal-tool-executor-events.md) 只证明其当时版本。没有用本地脚本化适配器验证替代 SIA、真实来源、数据库或发布验收。
