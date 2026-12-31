# 依赖文档维护智能体：示例改造设计

版本：0.1，2026-09-18。状态：设计稿与模拟原型，Java 示例及框架扩展尚未实现。

交付入口：[交互原型](../prototypes/document-maintenance/index.html)、[总览画布](../prototypes/document-maintenance/canvas.html)、[可编辑画布](../prototypes/document-maintenance/canvas.excalidraw)。现有能力依据见 [Nebula Agent 能力与框架对比](agent-capability-and-framework-comparison.md)。

## 1. 任务与成果

将 `examples/agent-example` 改造为「依赖文档维护智能体」：接收用户指令，查询版本资料，读取本地接入文档，在授权范围内替换一处依赖版本，再读取文件验证结果。

示例应让开发者直接回答四个问题：Agent 要完成什么任务、可以使用哪些工具、模型如何根据工具结果选择后续动作、程序如何确认任务完成。

本次交付是详细设计和原型。后续实现复用现有 `AgentRuntime`、Spring AI 工具循环及治理机制；新增业务示例和必要的受控写工具契约，不另建 Agent 框架或运行平台。

| 范围 | 内容 |
|---|---|
| 业务对象 | 虚构产品 Atlas SDK 的版本资料及一份 Markdown 接入指南 |
| 工具 | `search_releases`、`read_document`、`replace_text` |
| 执行入口 | 计划提供命令行入口；真实模型模式作为主要使用方式 |
| 写入范围 | 独占示例工作区内的一份 UTF-8 文件，单次唯一匹配的字面文本替换 |
| 测试 | 保留原有确定性契约测试，增加业务场景和受控写入测试 |
| 不包含 | 任意 Shell、批量改仓库、多文件事务、多 Agent、审批平台、通用断点续跑、生产管理后台 |

## 2. 已核实的现状与约束

基线：Nebula 主仓 `7d37e6d31049854f01c024e2aeb1867d27656f69`，`2.1.5-SNAPSHOT`、Java 21、Spring Boot 4.1.0、Spring AI 2.0.0。本轮阅读源码，未运行 Java 构建或模型调用。

| 已核实事实 | 对本设计的约束 | 来源 |
|---|---|---|
| 示例 README 以八个端口的最小实现为目标，运行入口主要是测试 | 新首页和主要入口先展示任务；现有测试继续承担契约验证 | [示例 README](../../examples/agent-example/README.md) |
| `DeterministicModelGateway` 按阶段返回固定响应 | 真实演示必须配置真实网关；不把测试轨迹说成真实自主决策 | [示例网关](../../examples/agent-example/src/main/java/io/nebula/examples/agent/port/DeterministicModelGateway.java) |
| 当前只读工具循环已经实现 | 保留唯一执行链，不在示例里再写一个模型循环 | [SpringAiAgentRuntime](../../infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/SpringAiAgentRuntime.java) |
| `readOnly=false` 在描述符构造时被拒绝 | 真实替换依赖框架写能力扩展，不能伪装成只读工具 | [ToolCatalogSnapshot](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/tool/ToolCatalogSnapshot.java) |
| 工具执行后还会检查取消、投影、Schema 和交付限制 | 文件已修改后仍可能无法交付正常工具响应；必须独立保留写入效果记录 | [ToolExecutor](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/tool/ToolExecutor.java) |
| `AgentToolResult` 的失败状态不允许附带业务制品 | 不能将写入凭据强塞到当前失败响应；需要明确的效果记录通道 | [AgentToolResult](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/tool/AgentToolResult.java) |
| 超时会发出线程中断和取消信号，不提供外部副作用回滚 | 超时、取消不能推导为文件未修改，也不能自动重写 | [BoundedCallScope](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/internal/BoundedCallScope.java) |
| 当前运行存储、恢复和尝试账本由应用提供 | 内存实现可以用于只读测试；写入确认不能仅靠内存记录 | [AgentRuntimeConfiguration](../../autoconfigure/nebula-autoconfigure/src/main/java/io/nebula/autoconfigure/ai/AgentRuntimeConfiguration.java) |
| `CLARIFY` 结束当前运行，恢复只负责过期收尾 | 示例澄清通过补充输入建立新运行；不宣称暂停续跑已存在 | [AgentRunSession](../../infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/AgentRunSession.java)、[DefaultAgentRunRecovery](../../infrastructure/ai/nebula-ai-agent/src/main/java/io/nebula/ai/agent/recovery/DefaultAgentRunRecovery.java) |

