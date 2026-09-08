# Agent 执行内核 F0 探针记录

> 日期：2026-09-05；2026-09-06 增补预算、取消、统一 Schema 登记、目录/事件与 SIA 联合链路。状态：进行中，未作最终选型。
> 范围：独立本地兼容与扩展点探针，无真实模型、私有资料、生产写入或运行时发布。
> 基线：Nebula `58ebd3f0`；Java 21.0.7、Maven 3.9.9、Boot 4.1.0、Spring AI 2.0.0、Jackson 3.1.4、networknt 3.0.6。
> 设计：[Agent 模块设计 §15.1](../../design/agent-framework-design.md)。代码：[独立探针](../../../tools/agent-runtime-probe/pom.xml)，不属于生产 reactor。

## 1. 当前结论

| 候选 | 精确版本 | 当前结果 | 下一步 |
|---|---|---|---|
| A：Spring AI 扩展 | `org.springframework.ai:spring-ai-client-chat:2.0.0` | 8 项 SDK 扩展点探针通过；最小 Spring 上下文可运行 | 继续完整 R01–R09，不提前入选 |
| B：Spring AI Alibaba | `com.alibaba.cloud.ai:spring-ai-alibaba-agent-framework:2.0.0-M1.1`，graph-core 同版 | 编译可完成，首次模型节点执行抛 `NoSuchMethodError`；R01 不通过 | 不通过更换全栈或私有 fork 绕过；后续语义矩阵因前置失败未执行 |
| C：最小自研 | 无 | 未启用，未执行 | A 尚可验证，不因 B 失败自动启用 C |
| Schema 候选 | `com.networknt:json-schema-validator:3.0.6` | 原兼容 16 项、新登记 43 项；SIA 28 份业务与 11 份框架规则均登记，执行结果已在 SDK 消费 | 继续真实业务映射、实例资源边界及当前契约审定 |
| 模型端口桥接 | Nebula ai-core `58ebd3f0` 本地构建 `2.1.1-SNAPSHOT` | 当前 7 项桥接探针通过；同一 SDK 与 SIA 本机传输已连接 | 仍须真实 Hy3/配置、全模型路径与生产重试/配额验证 |

Maven Central 的 B 元数据同时列出稳定 `1.1.2.3` 和最新预发布 `2.0.0-M1.1`；本次选择面向 Spring AI 2 的已发布候选作直接比较，不把它称为稳定正式版。许可证均为 Apache 2.0。这里的通过仅指表列探针，不是 F0 或生产通过。

## 2. A 的实际扩展点

`ChatClient` 只安装一个定制 `ToolCallingAdvisor`，由 SDK 循环；外部没有第二个循环。扩展通过以下实际 API 完成：

| 扩展点 | 探针证明的行为 |
|---|---|
| `ChatModel.getOptions()` + `ChatClient.Builder.defaultOptions(ChatOptions.Builder)` | 保持 `ToolCallingChatOptions` 类型；无工具终稿仍执行治理钩子 |
| `ToolCallingAdvisor.Builder.copy/newCopy/build` | 每 run 单独状态，复制 builder 不退化到默认工具执行器 |
| `doBeforeCall` | 模型调用前检查计数；FINALIZE 可清空工具目录 |
| `doAfterCall` | 取得完整响应及 usage，策略决定接受或继续，不把停止工具调用等同成功 |
| `ToolExecutionEligibilityChecker` + `ToolCallingManager.executeToolCalls` | 无工具的拒绝终稿可在同一 SDK 循环中追加修复要求，不伪造工具调用 |
| 唯一自定义 `ToolCallingManager` | 多调用经同一入口；未知/阶段外工具拒绝；原始声明回调没有被执行 |
| `doFinalizeLoop` | 提交钩子先于成功事件；提交失败无成功、无模型重试 |

全部 8 项方法见 [AdvisorExtensionProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/AdvisorExtensionProbeTest.java)。多工具探针证明「一个响应含多调用」的入口，不证明来源并发调度。计数与投影是本地夹具，不是完整预算或权限实现。

初次测试为 7 failures/1 error：模型桩沿用了旧 `getDefaultOptions()`，实际请求变成 `DefaultChatOptions`，SDK 跳过整个工具循环及治理钩子。核对 `javap` 与 v2.0.0 源码后改为 `getOptions()`；另修正 `defaultOptions` 已改收 builder 的编译差异。重跑 8/0/0/0。此处修正的是探针接线，不能把初次失败写成候选能力缺失；生产适配必须加入不正确选项类型的快速失败测试。

### 2.1 模型端口桥接增量

[ModelPortBridgeProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ModelPortBridgeProbeTest.java)新增 6 项：多消息与多工具结果 ID/参数、非法工具参数原文、未知/部分 usage 标记、调用前取消/截止拒绝、供应商异常无额外重试、Nebula 端口与同一 SDK 循环联用。工具选项必须有确定类型；空回调集合在 SDK 中可能为 null，桥接显式按空集合处理。未知 usage 不能读成实测 0，部分已知数值另行保留。

