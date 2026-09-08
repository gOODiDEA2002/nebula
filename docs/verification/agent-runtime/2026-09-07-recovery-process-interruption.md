# Nebula Agent 真实进程中断恢复与 begin 窗口验收（NB-05）

2026-09-07，源码基线 `58ebd3f0`，变更未提交。依据：[实现文档](../../design/agent-framework-implementation.md) §7、§7.2、§7.3，SIA 任务清单 N3。消费方：SIA `source-insight-llm`（S2 持久适配）。

## 1. 决定

- 进程级中断用真实子 JVM 验证，不再用「存储替身在提交后抛异常」代替。子进程被 SIGKILL 后，父进程只凭磁盘上的已提交快照与尝试账本恢复。
- 恢复不注入模型或工具，验收证据是账本前后逐字节相同、策略解析器只收到原版本、终态快照除 revision/status/reasonCode/eventSequence 外与中断前逐字段相等。
- 实现文档 §7 要求的三个持久化窗口补齐前两个缺口：初始快照保存失败（`BEGIN_UNCONFIRMED`）与确认载荷被篡改（`BEGIN_ACK_MISMATCH`），终稿提交后响应丢失已由既有用例覆盖。
- 生产容量与历史策略以规则表归档到 §7.3（信封 4,194,304 字节、目录/制品 128、实体 2,000；终态幂等键保留、活跃运行引用的策略版本保留、open 账本记录不得归零、未知 schemaVersion 拒绝）。

## 2. 变更文件

| 位置 | 变更 |
|---|---|
| spring 测试 `agent/FileRunStore.java` | 新增。实现 `AgentRunStore` + `AgentRecoveryStore`，快照与事件同文件、原子改名替换；数据库观察时间由构造方提供 |
| spring 测试 `agent/FileAttemptLedger.java` | 新增。`opened`/`settled` 同步落盘（`SYNC`），父进程可读 |
| spring 测试 `agent/InterruptedRunMain.java` | 新增。子进程入口：第二次模型请求已登记账本、未发送时写标记并 `LockSupport.park` |
| spring 测试 `agent/ProcessInterruptionRecoveryTest.java` | 新增。`ProcessBuilder` 启动子 JVM、等标记、`destroyForcibly`，随后验证快照、账本、`RUN_ALREADY_ACTIVE`、三段过期判定、恢复终态与重复恢复/重复消息 |
| spring 测试 `SpringAiAgentRuntimeTest.java` | `Store` 加 `failBegin`/`damagedBegin`；`Fixture` 加 `storeOverride`/`ledgerOverride`/`modelTimeout` 供子进程复用；新增两个 begin 窗口用例 |
| 实现文档 §7.2、§7.3 | 进程中断验收说明、容量与历史策略规则表 |

主代码无改动：本轮只补验证与文档，运行时与恢复逻辑保持 N1/N2 冻结后的行为。

## 3. 用例与断言

| 场景 | 测试 | 断言 |
|---|---|---|
| 真实进程中断 | `ProcessInterruptionRecoveryTest.aForciblyKilledRunIsFinalizedFromItsCommittedRoundWithoutAnyModelOrToolCall` | 子进程被杀后快照 RUNNING/revision 1，含 RESULT 制品与工具收据，remote=1、models=1；账本 `OPENED, SETTLED(15, ACTUAL), OPENED(1000)`，第二条尝试无 settled |
| 不接管续跑 | 同上 | 重发同一消息抛 `RUN_ALREADY_ACTIVE`，模型/工具调用 0，无新提交 |
| 双重过期（真实时间戳） | 同上 | observedAt=当前 → NOOP；observedAt=runDeadline（早于 leaseUntil）→ NOOP；observedAt=leaseUntil → FINALIZED |
| 按原版本恢复且不调用模型 | 同上 | 终态 PARTIAL/RUN_EXPIRED、revision 2；policy/request/catalog/budget/state/artifacts/entities/lease/deadline 与中断前相等；解析器只收到原 `TaskPolicyVersion`；账本文件恢复前后相同；一条 SNAPSHOT_COMMITTED(2, PARTIAL) 事件 |
| 终态后只读 | 同上 | 再次 `markExpired` NOOP 且提交计数仍为 1；重复消息 `reused=true` 返回同一终态，模型/工具 0 |
| 初始快照保存失败 | `SpringAiAgentRuntimeTest.anUnconfirmedInitialSnapshotStopsBeforeAnyModelOrToolCall` | `BEGIN_UNCONFIRMED`；begin 1 次、commit 0 次、无快照、模型/工具 0、无事件 |
| begin 确认载荷被篡改 | `SpringAiAgentRuntimeTest.aTamperedBeginAcknowledgementIsRejectedBeforeTheSdkLoopStarts` | `BEGIN_ACK_MISMATCH`；存储仍是 CREATED 初始快照、commit 0 次、模型/工具 0、无事件 |
| lease/deadline 四组合（既有） | `DefaultAgentRunRecoveryTest.bothLeaseAndDeadlineMustExpireAgainstDatabaseTime` | `observedAt == leaseUntil == runDeadline` 的 true/true 组合即边界相等用例，`!isAfter` 判定为过期；其余三组 NOOP 且不解析策略、不提交 |
| CREATED 崩溃、五终态、身份/版本、确认丢失、篡改（既有） | `DefaultAgentRunRecoveryTest` 其余用例 | 未改动，本轮回归通过 |

## 4. 执行结果

`JAVA_HOME` 取 Java 21，命令 `mvn -q -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring,infrastructure/ai/nebula-ai-rag,autoconfigure/nebula-autoconfigure -am test`，退出 0。同次 Surefire XML 写入区间 `2026-09-07T09:02:15Z` 至 `2026-09-07T09:02:53Z`：

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-ai-agent | 21 | 350 / 0 / 0 / 0 |
| nebula-ai-spring | 15 | 115 / 0 / 0 / 0 |
| nebula-ai-rag | 37 | 361 / 0 / 0 / 0 |
| nebula-autoconfigure | 33 | 198 / 0 / 0 / 0 |

spring 模块较 N2 增加 3 项（进程中断 1、begin 窗口 2）。进程中断用例耗时 0.56 秒；子进程留下的账本原文：

```
OPENED	<attempt-1>	1000
SETTLED	<attempt-1>	15	ACTUAL
OPENED	<attempt-2>	1000
```

## 5. 反例与修正

- 子进程若沿用测试档案的 2 秒模型超时，可能在父进程杀死它之前先按 `MODEL_FAILED` 收尾，使用例退化为普通失败路径；`Fixture` 增加 `modelTimeout` 字段，子进程改为 30 分钟（档案准入上限内）。
- 一轮工具调用后只有框架收据制品，PARTIAL 决定会被恢复改写为 `FAILED/RECOVERY_ARTIFACT_REQUIRED`；子进程初始状态带一个业务 `RESULT` 制品，使「保留旧制品的 PARTIAL」路径真实发生，而不是放松制品要求。
- 子进程类路径取 `surefire.test.class.path`，回退 `java.class.path`；Surefire 默认用 manifest-only 启动 jar，直接取后者会导致子进程找不到测试类。

## 6. 边界

- 子进程是本机 JVM，被 `destroyForcibly` 杀死；未验证机器断电或文件系统丢写，文件存储的原子性依赖 `ATOMIC_MOVE`。生产数据库授权、过期扫描与同事务保证归 SIA S2。
- 测试临时目录留在系统临时目录下不自动清理，便于失败时取证；每次运行约 3 个小文件。
- 未 install、commit、push、deploy；未新建分支或工作树；未新增委派轮次。