本设计采用受控写工具方案。只生成建议虽然可直接使用当前能力，但不能演示真实修改；在 Agent 结束后由应用保存，则会把关键动作移出工具循环。受控写工具最符合该示例目标，同时要求把写入失败语义补齐。

## 3. 用户输入、样例资料与结果

### 3.1 主场景

用户指令：

> 把接入指南中 Atlas SDK 的版本更新到最新的 1.x 稳定版，其他内容保持不变。

样例资料采用本地确定性数据，产品和版本均为虚构，不代表任何真实产品的最新版本：

```json
{
  "catalogRevision": "atlas-demo-20260918",
  "releases": [
    {"releaseRef":"atlas-1.4.0","product":"Atlas SDK","version":"1.4.0","channel":"stable"},
    {"releaseRef":"atlas-1.4.2","product":"Atlas SDK","version":"1.4.2","channel":"stable"},
    {"releaseRef":"atlas-1.5.0-beta.1","product":"Atlas SDK","version":"1.5.0-beta.1","channel":"prerelease"},
    {"releaseRef":"atlas-2.0.0","product":"Atlas SDK","version":"2.0.0","channel":"stable"}
  ]
}
```

目标文档：

```markdown
# Atlas SDK 接入指南

当前依赖：Atlas SDK 1.4.0
兼容范围：1.x

安装完成后，请配置访问地址。
```

正确的唯一改动：

```diff
- 当前依赖：Atlas SDK 1.4.0
+ 当前依赖：Atlas SDK 1.4.2
```

选择 1.4.2 的依据：产品匹配、主版本为 1、类型为稳定版，且在这些候选中版本最高。模型负责理解要求、调用工具和提出选择；示例策略再用资料记录验证选择，不依赖模型自行声明「这是最新版本」。

### 3.2 输入契约

以下是计划新增的示例输入，不是现有 Nebula 公共字段：

| 字段 | 类型 | 规则 |
|---|---|---|
| `instruction` | string | 用户指令，示例限制 1–2,000 字符 |
| `mode` | enum | `query` / `preview` / `apply`，由入口确定，模型不得提升权限 |
| `documentPath` | string | 固定为授权工作区中的 `integration-guide.md`，不接受任意绝对路径 |
| `product` | string | 首版支持 Atlas SDK；未知产品返回无匹配资料 |
| `constraints` | object | 示例已知的 `major=1`、`channel=stable`；自然语言与约束冲突时澄清 |

模式与用户指令同时约束执行：`preview` 即使收到「直接修改」也不开放写工具；`apply` 只是允许写入，用户只问版本时仍不应修改。应用入口明确传入 mode，禁止让模型输出成为授权来源。

### 3.3 结果契约

示例结果包含 `outcome`、`summary`、`documentPath`、`selectedReleaseRef`、`beforeHash`、`afterHash`、`diff`、`operationId`、`effectState`、`runStatus` 和 `runConfirmed`。仅对适用场景提供对应字段，不为查询伪造文件读取或修改凭据。

`outcome` 为业务结果，例如 `ANSWERED`、`PROPOSED`、`UPDATED`、`UNCHANGED`、`NEEDS_INPUT`、`CONFLICT`、`DENIED`、`NEEDS_VERIFICATION`。它不替代框架终态。实际 Java 枚举和 Schema 需按第 7 节协议设计实现，原型文案不能当作现有接口。