探针没有调用 Hy3，没有验证网络取消、流式聚合或内部重试计费。SIA 当前 `chatAgentTurn` 在 `sendAgentWithRetry` 内重试，日配额按逻辑调用计一次，重试仍传同一 Duration；F0 后续需验证统一尝试账本与绝对截止，不能把当前方法原样包装视为预算契约完成。

### 2.2 统一预算与 SDK 联合增量（2026-09-06）

以下都是独立 test 源码，不是正式公共接口或生产服务。本轮未安装、发布 Nebula 制品；仍使用 §6 已记录的 ai-core JAR。

| 探针 | 数量 | 已验证的范围 |
|---|---|---|
| [ExecutionBudgetProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ExecutionBudgetProbeTest.java) | 17 | 最后一次模型及 Token 预留、嵌套模型/远端尝试共用总账、并发前按输入顺序准入、超出工具声明成本拒绝、取消及未发送预留释放、未知/部分 usage 保守结算、绝对截止与收尾/提交时间分段 |
| [BudgetedSdkProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/BudgetedSdkProbeTest.java) | 11 | 真实单一 SDK 循环联用同一预算；未知/无权限/预算拒绝不调用来源并配对工具结果；Schema→语义后有限修复；FINALIZE 禁工具；无模型澄清/失败收尾；取消仍计成本；提交失败不重新调用模型、不发送成功事件 |
| [CancellationResourceProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/CancellationResourceProbeTest.java) | 10 | 取消注册竞争、迟注册、关闭回调异常隔离、取消前/截止前/已中断时零提交、真实 Future 中断与资源关闭、局部超时不取消兄弟调用、迟到结果拒绝、有界执行器拒绝不合作来源导致的后续超额任务 |

预算准入与实际计量是两件事：工具先原子预留其最坏子调用成本；模型在实际发送前消耗尝试额度。未发送释放预留；已经发送但缺少完整 usage，按输入/输出上界保守结算，不能回退成实测 0。输入、输出、总计都已知才标为完整测量；实际已知 0 可保留。晚到 usage 仍入账，晚到正文没有发布或修改终态的权限。越过声明上界的实际 usage 记录异常并停止后续执行，不能截断账单来维持表面预算合规。

来源批次按原顺序完成全部准入，再允许并发执行；其中一个来源取消或抛错，也释放其他尚未发送的准入预留。来源不理会中断时，调用方虽然可超时返回，执行器仍保留被占用的槽位并拒绝额外任务，直到实际来源退出；这不证明远端服务已停止，正式 HTTP/RPC 适配必须另验关闭与限流。

SDK 联合探针使用最小 `answer` Schema、固定来源及内存提交事件，不是六卡业务制品、真实服务权限、正式事务或完整并发调度。账本数值与解析上限也是探针参数，不是已校准的 SIA 生产档案。模型并发上限仍须由正式执行器保证；本轮资源探针不能代替实际 Hy3 传输验收。

### 2.3 SIA 本地 Hy3 传输增量

SIA `tools/agent-hy3-transport-probe/` 已由主代理独立编译、全测、打包验收：51/0/0/0（40 传输/契约、11 实际 parser），Jackson 3.1.4；全部 14 个导入源码与两仓原文件逐字节比较。原型直接消费 Nebula 请求 DTO、深复制输入、注入预算许可，每 Attempt 至多一次 sendAsync，无内部重试。取消分别断言工作 Future、HTTP Future、响应体关闭、许可恢复和本地原始 HTTP/1.1 对端 EOF。

主代理反例促成三项修正：完整 usage 必须含 input/output/total；尾部解析失败不丢失已观测成本；原始流在行聚合前限制 1 MiB。最初 46 项委派自验和新增反例的 5 项失败均在 SIA 探针 README 记录，未把自报成功作为验收。

当时预算许可仍是注入夹具，未连接本节 SDK 与账本形成完整运行链，原型使用 Instant。后续连接和单调剩余期限见 §2.4–2.5；真实 Hy3、TLS/HTTP2、建连黑洞、供应商计算/计费停止、推理上限、配额/熔断/日志及正式全局有界调度仍未验证。此结果不是 R05/G-MODEL 整体通过；不改变候选排名。

### 2.4 SIA 同一链路连接增量

本节记录首次 513 项联合结果；同日后续变化见 §2.5。

2026-09-06，SIA `tools/agent-business-contract-probe/CONNECTED.md` 记录可选 `connected-runtime` profile。其构建导入原 Nebula test 源码与 SIA 原传输/事务/批量探针、实际 parser/DTO，没有另写预算或模型循环。Nebula 仅开放 `ExecutionBudget` 与模型桥接 test helper 的可见性，计算行为未改，也没有新增生产模块或发布制品。

