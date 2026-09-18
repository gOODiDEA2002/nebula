# 依赖文档维护智能体验收记录

基线：`7d37e6d31049854f01c024e2aeb1867d27656f69`。分支：`feature/agent-document-maintenance`。本记录覆盖本地实现与验收，远端合并和制品发布状态以 MR 及其流水线为准。运行说明见 [agent-example README](../../../examples/agent-example/README.md)。

## 结果

真实模型使用 DeepSeek `deepseek-flash`，仅发送虚构 SDK 资料和示例文档。

| 场景 | 结果 | 文件与效果 |
|---|---|---|
| query | ANSWERED | 文件字节不变，无写效果 |
| preview | PROPOSED | 返回 1.4.0 → 1.4.2 差异，文件不变，无写效果 |
| apply | UPDATED | 仅版本行改为 1.4.2，效果 VERIFIED，运行 COMPLETED |
| latest | UNCHANGED | 文件不变，无新增写效果 |
| missing（Orion SDK） | NO_MATCH | 文件不变，无写效果 |

新进程检查通过：重复 init 拒绝覆盖；inspect 能读取持久结果；快照损坏后指定 runId 仍输出独立效果且 runConfirmed=false；reconcile 不重写文档。查询与预览在 CLI 效果序列化修复前通过；修复后重新执行了受影响的 apply 及尚未运行的 latest、missing。

## 构建与兼容

- 提交前再次执行全部 52 模块 reactor verify：BUILD SUCCESS，3509 tests，0 failure/error，3 skipped，用时 159.13 秒；日志 `precommit-verify.log`。

- 主代理独立执行一次包含全部 50 个框架模块和 agent-example 的 reactor verify（含根项目共 52 模块）：BUILD SUCCESS，3508 tests，0 failure/error，3 skipped，用时 153.93 秒。
- 此后只修改示例 CLI 预算、HTTP 输出模式、提示词和效果 JSON 展示；每次运行全部示例回归。最终 8 类、27 tests，0 failure/error/skipped，verify 和可执行 JAR 构建通过。框架源码未再改变。
- 12 份 v1 Schema 字节与基线一致；预编译旧 Descriptor 调用方运行通过；6 份 SIA v1 快照读写及指纹与 2.1.4 基线一致。
- 两次独立只读审查覆盖框架和业务示例，已修复报告中的问题。主代理实际运行发现并修复相对时限与 epoch 混用、工具阶段强制 JSON 输出、CLI 直接序列化 Java effect record 三处入口问题。
- 故障测试覆盖写前准备失败、未知效果禁止重放、取消/超时/投影失败、终态快照提交失败、原子替换失败、文件编码/大小/路径边界及重启核验分支。

## 验证边界

- writer 生命周期测试覆盖抽象受控来源忽略中断，文件锁测试覆盖同 JVM 持锁与恢复互斥；未单独实施真实进程强杀或断电实验。
- 运行快照与效果记录持久化；模型 attempt ledger 仍为进程内示例实现，不能用于生产计费对账。
- 示例只支持独占工作区内的单个 fixture 文档；不提供生产 Web 控制台或通用目录编辑器。

## 制品与记录

可执行制品：`examples/agent-example/target/agent-example-2.1.5-SNAPSHOT.jar`。

SHA-256：`84655a80e51a5743adb4f8dd38fa1d8c99460abc1ade84834b74134e11ad13bb`。

证据目录：`/Users/andy/DevOps/SourceCode/nebula-projects/.agent-document-maintenance-evidence`，包含 final-verify.log、cli-effect-json-verify.log、acceptance-summary.json、兼容性探针结果及 live-acceptance-04/05。

截至本记录耗时约 91.8 分钟；委派实现 1 轮，局部验收修复由主代理完成。真实模型调用及排错合计 23 次、24004 tokens，均有实际 usage；开发代理 token 总量不可获取。