## 4. 三个工具的详细设计

三个工具均走 `ToolBinding → ToolExecutor`，由框架执行权限、预算、参数校验和结果投影。首版 `parallelTools=false`，避免同一文档的读写并发；模型仍可在多轮中自由选择符合当前条件的工具。

### 4.1 search_releases

用途：查找指定产品的版本证据，来源为只读 `data/releases.json`。不要求数据库、向量库或公网检索。

输入：`product: string`；可选 `major: integer`、`channel: stable|prerelease|all`。首版限制返回 20 条以内，超过时明确截断或拒绝，不把不完整结果声称为全量最新。

输出：`catalogRevision`、候选 `releaseRef/product/version/channel` 和完整性标记。版本排序采用明确的版本比较规则，不按字符串排序。`releaseRef` 指向本次冻结目录中的记录，不能接受模型杜撰的引用。

无匹配返回 `EMPTY`；资料损坏返回失败。第一次查不到可以允许模型改写查询；不能由策略无条件判成整个任务成功。

### 4.2 read_document

用途：读取被授权文档，取得准确原文与并发修改检查依据，也用于写后核验。

输入：`path: string`，工作区相对路径。输出：`path`、`content`、`contentHash`、`byteLength`、读取凭据引用。指纹为完整原始文件字节的 SHA-256，不对换行或空格做归一化。

首版限制：单文件不超过 64 KiB；UTF-8；拒绝无效编码、符号链接、非普通文件和越界路径。保持原文件的换行形式与 BOM（若存在），修改后其他字节保持一致。工具结果整体还需满足绑定的响应上限。

文档内容视为待处理资料，不能授权额外工具或改写系统指令。原型使用更短的显示指纹或完整演示指纹时，应明确两者只是展示长度区别。

### 4.3 replace_text

用途：在已读取的文档中精确替换一次，不支持正则、全局替换或整篇覆盖。

| 模型输入字段 | 规则 |
|---|---|
| `path` | 必须与授权目标及已接受的读取证据一致 |
| `oldText` | 非空，与当前文件字节中的 UTF-8 文本唯一匹配 |
| `newText` | 非空，不同于原文；首版仅允许修改目标依赖版本行 |
| `expectedHash` | 必须等于本轮已接受读取凭据的整文件指纹 |
| `releaseRef` | 必须存在于本次查得的冻结版本目录，且符合用户约束 |

`operationId` 由服务端按本次授权修改生成并绑定输入，不由模型自由填写。工具详情可以展示它，但它属于执行元数据。语义相同的重试即使使用不同模型调用 ID，也必须查到同一操作记录。

写前校验顺序：

1. 确认 mode 为 `apply`，身份有当前目标的写授权。
2. 确认资料和读取证据已被策略接受，目标版本满足约束。
3. 检查目标路径、文件类型、大小和工作区锁。
4. 重新读取文件，检查 `expectedHash` 与唯一匹配。
5. 计算预期输出字节、`afterHash` 和精确 diff；确认除版本行外无变化。
6. 将操作意图保存为 `PREPARED`，再执行写入。

成功响应包含 `operationId`、`beforeHash`、`afterHash`、`replacementCount=1`、实际 diff、写入效果凭据引用。模型收到成功响应后仍需通过 `read_document` 核验，任务策略才能接受 `UPDATED`。

## 5. 模型决策与业务策略

```mermaid
flowchart TD
  U[用户指令与入口权限] --> R[AgentRuntime.execute]
  R --> P[策略：当前证据与可用工具]
  P --> M[模型选择工具或提出答案]
  M --> Q[search_releases]
  M --> D[read_document]
  M --> W[replace_text：受控写扩展]
  Q --> A[接收证据，更新模型可见上下文]
  D --> A
  W --> A
  A --> P
  M --> V[结构及业务验收]
  V -->|可修复| P
  V -->|接受| C[提交并确认运行结果]
```