新增 59 个联合用例：全部六卡 × 两入口 × 三结果为 36，六卡预算拒绝/HTTP 503 为 12，跨层反例为 11。原业务 271、Nebula 68、Hy3 51、事务 14、源 SQL 50 在同一次 Maven 测试中全部重跑，总计 513/0/0/0；独立编译与随后打包通过。默认业务模式另验 271 项通过，不重复累加。

同一个 ToolCallingAdvisor 经阶段目录、输入 Schema、预算许可和模型桥接调用本机 HTTP，直接使用实际 Hy3 parser；意图子模型也进入共同账本。来源 JDBC 夹具通过受控字段与证据投影，SIA 从合法 draft 组装报告并写入真实隔离 MySQL run/turn 事务，读回确认后才产生本地终态事件。独立入口不关联 MATCH task，提交不确定不重跑模型。严格核对制品时发现两个 JSON 数字节点差异错误；修复为精确数值语义比较，保留不同制品竞争拒绝。

这是本地连接证据，不是实际 Hy3、真实来源或持久 SSE 验收。模型由本机脚本驱动，来源为映射后契约记录；六卡各有两个主体，220 家源分页仍是另一组独立 SQL 用例。当时运行剩余截止未完整传给 Instant/20 秒传输原型，目录/事件也未连接；后续变化见下节，完整 Schema 注册限制、跨进程恢复、真实配置/模型上界和规模基线仍待验证。R03/R05/R06 不再描述为组件完全未连接，但不能整体通过。

### 2.5 共同期限、不可变目录与持久事件

2026-09-06，该阶段新增通用机制仍位于 test helper，不是正式 `nebula-ai-agent` 模块。SIA 使用同一份源码，没有另写调度循环或目录/事件实现；当时构建导入两仓 32 个原始 Java 文件，后续增量见 §2.6。

| 增量 | 执行证据 | 限制 |
|---|---|---|
| `ExecutionBudget.remainingMillis` 与模型桥接运行时钟 | 预算 18 项、桥接 7 项；SIA AttemptControl/HTTP 取阶段剩余量与单次上限的较小值，六卡解析后过期不执行工具但结算 usage | 旧桥接三参数便捷构造仍供独立测试使用；不是所有生产路径已改为单调计时，来源/提交超时待接入 |
| [ToolCatalogSnapshot](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ToolCatalogSnapshot.java) | 17 项；嵌套 Schema/绑定元数据不可变，三类 ID 与 revision 独立；身份、初始/当前授权、阶段、调用和数据等级交集；禁止写工具 | 受信身份为夹具，不校验真实 IAM/令牌；JSON 大小限制是原型约束，不是生产容量 |
| [RunEventChannel](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/RunEventChannel.java) | 13 项；单调编号，准备/确认分离，单线程有界投递，拥塞/回调失败隔离，重复/乱序与快照读回协议 | Java record 构造器校验，不是完整公共事件 Schema；没有真实浏览器 SSE、全局发送器容量或操作系统进程故障证据 |

SIA 最新 77 个联合用例包括新增六卡 × 截止/通知失败/权限撤回 18 项。最新事件的 runId/revision/sequence 与报告、历史轮次在隔离 MySQL 同事务提交，读回相符后才通知；通知失败不改变报告状态，新通道读取原事件编号且不重跑模型或来源。只保存最新已提交事件，提示允许丢弃，不承诺完整事件历史。

该阶段最终联合全量 565/0/0/0（业务 271、Nebula 100、Hy3/parser 53、事务 14、源 SQL 50、联合 77），编译与打包通过。Nebula 独立 A 工程另验 100/0/0/0，SIA 原传输和事务工程另验 53/14 项通过；这些都是联合用例子集，不重复累加。B 未重跑，既有失败不变。

当时登记器拒绝 SIA 句柄的 `pattern`，连接目录未套用 Nebula 预检；旧事务探针也以 OR 偏离设计 §9 的 AND 条件。该阶段未修改两者，后续处理见下节，不以旧测试通过抹除已发现差异。

### 2.6 统一登记与恢复判定

2026-09-06，新增 [SchemaRegistration](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/SchemaRegistration.java) test helper，原兼容用例与 SIA 连接目录共用。SIA 在模型/来源调用前登记 6 份业务公共 Schema、十工具 20 份输入/记录 Schema，新增 17 项全部规则与有效/无效结果检查。报告规则实测 17,976 字节、314 节点、1,300 展开节点，候选调整及反例见 §4。

SIA 扫描与 CAS 条件按本仓既定设计统一为 lease 与 runDeadline 均过期，四种真假组合及扫描后续租竞争通过。活动运行受硬截止约束，恢复者等待租约也失效；续租不能延长执行期限。事务探针增至 18 项，但仍不是完整策略版本恢复服务。

