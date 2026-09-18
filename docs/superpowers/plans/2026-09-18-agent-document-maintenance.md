# 依赖文档维护智能体实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development。主代理负责设计与独立验收，Sol 承担一轮主体实现。用户工作树规则优先于技能中的提交、清理和返工轮次约定。

**Goal:** 将 agent-example 实现为可由真实模型查询 Atlas SDK 资料、读取接入文档并执行授权精确替换的智能体。

**Architecture:** 保留 SpringAiAgentRuntime 的唯一执行循环，通用受控写协议放在 nebula-ai-agent，文件与版本业务留在 example。文件效果单独持久记录，并与运行快照状态分开展示。

**Tech Stack:** Java 21、Spring Boot 4.1.0、Spring AI 2.0.0、Maven、JDK HTTP 客户端、现有 ProtocolJson/ProtocolCodec。

**Spec:** [已批准设计](../../design/agent-document-maintenance-design.md)。原型为设计说明，不新增生产 Web 控制台。

## Global Constraints

- 基线 7d37e6d31049854f01c024e2aeb1867d27656f69，分支 feature/agent-document-maintenance。
- 唯一写入目录 /Users/andy/DevOps/SourceCode/nebula-projects/nebula-agent-document-maintenance。其他 checkout 不得修改。
- 不提交、不推送、不创建 MR、不部署、不发布；所有未提交成果保留供验收。
- 只读 v1 协议和既有契约测试保持有效；写入必须明确选择新协议与受控来源。不能把 readOnly=true 用于实际写入。
- 只允许独占示例工作区中的 integration-guide.md。UTF-8 原始字节 SHA-256、64 KiB、唯一匹配、保留其他字节、禁止符号链接与越界。
- 版本只选 1.x 最高稳定版，fixture 1.4.0/1.4.2/1.5.0-beta.1/2.0.0；产品资料虚构。
- query/preview 永不写，apply 还必须满足明确修改意图、版本与读取证据、目标授权；模型不能升级权限。
- operationId 由服务端生成；持久记录同 ID 同摘要重用、不同摘要拒绝，未知写入禁止自动重试。
- 文件替换、效果记录和运行快照不是同一个事务。取消不回滚；快照失败仍可按 run 查效果。
- 模型仅通过原 Runtime/ToolExecutor 执行。finalizeResult 只验证已接受事实，不读磁盘。
- 真实入口缺模型配置明确失败，绝不静默切换假模型。假模型仅保留在确定性测试。
- Maven 只使用 /Users/andy/DevOps/SourceCode/nebula-projects/.agent-document-maintenance-evidence/maven-repository；禁止 deploy 和共享仓库 install。
- JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home。

## Task 1: 完成受控写框架与业务示例

**Files / ownership:**
- 修改 infrastructure/ai/nebula-ai-agent 的 tool、model、schema、internal、recovery 及相应测试和版本化 Schema。
- 修改 infrastructure/ai/nebula-ai-spring 的 agent 执行链与相应测试。
- 必要时修改 autoconfigure/nebula-autoconfigure 的 AgentProperties/AgentRuntimeConfiguration 与装配测试。
- 新增 examples/agent-example 的 DocumentMaintenanceApplication、task、tool、support、真实 HTTP gateway、fixture 和测试；重写该示例 README，保留旧契约测试及被它们使用的类。
- 只在需要可执行入口时修改 examples/agent-example/pom.xml，不改根 revision 或无关模块。

**Interfaces:** 三个模型工具 search_releases/read_document/replace_text 的字段和输出按设计第4节；框架 ToolEffectStore/ControlledWriteToolSource 负责写效果，业务不得替代框架唯一入口。

### 执行顺序