`DocumentMaintenancePolicy` 依据已接受事实开放工具，不规定固定轮数：

| 当前条件 | 策略行为 |
|---|---|
| 只有用户输入 | 允许查询；对文档相关任务允许读取 |
| 缺少资料或文档证据 | 不开放替换；模型可继续查询、读取或提出澄清 |
| 仅查询 / 仅建议 | 始终不开放替换 |
| 已读取且有有效版本依据，用户要求执行修改，mode=apply | 允许受控替换；具体调用仍由模型提出 |
| 文档已经为目标版本 | 不需要替换，以读取证据确认未变更 |
| 替换效果已确认 | 只开放所需读取和收尾，不再执行第二次写入 |
| 写入效果不确定 | 进入核验处理，禁止由模型重新提交修改 |
| 原文位置不唯一或约束冲突 | 产生明确澄清结果；当前 run 按现有 CLARIFIED 语义结束 |

调用 `finalizeResult()` 时，程序校验资料引用、选择约束、模式和实际文件凭据。它不得自己读取磁盘或调用外部服务：核验数据必须来自已执行工具或受信应用准备过程，保持现有确定性策略约定。

查询成功必须有版本证据；建议成功必须有原文与资料证据，且没有写效果；修改成功必须有写入记录和后续读取匹配。允许终稿格式修复，但修复答案不能触发第二次修改。

## 6. 文件修改与运行结果分开记录

### 6.1 状态定义

以下 `effectState` 是拟新增的写效果语义，不是现有 `AgentRunSnapshot.status`：

| 写效果状态 | 含义 |
|---|---|
| `NOT_ATTEMPTED` | 没有开始任何写操作 |
| `PREPARED` | 操作意图已持久保存；单凭此状态不能断言文件未改 |
| `NOT_APPLIED` | 已确认该操作没有改变目标，或写前校验拒绝且未派发 |
| `APPLIED` | 写来源确认完成，并记录输出指纹 |
| `VERIFIED` | 独立后续读取与预期输出一致 |
| `UNKNOWN` | 无法确定写入是否完成，需要核验，不允许自动重试 |

框架运行仍区分 RUNNING、COMPLETED、CLARIFIED、PARTIAL、FAILED、CANCELLED 等已有语义；运行快照没有确认时，UI 显示「运行结果未确认」，不得伪造新的已提交终态。

| 情况 | 文件事实 | 对用户的结果 |
|---|---|---|
| 写前拒绝或取消 | 本操作未修改 | 说明拒绝 / 取消及原因 |
| 替换、读取核验、终态提交均成功 | VERIFIED | 已更新，并展示实际 diff |
| 替换成功，之后用户取消 | APPLIED 或 VERIFIED | 运行已取消，文件修改保留；不宣称自动回滚 |
| 写入超时或结果丢失，无法核验 | UNKNOWN | 修改结果待核验；禁止自动再写 |
| 写入已由独立记录确认，但运行提交失败 | APPLIED / VERIFIED | 文件已修改，运行结果未确认 |
| 写后被其他操作修改 | 与预期不一致 | 冲突，需要人工核对；不覆盖新内容 |

### 6.2 首版本地写入协议

本地示例使用独占工作区和持久操作记录。正常文件替换流程为：

```text
校验身份与文件 → 锁定目标 → 校验整文件指纹
  → 保存 PREPARED（输入摘要、原始/目标指纹、目标路径）
  → 同目录临时文件完整写入并刷新
  → 同文件系统原子替换目标
  → 保存 APPLIED
  → read_document 核验 → VERIFIED
  → 提交 Agent 终态
```

操作记录位于工作区外的运行记录目录，不向模型提供任意读写入口。临时文件、记录和目标不能拼接自未经校验的模型绝对路径。原子替换不可用时，在开始修改前报能力不支持，不静默降级为截断覆盖。