本次导入原始 Java 文件 34 个，联合全量 629/0/0/0：业务 271、Nebula 143、Hy3/parser 53、事务 18、源 SQL 50、运行链路 77、联合 Schema 17。独立 Nebula 143、默认业务 271、事务 18 项另行编译、全测和打包通过，不重复累加；Hy3 独立入口本次未另跑，53 项在联合模式重跑。没有新增生产模块或发布制品，B 未重跑，既有失败不变。

### 2.7 原版本确定性恢复与事件协议

新增 [RunRecovery](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/RunRecovery.java) 只接收存储和原版本策略，不持有模型/工具端口。[RecoveryProtocol](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/RecoveryProtocol.java) 提供恢复只读视图、结果和事件的 3 份封闭 Schema，拒绝缺字段、额外身份、未知版本、重复键和非 UTC 时间。原始状态/制品分别受 1 MiB 保护，传输外壳 4 MiB；恢复视图不是完整公共运行快照。

[RunRecoveryProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/RunRecoveryProbeTest.java) 32 项覆盖 AND、终态 NOOP、CAS、缺策略、保留原载荷、确认丢失、不同提交/回滚/读失败、协议与字节边界。SIA 新增恢复状态 Schema，经原六卡规则验证已存制品；116 个 MySQL 用例包括六卡两入口/三结果、六种版本缺失、五种数据损坏和触发竞争。恢复与正常完成共用同一事务，状态/制品不覆盖；未知版本不套新策略。

事件改为 revision 区间编号：持久事件为 `revision * 2^20`，提示使用该版本剩余区间。下一版本严格大于中断前可能已发送但未存的提示，溢出拒绝并受 JavaScript 安全整数限制。原 13 项事件测试与 SIA 77 项运行测试全部迁入该编码，恢复后的游标行为有反例，不另建通知旁路。

最新联合 777/0/0/0：业务 271、Nebula 175、Hy3/parser 53、事务 18、源 SQL 50、运行 77、联合 Schema 17、恢复 116。导入源码 37 个；独立 Nebula/默认业务/事务另验 175/271/18 项通过，均完成编译、全测和打包，不重复累加。首轮 776 项后补字节边界，未删除或跳过测试。

该阶段未证明 SDK 全轮检查点、完整请求/预算/目录快照；后续补齐见下节。实际扫描器/观测、真实 RPC/IAM、OS 重启、SSE 或 N/N-1 制品仍未验收。SIA 原 116 项检查点由测试准备，读取原评估时点的制品不意味着数据当前有效。B 未重跑，既有失败不变；没有发布框架或生产服务。

### 2.8 完整请求与实际轮次快照

2026-09-06，新增 [RunProtocol](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/RunProtocol.java)、[RunProtocolSchemas](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/RunProtocolSchemas.java) 与 [25 项协议反例](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/RunProtocolProbeTest.java)。公共请求包含消息标识、任务版本、原输入和摘要；完整快照包含原请求、版本组合、全部已选目录、预算档案/计数/修复次数、阶段、应用状态、制品、类型化实体索引及持久事件位置。外壳只使用深冻结标准 JSON，不暴露 SDK/Jackson 对象；业务显式 null 保留，外壳必填 null、未知版本/字段拒绝。

规范化摘要使用排序对象键、保序数组和精确十进制，不冒充 RFC 8785；高精度差异不能被浮点容差抹掉。每个 input/state/payload 1 MiB、快照 4 MiB、深度 32/节点 65,536、目录/制品各 128、实体 2,000 的边界和重复键均有反例；实际已观测超额 Token 必须明确异常并保留，不截断账单。此限制不是生产容量结论。

SIA 同一 SDK 在工具轮、拒绝轮和终结保存实际快照，初始受理、正常提交与原版本恢复共用 SQL 事务。中间 RUNNING 不写历史；提交不确定时核对完整快照，不能用同报告而不同预算的竞争提交确认本次成功。读取端须经原业务版本验证，两份一致但非法的载荷仍拒绝。Map 实体索引仅比较完整类型化身份集合；候选/报告数组顺序不变。

新增 SIA 73 项：六卡两入口三结果 36、六卡回滚/确认丢失/中断 18、六卡拒绝修复 6、损坏/竞争 10、实体索引 3。该阶段联合 **875/0/0/0**，导入两仓原始源码 40 个；独立 A 200 项、SIA 默认业务 271 项、事务 18 项另验通过，均已编译、全测、打包，不重复累加。SIA CONNECTED.md §4.4 保留长 reasonCode 和实体列表顺序假设造成的首次失败及修正记录，未删减或跳过测试。

这些值类型仍是 test helper，不是正式模块。故障为本机注入而非 OS/RPC；恢复仅确定性收尾。预算只代表最后成功提交的计数，未提交尝试可能已发生，完整持久尝试账本尚未证明。当时工具结果/策略协议未完成，后续变化见下节；真实输入/身份、全部规模/配置和扫描观测仍待冻结，B 未重跑且失败不变。

### 2.9 公共执行结果协议

