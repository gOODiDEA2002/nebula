# Nebula Agent 正式恢复与容量增量验收

2026-09-06，Nebula 基线 `58ebd3f0`；变更未提交。依据：[框架实现文档](../../design/agent-framework-implementation.md)。本记录只证明正式框架的当前增量，不证明 SIA 持久服务或生产恢复已完成。

## 1. 已实现

- `AgentRunRecovery`、`AgentRecoveryStore`、原版本策略端口和 `DefaultAgentRunRecovery`：读取完整快照，用数据库观察时间检查租约与运行截止均过期；存储事务再次核验并执行 CAS。只确定性结束，不接管或重跑模型/工具。
- 恢复保留原输入、状态、目录、预算、实体、制品及时间。原版本不存在、策略结果无效、仅有框架收据不能被包装为有效部分业务成果；注册服务故障不等于版本不存在。
- 提交响应丢失后核对完整快照摘要及持久事件，不重复执行策略或写入；恢复事件仅在确认后发布。投递失败不改持久终态。
- `RecoveryView/RecoveryDecision/RecoveryResult` 和三份版本化 Schema 进入正式协议，共 12 份公共 Schema。嵌套快照沿用原协议，精确数值与业务 null 不被删改。
- `StorageCallScope` 将普通提交和恢复提交的有界调用统一；业务取消不占用或取消剩余提交许可，底层调用仍受提交截止限制。
- `SnapshotCapacity` 为初始化、工具整批收据、状态更新及拒绝记录检查联合上限，并预留最小终态收据。考虑制品数量、完整快照、单 payload、元数据数值增长和 JSON 转义上界。
- Runtime 使用 `SNAPSHOT_LIMIT` 明确容量故障。已接受状态不回删，更新先暂存验证；终态可消耗预留。业务收尾仍超限时只提交紧凑 FAILED/CANCELLED，不重复模型或策略；未执行工具的容量拒绝仍计提议次数，远端计数为零。

## 2. 反例与修正

恢复测试初版的 JSON 篡改器未开启精确数字，修改时破坏输入摘要，导致篡改操作抛错后原提交仍可确认。修正夹具并增加修改前的完整 round-trip 断言；不通过降低生产摘要校验使测试通过。

容量自检发现，允许的元数据字符经 JSON 转义可占每字符六字节，不能按中文 UTF-8 字节估算。预留改用最坏转义长度，新增距离 4 MiB 上限仅 2,000 字节的拒绝反例。

## 3. 本次验证

在 Nebula 根目录，最新代码依次执行且全部退出 0：

```bash
mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring -am compile -DskipTests -q
mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring -am test -q
mvn -pl infrastructure/ai/nebula-ai-agent,infrastructure/ai/nebula-ai-spring -am package -DskipTests -q
```

最后同次完整回归的 Surefire XML 更新时间为 2026-09-06 11:32:43–11:32:55 UTC；不累加此前定向测试。

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-ai-agent | 21 | 330 / 0 / 0 / 0 |
| nebula-ai-spring | 13 | 102 / 0 / 0 / 0 |
| nebula-foundation | 13 | 278 / 0 / 0 / 0 |
| nebula-ai-core | 1 | 7 / 0 / 0 / 0 |
| nebula-ai-rag | 35 | 299 / 0 / 0 / 0 |
| 合计 | 83 | 1016 / 0 / 0 / 0 |

直接影响的 Agent/Spring 共 432 项。本增量新增 61 项：恢复行为 33、恢复协议 16、容量边界 4、SDK 容量流程 8。恢复涵盖双过期四组合、CREATED 崩溃、五终态、身份/版本/CAS、确认丢失、完整载荷与事件篡改、原预算保留和投递失败；容量涵盖初始准入、整批拒绝、更新原子性、终态用尽预留、拒绝记录超限及取消竞争。

已检查 120 个相关 Java/JSON 文件行尾空白，公开签名架构测试通过。JAR 中包含正式恢复端口/实现、StorageCallScope、SnapshotCapacity 和 12 份公共 Schema。

| 本地制品 | SHA-256 |
|---|---|
| `infrastructure/ai/nebula-ai-agent/target/nebula-ai-agent-2.1.1-SNAPSHOT.jar` | `7bdd9fda39adba96c1b6a129bdb6087b40ebd453fd7ff7245c04aa0496742194` |
| `infrastructure/ai/nebula-ai-spring/target/nebula-ai-spring-2.1.1-SNAPSHOT.jar` | `5a464b69a47a26ca31c75989881b65cba8888cd82ef0e8d36ce8df4419cf1ccb` |

## 4. 仍未完成

- 恢复存储使用显式内存事务替身，不是 MySQL/RPC 授权、扫描器、真实续租或 OS 进程故障验收；SIA 需要实现对应端口。
- 容量预留证明当前固定协议的可控失败，不证明所有业务规模能完成，也不解决崩溃窗口未提交的实际尝试账本。接收失败的内容不能宣称已持久保存。
- 上下文历史联合投影、同参数只读复用的追踪协议、工具级 SCOPE_REJECTED 冻结、真实模型 Token 上界仍未完成。
- 受控 RAG 正式迁移、可选真实 MCP、自动配置、资源装配、中性示例及全部 SIA 业务接入仍需继续实现和验收。

没有修改 SIA 业务代码、扩建独立探针、新建分支或工作树、install、提交、推送、部署或调用真实模型/来源。本轮新增实施委派 0 次。完整目标与 R01–R09、C01–C19、发布门槛保持不变，不将 NB-01–09 或 SIA 工作包整体标为完成。