- [x] 1. 先加入 v1 保持拒绝写、新受控写显式准入、无存储拒绝、未知版本拒绝的失败测试，再实现版本化协议、序列化和恢复保留。
- [x] 2. 加入授权失败零写、准备记录失败零写、取消/超时/投影失败后效果仍可读的测试，再实现 ToolExecutor 写前准备、来源派发、效果存储及异常路径。
- [x] 3. 实现本地持久操作记录、工作区锁、安全读取与原子替换，逐一测试设计第11节的故障点。记录必须 CAS/身份/目标/摘要/版本校验，不能从模型传入任意路径或操作 ID。
- [x] 4. 实现三个业务工具、动态策略与 prompts；策略允许模型选择查询/读取顺序，禁止固定轮数脚本替代模型。版本、引用、模式、差异与后续读取全部独立校验。
- [x] 5. 提供真实命令行入口、环境变量模型配置、事件轨迹与独立效果展示；正常入口用真实模型，支持 query/preview/apply、新建工作区、不覆盖已有工作区，以及只读效果核验命令。
- [x] 6. 测试网关 HTTP 协议映射、许可紧邻一次传输、无隐藏重试、未知 usage 保守核算、超时/401/非法响应；只发送虚构 fixture，不打印密钥。
- [x] 7. 运行本任务测试和旧契约回归，写实际可执行 README；给主代理留下可直接运行的真实模型验收命令。

### 必须证明的结果

| 检查 | 文件字节 | 效果记录 / 对外结果 |
|---|---|---|
| 正常 apply | 仅 1.4.0 改 1.4.2 | APPLIED → 后续读取 VERIFIED → COMPLETED |
| query / preview | 不变 | ANSWERED / PROPOSED，无写记录 |
| 已最新 / 无资料 | 不变 | UNCHANGED / 无证据说明，不能伪造更新 |
| 多匹配 / 越界 / 指纹冲突 | 本操作零写 | 澄清或拒绝，外部变化保留 |
| PREPARED 保存前失败 | 不变 | 无派发 |
| PREPARED 后派发前取消 | 不变 | 确认未应用，运行取消 |
| 临时文件写失败 | 原目标不变 | 未应用或保守 UNKNOWN，不能宣称成功 |
| rename 后 APPLIED 保存失败 | 已改 | PREPARED/UNKNOWN，可在无活跃writer时核验，不自动重写 |
| 投影失败 / 读取核验失败 | 已发生写入保留 | 效果可查，运行不能成功 |
| 终态快照提交失败 | 已发生写入保留 | runConfirmed=false，效果仍可查 |
| 写后取消 | 已发生写入保留 | CANCELLED，不回滚 |
| 重启恢复 | 按原始/预期/其他指纹区分 | 不恢复模型循环，不执行新写 |

断言示例（实际类型随实现测试 fixture 确定，断言内容不可删）：

```java
assertThat(Files.readAllBytes(target)).isEqualTo(expectedBytes);
assertThat(effect.operationId()).isNotBlank();
assertThat(effect.state()).isEqualTo(ToolEffectState.VERIFIED);
assertThat(writeDispatches).isEqualTo(1);
assertThat(result.snapshot().status()).isEqualTo("COMPLETED");
```

基线及最小回归命令：

```bash
JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home mvn -B -o -Dmaven.repo.local=/Users/andy/DevOps/SourceCode/nebula-projects/.agent-document-maintenance-evidence/maven-repository -pl examples/agent-example -am test
```

主代理验收包含框架 verify、example verify、故障矩阵、真实模型五类场景（query、preview、apply、latest、missing）。HTTP mock 只证明传输契约，不作为真实模型验收。

## 实施前核对与决策

- ToolCatalogSnapshot.Descriptor 旧构造器直接拒绝 readOnly=false；新入口必须保持这一旧行为。
- ToolExecutor 在 source 返回之后仍可能取消、投影失败、超限；效果记录必须先独立持久化，不能依赖 AgentToolResult 的 artifacts。
- RuntimeArtifacts 对 kind/value 和 schemaVersion 有严格限制；增加效果记录必须同步严格消费者。
- AgentRunSnapshot、ProtocolCodec、恢复封装与 JSON Schema 共同决定兼容；统一版本路由而非全局放宽 version()。
- SpringAiAgentRuntime 和 AgentRunSession 存在硬编码 1.0 的快照构造；只读保持原值，受控写路径使用新版本。
- 当前真实环境 OpenAI 官方凭据返回 401；DeepSeek 官方 /models 返回 deepseek-flash 和 deepseek-v4-pro。真实验收使用现有 DEEPSEEK_API_KEY，模型 deepseek-flash，只发送虚构示例内容。
- 已查官方 DeepSeek API：https://api-docs.deepseek.com/api/create-chat-completion/ 。非流式 /chat/completions，thinking.type=disabled、max_tokens、tools、tool_call_id、json_object；本地终稿仍由 Schema 校验。