新增 [ExecutionProtocol](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ExecutionProtocol.java)、[六份外壳 Schema](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ExecutionProtocolSchemas.java) 和 [32 项协议验证](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ExecutionProtocolProbeTest.java)。TaskAssessment、ToolResult、TaskUpdate、ValidatedProposal、FinalizationResult、TerminalDecision 复用标准 JSON/制品/登记器；应用字段仍按业务版本校验。

工具结果的八类状态分别表达成功、健康空、部分、拒绝、范围拒绝、失败、超时和取消；覆盖保存全部主体/返回/模型可见数量，实发用量与未发送状态不能矛盾。来源记录范围检查、分发、状态和已知/未知版本，不以空集合替代失败。工具结果限 256 KiB，唯一模型投影包括状态/覆盖在内限 16 KiB；制品、完整追踪、使用量不自动传给模型。任务评估无可提高预算字段，结构化提议只能由选定任务 Schema 生成，不能由外部构造一个同名已校验类型绕过检查。

SIA 同一个 SDK 实际消费上述结果：下一轮工具选项来自 TaskAssessment，从受控工具制品合并 Evidence，提议结构通过后才作六卡语义评估，TaskUpdate 写入实际轮次快照，FAILED/CANCELLED 的决定进入同一服务端提交。新增 52 项覆盖十工具三结果 30、六卡两类提议拒绝 12、意图终结 8、大结果/异常正文 2；原六卡两入口三结果同时强化消费断言，不另计数。

最新联合 **959/0/0/0**，导入原始源码 43 个；独立 A 232 项、默认业务 271 项另验通过，三种构建均先编译、全测后打包。事务 18 和 Hy3/parser 53 项本次只在联合模式重跑。此前子模型 HTTP 错误缺工具结果、意图事实入账前缺再次截止校验均已处理，取消不被失败收尾覆盖；过程失败和全部矩阵见 SIA CONNECTED.md §4.5。

仍属 F0：来源追踪只有契约夹具的聚合读取，未证明真实双源分区、IAM、完整持久尝试成本、自动补查/新增/空起点、具名 RAG 配置和全部规模。终结结果由 SIA 业务规则决定，通用外壳不证明报告事实真实或六卡业务规则全部冻结。B 未重跑，未新增生产模块或发布制品。

### 2.10 SIA 搜索上下文增量

SIA 新增实际 Matching DTO 的白名单快照转换、指定 owner/task/turn 的隔离 MySQL 读取和企业/选择/run 句柄契约；新增基础 41 项、连接 15 项。最新同次全量 1015/0/0/0，默认业务另验 312 项，两种构建已编译、全测、打包。A 的原 232 项在连接模式重跑，本次未另跑 Nebula 独立工程，框架实现没有改动；B 未重跑。

构建导入原始源码从 43 增至 45 个。新搜索快照 Schema 为 14,159 字节、258 节点、344 展开节点；当前 28 份业务与 11 份框架规则统一登记。领域身份、认证 UNKNOWN、生效条件与候选分区仍由 SIA 负责，没有下放 Nebula。详细证据见 SIA CONNECTED.md §4.6。

220 家全部已存候选保留，但完整理由投影为 84,898 字节；实际 Token/最小上下文准入、分页投影与 SDK 起点尚未接通，不能以此关闭 R04/R08。真实服务鉴权、自动补查/追问、具名 RAG 和生产接线仍按原门禁推进，不以单个应用契约的通过提前作最终选型。

### 2.11 必需输入与可省略明细投影

新增 [ContextProjection](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ContextProjection.java) test helper 与 [7 项反例](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ContextProjectionProbeTest.java)：不可变必需 JSON、稳定优先级整块准入、省略引用、包含消息外开销的最小边界、负计量/重复块拒绝、零预算不调用计量器。通用实现不含企业类型、不调用模型摘要；计量器由调用方注入，不把字符/字节换算硬编码成生产 Token。

SIA 新增 49 项原搜索 SDK 用例，实际 Matching DTO→隔离 SQL 原轮次→当前六卡 SDK→完整快照在同一路径。六卡三结果/选择/未知条件/超限和输入损坏均通过。220 家在 64,000 本机测试档案下保持全分母，保存 PARTIAL（2 家已有证据、218 家待核实）；两轮计量 63,846/63,726，快照 335,131 字节。40,000 档案第二轮未发送，保存 CONTEXT_LIMIT 和先前成本，不删候选。计量为完整 wire 字节加输出预留，不是供应商 tokenizer；档案同时约束预算与收尾预留。

本次联合 **1071/0/0/0**，47 个导入源码；独立 A **239/0/0/0**、默认业务 312 项另验通过，三种构建均编译、全测、随后打包。B 未重跑、既有失败不变。SIA 后续 Evidence 仍是显式身份映射的合成夹具；当前投影仅省略初始匹配明细，旧工具消息保持成对原文并计入总量。真实来源/身份、旧轮次明细投影、真实 Token 档案和生产验收仍未通过；上节未接 SDK 起点的描述是历史阶段结果。