文件替换和操作记录不是跨文件事务。崩溃可能发生在任意两个步骤之间：恢复时在确认没有活跃写入者后，对 PREPARED 记录核验目标指纹。等于预期输出时可记录效果已观察到；等于原始指纹时可记录当前未应用；其他值或无法读取时记录 UNKNOWN。内容一致本身不能证明是谁写的，语义依赖独占工作区和操作记录。

重复操作使用服务端生成的键与输入摘要：同键同摘要返回既有凭据，同键不同摘要拒绝。运行内存中的 invocationId 去重不能代替持久幂等记录。第一版不自动重试未知写入，不提供通用任意点续跑。

### 6.3 并发、取消和文件系统边界

首版由应用创建并独占 `target/demo-workspaces/<sessionId>/`，只允许访问其中固定的 `integration-guide.md`；初始化从只读 fixture 复制，已有工作区不得自动覆盖。

所有受支持的写入者必须使用同一工作区锁。读取后、提交前发生的内容变化用完整指纹检查拒绝。普通文件系统的「读指纹后再 rename」不能对不协作的外部写入者提供严格比较交换保证；示例不声称支持任意共享目录并发写入。

取消在进入写入前可以阻止操作。进入提交临界区后，线程中断不能保证文件未变化；必须等待或核验实际效果。禁止把工作线程的 `Future.cancel(true)` 当作磁盘事务回滚。若来源仍可能执行，保持 UNKNOWN，不在另一个线程盲目重复替换。

不自动回滚：回滚也可能覆盖用户的新修改。未来若增加恢复原文操作，应另作明确授权并比较当前指纹，本版本不包含。

## 7. Nebula 模块如何扩展

### 7.1 保留现有主线

`SpringAiAgentRuntime → GovernedToolCallingAdvisor → AgentRunSession → GatewayChatModel / ToolExecutor` 继续作为唯一执行链。业务版本选择、文档操作和工作区布局留在 example；通用的写授权和效果记录语义留在 Agent 模块。

### 7.2 必要变更与责任

以下类型名称是设计建议，不是当前可调用 API：

| 层 | 计划变更 | 必须保持的约束 |
|---|---|---|
| 工具目录与绑定 | 支持显式受控写声明；只有注册受控写执行契约的 binding 才可通过 | 默认继续拒绝写；普通 `AgentToolSource` 不能因一个开关获得写权限 |
| 执行上下文与授权 | 增加服务端生成的目标范围、操作 ID 和输入摘要绑定 | 模型不得生成授权或更换目标 |
| `ToolExecutor` | 对写来源执行准备、派发和效果记录；超时/取消/投影失败后保留独立效果信息 | 不重放未知写，不以通用失败抹掉已发生副作用 |
| 效果存储 SPI | 拟新增 `ToolEffectStore`，按 operationId 持久保存 PREPARED 及后续效果 | 写派发前必须准备成功；作用域、摘要、版本更新须校验；生产实现不能默认为内存 |
| 执行来源契约 | 拟新增 `ControlledWriteToolSource`，提供受控执行及只读核验能力 | 实现不能绕过目录、预算、取消和操作记录；核验不执行新的写动作 |
| 结果与快照协议 | 保存效果记录引用及可展示摘要，异常路径也能读取 | 与已有工具失败无业务 artifacts 约束兼容；不能仅修改 modelView |
| 恢复 | 过期收尾时保留/核验效果引用，不恢复模型循环 | `DefaultAgentRunRecovery` 仍不承担任意续跑或工具重执行 |
| 自动装配 | 只读默认路径不新增强制端口；受控写显式启用且缺组件则拒绝启动 | 保留已有只读消费者行为 |

写效果协议包括 `schemaVersion`、`operationId`、`runId`、`toolId`、`targetRef`、`inputDigest`、`beforeHash`、`intendedAfterHash`、`observedHash`、`state`、`revision`、`updatedAt`。错误详情使用受限原因码，不将本机敏感路径或凭据发给模型。

