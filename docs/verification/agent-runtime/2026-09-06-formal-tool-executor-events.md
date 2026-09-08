# Nebula Agent 正式执行器与事件通道增量验收

2026-09-06，源码基线 `58ebd3f0`，变更未提交。依据：[实现文档](../../design/agent-framework-implementation.md)。前一基础增量的 186 项记录保留为历史，不与本次重复累计。

## 已实现

- 正式工具来源、许可策略、固定绑定、成本计划及版本化白名单投影端口；受信 `AgentExecutionContext` 和不可变 `AgentRunView`。
- `ToolExecutor`：目录/身份/阶段/参数预检、分发前范围拒绝、统一预算、响应身份/绑定/覆盖/实耗核对、输出 Schema 和完整回复限额校验。
- 整轮先按原顺序预留，再串行或并发执行；并发结果按原调用顺序返回，供 Runtime 串行接受和提交。同 invocationId 不重复调用源。
- 每次工具许可独立记录实际远端及子模型消耗；普通关闭保留已分配子许可，强制终止关闭全部子许可并结算未知 usage。上下文不能接入另一账本的许可。
- 局部取消、绝对截止与有界来源池；排队超时清除已取消任务，池关闭取消在执行和排队的 Future。不响应中断的源不能通过新增工作线程突破容量。
- 标准失败不含原始模型/源错误；合法来源失败保留逐路分发状态、结果状态、耗时与来源版本。EMPTY、PARTIAL 和失败分别处理。
- `AgentEvent`、事件 Schema、`AgentEventSink` 与 `RunEventChannel`：准备提交不发布，确认后发送；有界提示队列、重复/乱序识别与快照重读语义。

以上均位于 `infrastructure/ai/nebula-ai-agent/src/main`，测试直接依赖正式类；没有扩建或修改独立探针工程。当前模块为 51 份主 Java 源文件、9 份公共 Schema。

## 验证结果

在 Nebula 根目录依次执行，均退出 0：

```bash
mvn -pl infrastructure/ai/nebula-ai-agent -am compile -DskipTests -q
mvn -pl infrastructure/ai/nebula-ai-agent -am test -q
mvn -pl infrastructure/ai/nebula-ai-agent -am package -DskipTests -q
```

本次最终 Surefire XML：`263 / 0 / 0 / 0`（tests / failures / errors / skipped），共 16 个测试类。相对前一基础增量新增 77 项：逐工具预算 5、工具执行器 39、取消作用域 10、资源池 3、事件通道 13、事件编解码 7。仅统计本模块同次结果，不累计依赖测试或历史探针。

主要反例包括：越权零调用、无效参数、范围拒绝、重复调用 ID、错主体/调用/运行/绑定、虚假 usage、超限模型回复、子模型失败/超时、整轮预留、并发反序完成、调用者中断、批量预检失败释放前序预留、来源部分失败、事件未确认不发布、重复/乱序和发送失败。

本地 JAR：`infrastructure/ai/nebula-ai-agent/target/nebula-ai-agent-2.1.1-SNAPSHOT.jar`。

SHA-256：`602eab0fcc84769ebe048a33343af461db6cf31f2a26c932fe7b9c6d73a1c2e0`。

已核对 JAR 包含执行器、执行上下文、事件通道及全部 9 份 Schema。全部正式模块源码空白检查通过；公开签名检查确认不暴露 Spring AI/Jackson/networknt/SIA 类型。未发布制品，未使用这个浮动 SNAPSHOT 声称消费者已更新。

## 当前边界与下一步

本增量属于 NB-01/02/03/05 的部分实现，不能整体勾选这些工作包。仍需完成：模型/任务策略/存储等端口、唯一 Spring AI Runtime、只读结果复用协议、受信持久提交/恢复、RAG/MCP、自动配置和中性消费示例；随后完成 SIA 六卡、真实工具、事务、API 与页面接线。

事件测试只证明正式通道的本地确认与投递规则，不证明 matching 已经原子提交。来源使用测试中显式构造的适配器；未验证真实 RPC/HTTP/Hy3 的资源释放或服务身份。模型并发上限和真实计量器仍须在模型执行入口落实。

`ToolResultLimitException` 表示完整失败覆盖也无法进入当前模型回复限额；Runtime 必须无模型收尾，不得裁掉主体或无限重试。实际来源取证的同参数去重仍待来源复用字段冻结，重复 invocationId 拒绝不是该能力的替代实现。

本轮未修改 SIA 业务代码，未调用真实模型、来源或数据库，未做浏览器/生产验收；未 install、提交、推送或部署。没有新增实施委派，既有两轮委派上限保持不变。原 C01–C19/R01–R09、真实来源/权限/规模及排空切换条件全部保留，整体目标仍未完成。