### 2.12 受控 RAG 取证契约

2026-09-06 新增 [ControlledRagProbe](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ControlledRagProbe.java) 及 [36 项测试](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/ControlledRagProbeTest.java)。test 依赖使用既有本地 `nebula-ai-rag:2.1.1-SNAPSHOT`，直接复用 TrimQueryTransformer、QueryVariant、RetrievalResult 与 RrfFusionStrategy；不新增 Agent 循环、重排或答案生成。旧 RAG 生产代码、接口、构造器和自动配置均未修改。

| 范围 | 当前证据 |
|---|---|
| 范围预检 | 所有来源在变体构造与 worker 提交前检查键/操作符/类型；注册集合和条件复制为不可变集合；不支持的来源不得进入执行或失败 fallback |
| 路由组合 | vector/keyword/graph 的 8 种能力组合使用同一冻结准入集合；仅本地 ControlledRetriever 替身，不是三种实际后端已支持过滤 |
| 执行与计量 | 复用既有取消 Scope 与有界执行器；总截止不随来源重置，局部超时不取消兄弟；不合作来源仍占用 worker，满载拒绝不会被计为已发送 |
| 子调用 | 嵌入、搜索逐次消费同一工具许可；超出预留在第二次发送前拒绝，不把二次实际请求算成一个工具内部免费调用 |
| 状态与原记录 | OK/EMPTY/SCOPE_REJECTED/TIMED_OUT/FAILED/CANCELLED、dispatched/attempts/errorCode 保留；空表、失败、无计量和非法记录不混用；保留融合前记录供业务检查版本/内容冲突 |
| 同一 SDK | 既有 BudgetedSdkProbeTest.Harness 只增加可选来源回调和已有预算注入；默认行为不变。准入/拒绝两用例在同一 ToolCallingManager 调用 RAG，下一轮保留配对工具结果，聊天调用总数仍为 2，无隐藏聊天请求 |

主代理独立 `test-compile`、全量 `test`、随后跳过重复测试的 `package` 通过：**275/0/0/0，14 个 suite**，包含原 239 项和新增 36 项。SIA 连接 profile 导入同一源码后编译、定向 5 个 suite **92/0/0/0**、打包通过；两组包含重复框架测试，不合计为 367 项不同用例。未重跑 SIA 全部 1160 项或候选 B；此前结果保留为历史证据。

当前绑定只支持单个 Trim 变体、顺序来源、有界 worker、无自动重试/fallback；不是多变体、多来源并发或性能验收。计量和范围正确性依赖受信适配器将声明落实到实际发送处，不能用事后「无计量」拒绝替代发送前控制。尚未接真实 DTO→Evidence、后端过滤翻译、网络响应上限、语料权限/版本目录、全部实际配置和业务完成规则；可变 RetrievalResult 还须进入正式深冻结边界。36 项不代表 G-RAG-SCOPE 或 F0 整体通过。

## 3. B 的可重复失败

独立 build 目录重跑结果：1 tests / 0 failures / 1 error / 0 skipped。

```text
java.lang.NoSuchMethodError:
  org.springframework.ai.chat.prompt.ChatOptions
  org.springframework.ai.chat.client.DefaultChatClient$DefaultChatClientRequestSpec.getChatOptions()
at com.alibaba.cloud.ai.graph.agent.node.AgentLlmNode.buildChatClientRequestSpec(AgentLlmNode.java:502)
```

B 调用的 Spring AI 内部方法在锁定 2.0.0 版本不存在。探针不是预期异常即算成功的测试，Maven 实际返回失败。原始结果在 `tools/agent-runtime-probe/target/candidate-b/surefire-reports`。

依赖树还显示：graph-core 带入 Jackson 2 databind、MCP `0.14.0`、`spring-ai-zhipuai:2.0.0-M1`、A2A SDK 和 fastjson。Jackson 2/3 包可以共存，不能仅凭出现两者就断言启动失败；本次否决依据是实际二进制错误，其他依赖是需评估的维护增量。

## 4. Schema 探针

[SchemaCompatibilityProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/SchemaCompatibilityProbeTest.java)和新增 [SchemaRegistrationProbeTest](../../../tools/agent-runtime-probe/src/test/java/io/nebula/verification/SchemaRegistrationProbeTest.java)共用登记 helper，实际调用 networknt。原 16 项和新增 43 项均通过，包含：