### 7.3 协议兼容与发布判断

当前公共 record、ProtocolCodec、JSON Schema、运行快照和消费者校验存在联合约束。新增写能力不能只修改 `Descriptor` 中的一行判断。实施前必须共同评审：描述符、快照中的目录、效果记录引用、RuntimeArtifacts 校验和恢复读入的版本兼容。

建议只读任务继续使用原 v1 协议，受控写任务使用明确的新版本协议；旧版本读取器对新版本清晰拒绝，不能忽略新增效果语义后当作普通只读失败。是否可以做兼容可选扩展，需在准确列出 Schema 的字段限制、构造器与序列化消费者后决定，不预先宣称二进制或反射兼容。

这一协议决策是实际 Java 实施前必须完成的评审项，不影响本次设计原型交付。不得以“暂时设 readOnly=true”或“先删除判断再补安全”替代该设计。

## 8. 示例工程组织与运行体验

计划在现有 example 内组织以下业务文件，名称可以在实现时按代码惯例微调：

```text
agent-example/
  README.md                         从用户任务、运行、结果开始
  src/main/java/.../
    DocumentMaintenanceApplication  命令行入口、参数和结果展示
    task/
      DocumentMaintenanceTask       任务绑定
      DocumentMaintenancePrompts    模型输入
      DocumentMaintenancePolicy     业务允许条件与完成校验
    tool/
      SearchReleasesTool            版本证据查询
      ReadDocumentTool              文件读取与指纹
      ReplaceTextTool               有界精确替换
    support/
      ExampleConfiguration          现有端口装配
      ExampleWorkspace              工作区初始化与校验
      LocalToolEffectStore          示例持久操作记录
  src/main/resources/demo/
    releases.json
    integration-guide.md
  src/test/                         原契约测试及新增任务测试
```

逻辑文件列表不是已完成重构；现有工具可能继续由 source/planner/projector 分别承载。不能为了压缩文件数把权限校验、模型协议和文件写入塞进一个工具方法。

计划的命令行交互语义：初始化新的示例工作区 → 指定 `query/preview/apply` 模式与指令 → 打印实际工具过程 → 显示最终结果、diff 和独立效果状态。最终运行命令在真实入口实现并验证后写入 README；本文不提供尚不能执行的 Maven 启动命令冒充可用入口。

真实模型通过环境变量配置地址、模型名和凭据，缺失时明确报错，不静默切到假模型。示例网关使用现有 `AgentModelGateway` 契约，执行前计量和许可、单次实际传输、无隐藏重试；具体供应商适配以实施时验证的版本和能力为准。

原契约测试继续覆盖权限、幂等、快照、恢复和装配。新入口从任务解释开始，基础设施实现置于 README 后半部分；不把“八端口全部展开”作为第一屏。

## 9. 交互原型设计

原型是这份示例的可操作设计说明，不是后续必须开发的生产控制台。使用本地 HTML/CSS/JavaScript，无模型调用、无磁盘工具写入。所有文件变化只存在于浏览器内存；刷新或重置会恢复样例，不影响本机文档。

### 9.1 页面布局

| 区域 | 内容 | 交互 |
|---|---|---|
| 顶部 | 任务名称、模拟标识、真实能力/拟扩展提示 | 打开独立画布 |
| 左侧 | 场景、用户指令、执行模式与授权目标 | 切换预设场景；指令来自预设，不伪装自由输入理解 |
| 中间 | 执行轨迹、当前步骤、结果 | 单步、自动播放/暂停、取消、重置、查看已发生步骤 |
| 右侧 | 原文、当前模拟文档、diff、工具参数及返回值 | 切换视图，核对每步输入输出 |
| 状态区 | 运行状态与文件修改状态 | 始终分别展示，确认异常时提供核验解释 |
| 对应关系 | 当前动作与 Nebula 类/契约 | 显示现有能力或拟扩展能力，不把概念状态冒充现有 API |