### 冻结的协议细化（实施前只读审计已完成）

1. Descriptor 增加 ExecutionMode READ_ONLY/CONTROLLED_WRITE，旧 11 参构造继续拒写；新增 controlledWrite 工厂，canonical 构造校验 readOnly/mode 组合。v1 编码省略新字段，v2 必须包含。公开说明 record 反射组件变化。
2. ControlledWriteToolSource 继承 AgentToolSource，普通 invoke 默认拒绝，使用无副作用 prepareEffect、受持久准备记录约束 invokePrepared、只读 inspectEffect。ToolBinding 检查来源类型，不提供普通 source 获写开关。
3. ToolEffectIntent/ToolEffectRecord/ToolEffectReference/ToolEffectStore 定义设计第7节字段和校验；无内存默认 store。prepare 同键同摘要重用、异摘要拒绝；CAS 校验租户、run、tool、target、digest 与单调revision。持久存储至少能按 operationId 和 runId 查找，写后核对不因原执行已取消而丢失记录。
4. ToolExecutionOutcome 独立携带 result 与 effect ref；ToolExecutor 新 API 供 Runtime 使用，旧 execute/executeBatch 对写 binding 清晰拒绝，不能默默吞效果引用。AGENT_EXECUTION_RECORD/2.0 的 TOOL_EFFECT_REFERENCE 与原 TOOL_RESULT 并列保存。
5. 只读 runSnapshot-1.0.json 保持原样；新增 runSnapshot-2.0.json。ProtocolCodec 按协议类型与版本路由，未知版本清晰拒绝。不能全局放宽 ProtocolValues.version()。RecoveryView/Result 的嵌套快照必须按版本校验；优先为 v2 快照使用明确 v2 recovery 外壳，v1外壳保持现有严格 Schema，不允许偷偷改变旧 Schema 语义。
6. 同步 RuntimeArtifacts、SnapshotCapacity、SpringAiAgentRuntime.initial、AgentRunSession.capture 和 DefaultAgentRunRecovery；正常及异常均保留效果引用，快照提交失败时依然能从 store.findByRun 取得事实。
7. 增加 nebula.ai.agent.controlled-write.enabled=false。显式开启必须有唯一 ToolEffectStore，否则启动失败；只读路径不增加必需端口。直接构造 Runtime 也要显式提供受控写服务，不能绕过默认拒绝。
8. 文件来源在提交临界区确认/持久记录 APPLIED，Executor 做后续投影。异常时无法确认就留 PREPARED/UNKNOWN；不得因为通用失败把已有 APPLIED/VERIFIED 降级为未应用。恢复核验先排除活跃writer，不能重放来源。

### 计划冲突核对

| 组成部分 | 生产与消费关系 | 结论 |
|---|---|---|
| 描述符/Binding → Executor | mode决定来源契约与准入 | 保留旧构造拒写，新factory显式选择 |
| Executor → Session → Snapshot | 结果与效果ref并列 | 不修改失败结果artifacts约束 |
| Snapshot/Codec → Store/Recovery | v1/v2版本与保留收据 | v1 Schema不变，新版本单独路由 |
| 本地EffectStore → ReplaceText → 核验 | PREPARED、原子替换、CAS状态 | 单工作区锁；未知不重试 |
| 业务策略 → 工具 → Finalize | 接受证据开放工具，后续读核验 | Finalize不读磁盘、不固定工具轮数 |
| Gateway → Runtime → CLI | 真实模型决定动作、Runtime治理 | 测试脚本模型只在test，CLI配置缺失失败 |
| Task1内部测试与文件列表 | 所有实现责任包含相应测试和README | 无其他写agent；主代理只读验收后接管 |

采用一轮完整委派；局部验收修正由主代理完成，若剩余修正仍广泛才使用第2轮。第3轮需用户明确同意。本地提交未获单独授权，因此不执行技能模板中的commit步骤，review package使用工作树diff和新文件清单。