- Draft 2020-12、本地 `$defs/$ref`、布尔/数字/字符串联合类型。
- required、additionalProperties、枚举/版本、数组唯一性与数量、Unicode 长度及启用的日期格式断言。
- 登记前拒绝 HTTP/HTTPS/file/相对外部引用，校验器资源加载器另作默认拒绝。
- 未支持关键字/草案/格式拒绝；`format` 首版只接受启用断言的 `date-time`。模式仅开放下述有界 ASCII 子集，不支持任意正则。
- JSON 重复键、字节上限及深度上限；本地探针上限不等于业务最终预算。
- 在编译库调用前拒绝自引用、互相引用、嵌套属性回指（包括未使用的定义）、缺失目标及指向数据值而非 Schema 节点的引用。
- 有界共享定义及规范 `~0`/`~1` 转义可用；百分号编码及其他波浪号转义拒绝，避免预检与库解析使用不同引用身份。非循环但指数展开的引用图拒绝。当前限制 512 个 Schema 节点、4,096 个保守展开节点；512/513 边界通过。该策略由 helper 实现，不宣称库原生提供这些限制。
- Schema 容器类型错误提前拒绝，不把数组/对象形状错误当作空规则。
- 资源预检后用库内置 Draft 2020-12 元 Schema 校验规则本身，拒绝非法 type、重复 required、负上限等；实际 JAR 的元 Schema API 与默认拒绝资源加载器共用时已验证。

模式必须首尾锚定：第一个 ASCII 字符类固定一个字符，可选第二字符类仅允许有限 `{min,max}` 重复。字符类仅字母、数字、下划线、末尾连字符及同类升序范围；表达式 ≤128 字符，匹配长度 ≤256，Schema 必须声明字符串和相容的 maxLength。分组、选择、反向引用、转义类、否定类、无界重复等拒绝。新增测试覆盖 22 种不支持模式、6 种类型/长度约束错误、超长文本、Unicode 与末尾换行，不新增正则引擎。