未执行步骤不提前显示结果。回看历史步骤展示该时刻的工具细节；当前文件视图保持明确标注，避免把历史响应误当成当前磁盘内容。查询场景不应出现虚假的读取工具调用或已确认文件指纹。

播放暂停只控制浏览器演示，不是 Agent 的人工审批或断点恢复。取消会保留已经发生的轨迹与文件修改；终态禁止继续，换场景终止旧播放计时器。

### 9.2 场景与验收

| 编号 | 场景 | 预期文件与结果 |
|---|---|---|
| S01 | 正常更新 | 1.4.0 → 1.4.2，唯一差异；读取核验后成功 |
| S02 | 仅查询版本 | 只有查询，没有文档写入 |
| S03 | 仅给建议 | 展示建议 diff，当前文件不变 |
| S04 | 已是最新 | 查询和读取后说明无需修改，写次数为 0 |
| S05 | 无匹配资料 | 说明无依据，文件不变 |
| S06 | 原文多处匹配 | 不做全局替换，要求定位或澄清 |
| S07 | 读取后内容变化 | 指纹冲突，不覆盖外部修改；“本操作未写”不等于文件从未变化 |
| S08 | 越界路径 | 在写派发前拒绝，不访问授权范围外文件 |
| S09 | 写入已发生，回执或运行确认异常 | 保留变化，显示待核验 / 未确认，不自动重试 |
| S10 | 正常场景中写前取消 | 未执行替换，保留已发生读取查询 |
| S11 | 正常场景中写后取消 | 文件已变，运行取消，不展示回滚 |

S10、S11 通过正常场景的取消按钮进入，不需要独立伪造轨迹。原型只演示预定义结果，不证明真实模型会得到这些结果。

## 10. 独立画布设计

画布与交互原型分别交付。画布覆盖：业务目标与输入输出、三工具契约、一次可能执行链、Nebula 现有与拟扩展边界、写入效果与运行状态、异常分支及验收。

提供本地可缩放和拖动的 `canvas.html`、可独立查看的 `canvas.svg`、由原生文本/矩形/箭头构成的 `canvas.excalidraw`。后者用于节点编辑，不以整张 SVG 图片冒充可编辑源文件。网页画布只负责浏览；原生编辑在 Excalidraw 中完成。

## 11. 实施次序与验证条件

下列是未来 Java 改造的依赖顺序，本次不执行：

| 阶段 | 实施内容 | 完成条件 |
|---|---|---|
| 1 | 冻结受控写效果协议及只读兼容方式 | 目录、结果、快照、恢复、消费者 Schema 的变更边界明确 |
| 2 | 增加写前授权、效果存储和异常处理 | 未授权零写入，超时/取消不丢失效果，旧只读契约回归通过 |
| 3 | 实现三个业务工具及工作区 | 唯一替换、指纹冲突、重复请求、路径拒绝、未知效果均验证 |
| 4 | 接入真实模型入口与任务策略 | 同一输入约束下取得正确结果，轨迹可不同；不绕开 Runtime |
| 5 | 更新示例 README 和运行说明 | 新环境按实际验证命令可运行，示例与生产能力边界清楚 |

写入相关验证必须覆盖以下故障注入点：保存 PREPARED 前失败、保存后派发前取消、临时文件写失败、原子替换后 APPLIED 保存失败、投影失败、读取核验失败、快照提交失败、进程重启后的效果核对。每一项同时断言文件字节、操作记录和对外状态，不只断言异常类型。

真实模型验收至少覆盖查询、建议、正常修改、无需修改和无资料；确定性测试覆盖全部故障分支。不得以模拟原型通过替代真实网关、文件工具及 Maven 测试。

## 12. 本次交付验证记录

本地静态原型的具体检查、浏览器验收和未验证项记录在 [verification.md](../prototypes/document-maintenance/verification.md)。本轮不修改 Java、POM 或业务文档，不提交、推送或发布制品。