networknt 3.0.6 的 JDK 引擎使用 `Matcher.find()`，其模式转换把 `$` 处理为严格末尾 `\z`；因此不能只按 Java 默认 `$` 推断换行接受行为。本次核对锁定源码并实际测试，不凭主分支文档猜测版本接口。来源：[JDKRegularExpression](https://raw.githubusercontent.com/networknt/json-schema-validator/3.0.6/src/main/java/com/networknt/schema/regex/JDKRegularExpression.java)、[RegularExpressions](https://raw.githubusercontent.com/networknt/json-schema-validator/3.0.6/src/main/java/com/networknt/schema/regex/RegularExpressions.java)。

原候选 256 节点且拒绝全部 pattern，实测不能接受当前业务报告和 16 份工具规则；先调整候选设计，再实现受限支持，未删除 SIA 句柄正则。原 26 份业务规则全部通过后，§2.7 新增 SIA 恢复状态及框架恢复/事件 3 份，§2.8 增请求/快照 2 份，§2.9 增执行结果 6 份，§2.10 增 SIA 搜索快照 1 份；当前 39 份均使用同一登记入口。恢复状态增加执行字段后为 230 节点、13,863 字节、366 展开节点。默认独立业务工程仍有自己的编译入口，不等于生产所有调用已迁移。

公共工具结果与策略外壳已有上述本地验证；仍未验证所有关键字组合与业务实例资源上界、真实大制品分布及正式目录发布校验。请求/快照/结果的边界反例、引用图和受限模式不能独立证明所有输入下的校验 CPU/内存上界，因此 G-SCHEMA 整体仍未通过。

## 5. R01–R09 完整状态

| 门禁 | A | B |
|---|---|---|
| R01 版本/编译/装配 | 部分：本地编译/最小上下文及依赖树已有证据，其余按设计 §15.1 逐项审定；正式模块创建属 F1，不作为 F0 前提 | 不通过：上述二进制错误 |
| R02 唯一执行权 | 部分：单一入口、原始回调不执行、冻结目录/绑定解析、未知/阶段拒绝、多工具、顺序预算准入与成对拒绝；正式去重/并发/重试待补 | 因 R01 失败未执行 |
| R03 策略/成果 | 部分：六卡两入口三结果与同一 SDK/账本/本机传输/事务连接，评估/提议/状态/终结外壳实际消费；结构先于语义、有限修复、FINALIZE 与提交不确定有反例；自动补查/新增与空起点、完整规则及源映射仍待冻结 | 同上 |
| R04 数据/权限 | 部分：公开投影、两 run 隔离、深冻结目录与权限交集已验；六卡撤回权限前零源调用，39 份规则统一登记；实际 Matching DTO/原轮次 SQL 已接 SDK，必需/可省略块不丢候选；真实 IAM、旧历史投影及资源边界待补 | 同上 |
| R05 模型/预算 | 部分：同账本主/子模型、本机 HTTP/parser 与六卡已连接；阶段剩余量传入桥接/传输；来源/提交超时、真实模型上界、配额/熔断和生产装配证据待补 | 同上 |
| R06 持久/事件 | 部分：实际工具/修复轮完整快照和制品/事件同存后通知，原版本业务读校验，恢复与正常完成共用事务；AND/CAS/版本/原状态/编号已验；未提交尝试、扫描/观测、真实 SSE/进程故障待补，生产服务编码属 F3 | 同上 |
| R07 六卡/迁移 | 部分：原业务 271 项与当前 77 项连接用例通过，六卡两入口/三结果及旧 YAML 消费均保留；正式协议、实际源映射/检测器及未冻结规则待审定，不能以生产 DTO 未编码作为 F0 前提 | 同上 |
| R08 成本/观测 | 部分：共同实发/未知 usage 与通知失败计数；220 家原候选进入同一上下文和报告提交，两个测试档案及快照体积有证据；完整分页仍是独立源 SQL，真实通道/Token、正式观测与可比维护成本仍缺 | 同上 |
| R09 维护结论 | 已明确上述扩展点及 B 的额外依赖；最终责任和选型待完整门禁 | 同上 |

## 6. 重现命令与制品校验

在 Nebula 根目录执行；两候选 build 目录隔离，不共享 test-classes。

```bash
mvn -B -Dstyle.color=never -pl infrastructure/ai/nebula-ai-core -am -DskipTests install
mvn -B -f tools/agent-runtime-probe/pom.xml -Dstyle.color=never test
mvn -B -f tools/agent-runtime-probe/pom.xml -Dstyle.color=never dependency:tree -DoutputFile=target/candidate-a/dependencies.txt
mvn -B -f tools/agent-runtime-probe/pom.xml -Pcandidate-b -Dstyle.color=never -Dtest=AlibabaCompatibilityProbeTest test
mvn -B -f tools/agent-runtime-probe/pom.xml -Pcandidate-b -Dstyle.color=never dependency:tree -DoutputFile=target/candidate-b/dependencies.txt
```

ai-core 及必要 foundation 本地安装成功，未改其源码，显式跳过它们的测试，不能复用旧 JaCoCo 记录声称本轮测试通过。独立探针 `test` 为 23/0/0/0，`package` 同样通过；由于全部源位于 test，产出空 JAR，不是生产 Agent 制品。B 单测当前仍是构建失败，不改成跳过或绿灯。单独 `compile` 无生产源文件；真实 Java 编译发生在 `testCompile`。

2026-09-06 预算等增量后的独立 `test-compile` 和完整 `test` 通过，当时 A 目录共 68/0/0/0（8 扩展点 + 6 模型桥接 + 16 Schema + 17 预算 + 11 SDK 联合 + 10 取消资源）；随后 `package -DskipTests` 通过，显式跳过重复执行测试。使用上述独立 POM 加 `-o` 离线执行；未重跑 B，也未将其既有错误计入通过数。

同日 §2.5 增量后独立 100 项通过；§2.6 阶段 A 独立编译、全测和打包为 143/0/0/0：扩展 8、桥接 7、Schema 59（原 16 + 新 43）、预算 18、SDK 联合 11、取消资源 10、目录 17、事件 13。23/68/100/143 项均为历史阶段结果。打包显式跳过重复测试；没有发布 Nebula 制品或创建生产 Agent 模块。

§2.7 后 A 独立编译、全测和打包为 175/0/0/0，§2.8 增请求/快照 25 项到 200 项，§2.9 增执行结果 32 项到 232 项，§2.11 增投影 7 项到 239 项，§2.12 增受控 RAG 36 项后当前为 **275/0/0/0**。前述结果均为历史阶段记录；打包跳过已执行的重复测试。未运行生产 reactor 或重新安装依赖，不将本地探针打包当作可发布 Agent 模块。

| JAR | SHA-256 |
|---|---|
| spring-ai-client-chat-2.0.0 | `cb0e199611d1397eec67f8992c0b16a626d316547cf709d483a90d73fc47aeba` |
| spring-ai-alibaba-agent-framework-2.0.0-M1.1 | `8b3d5676ae22eadef77f2e5264b91c06248502fc2d72c91f5015252812c52f07` |
| spring-ai-alibaba-graph-core-2.0.0-M1.1 | `f6a33c1ba0238122e972bb11425c258fb8f8972cc1eca62818a0fa955ad8d491` |
| json-schema-validator-3.0.6 | `f6f727370bbc53de6d1321710b7e90288774042e69e3bb6992d6801048f56800` |
| nebula-ai-core-2.1.1-SNAPSHOT（本轮本地构建） | `b474f39df1553d3c27ec0767ef0f21d8eac2a92995c4d7254c4f9f0eeaa3ee4e` |

官方依据：[Spring AI v2.0.0 源码](https://github.com/spring-projects/spring-ai/blob/v2.0.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.java)、[2.0.0 API](https://docs.spring.io/spring-ai/docs/2.0.0/api/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.html)、[Alibaba 已发布版本](https://repo.maven.apache.org/maven2/com/alibaba/cloud/ai/spring-ai-alibaba-agent-framework/maven-metadata.xml)、[graph-core 精确 POM](https://repo.maven.apache.org/maven2/com/alibaba/cloud/ai/spring-ai-alibaba-graph-core/2.0.0-M1.1/spring-ai-alibaba-graph-core-2.0.0-M1.1.pom)。选型以实际 JAR 与测试为准，不以官网主分支推断已发布 API。
