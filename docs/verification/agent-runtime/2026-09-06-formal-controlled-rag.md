# Nebula 正式受控 RAG 增量验收

2026-09-06，Nebula 基线 `58ebd3f0`，变更未提交。依据：[框架实现文档](../../design/agent-framework-implementation.md) §8.1、NB-06；消费方见 [SIA 实现文档](../../../../../vocoor-projects/source-insight-ai/docs/design/33-sia-agent-integration-implementation.md) §9.1。

本次为正式模块实现，不新增或运行独立探针。结果只证明框架取证与执行桥接，不证明真实索引、来源权限、SIA 接入或线上报告已修复。

## 1. 正式实现

- [RagPipeline](../../../infrastructure/ai/nebula-ai-rag/src/main/java/io/nebula/ai/rag/pipeline/RagPipeline.java) 增加 `retrieveEvidence(RagEvidenceQuery, RagExecutionContext)`；默认实现明确拒绝，不委托旧 query。DefaultRagPipeline 的新入口直接使用受控引擎，不调用普通改写、重排、清洗、提示或答案生成。
- HybridRetrievalEngine 增加显式受控绑定构造器，委托 [ControlledEvidenceRetrieval](../../../infrastructure/ai/nebula-ai-rag/src/main/java/io/nebula/ai/rag/evidence/ControlledEvidenceRetrieval.java)。旧四参构造器、普通调用及既有降级行为保留；两个入口不能互相冒充能力。
- `RagScope` 按键、EQ/IN 与 STRING/BOOLEAN/NUMBER 预检全部来源，范围放在受信上下文而非模型查询。拒绝先于 Trim、工作提交和源调用；不进行字符串化降级或无范围 fallback。
- 返回不可变 `RagEvidenceResult`、逐路 `RagEvidenceRoute` 和 `RetrievalTrace`。保留融合前的不同版本观测，复用真实 RRF，不创建第二套融合算法。融合异常、错误引用、空融合和截止均保留路由材料与显式错误。
- 来源 metadata 仅保留绑定白名单键，再深冻结标准 JSON 值；精确十进制和 null 保留。限制深度、节点、字符串、数值及 UTF-8 JSON 结果字节，拒绝循环、任意对象、非有限数和破损 Unicode。
- `RagAttemptContext.readResponse` 在读取期间限制字节，最多多读一个字节确认超限，并在结束/取消时关闭输入流。真实 HTTP/RPC 适配仍须正确接入该能力或同等网络限制；框架不能自动约束绕过端口的客户端。
- [AgentRagExecutionContexts](../../../infrastructure/ai/nebula-ai-spring/src/main/java/io/nebula/ai/spring/agent/AgentRagExecutionContexts.java) 适配既有 ToolPermit、CancellationSignal 和 BoundedCallScope。RAG 不依赖 Agent 包，桥接不创建第二份预算，也不接管注入资源的关闭责任。

## 2. 端口与资源约束

| 契约 | 本次行为 |
|---|---|
| 查询 | 非空文本最多 4,000 字符，topK 为 1–100；Trim 单变体，无隐式改写、重排或重试 |
| 来源目录 | 1–16 个唯一绑定；声明范围能力、权重、局部 timeout、网络接收字节及 metadata 键 |
| 必需范围 | 1–32 个 AND 条件，IN 内最多 100 个同类型值；缺少范围明确拒绝 |
| 结果字节 | 调用方显式设置每来源上限与总上限；总上限 16 KiB–4 MiB；为逐路 trace 和融合引用预留空间 |
| 来源状态 | OK、EMPTY、SCOPE_REJECTED、TIMED_OUT、FAILED、CANCELLED；不设把全部来源概括为成功的布尔值 |
| 来源计数 | returnedCount=-1 表示未取得合法列表；retainedCount 表示实际保留数；失败不把保留数 0 当成来源空成功 |
| dispatched | 表示已登记实际远端尝试，不是单纯提交工作线程；拒绝时为 false、attempts=0 |
| 取消与截止 | 同一总截止、来源局部截止及真实有界执行；局部超时不取消其他来源，迟到值不参与融合 |
| 资源所有权 | 应用显式注入并关闭 RAG 池；它必须独立于同步等待工具返回的外层池，避免满载互等 |

范围能力声明只是准入条件，不证明底层过滤真正生效。EMPTY 仅说明该次合格查询未返回记录，不证明全业务范围穷尽；SIA 必需来源和负结果规则仍需单独判断。

## 3. 本次测试与结果

测试直接引用正式类：

| 测试类 | 数量 | 主要覆盖 |
|---|---|---|
| ControlledEvidenceRetrievalTest | 28 | 三来源八种能力组合、真实 RRF、范围零调用、无旧降级、源失败/空、迟到/取消、融合错误与普通协作者隔离 |
| RagEvidenceValuesTest | 34 | 类型化 IN、范围冻结、错误目录/请求、精度/null、深冻结、冲突版本、字节临界、网络读取及完整来源状态 |
| AgentRagExecutionContextsTest | 10 | 同一许可的多次实际请求、预留释放、缺许可、局部/父取消、满池、不合作来源、专用内层池及真实 SDK 工具轮提交 |

完整受影响 reactor 的同次 Surefire XML 写入区间为 `2026-09-06T12:15:16.531Z` 至 `2026-09-06T12:15:30.340Z`：

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-foundation | 13 | 278 / 0 / 0 / 0 |
| nebula-ai-core | 1 | 7 / 0 / 0 / 0 |
| nebula-ai-rag | 37 | 361 / 0 / 0 / 0 |
| nebula-ai-agent | 21 | 330 / 0 / 0 / 0 |
| nebula-ai-spring | 14 | 112 / 0 / 0 / 0 |
| 合计 | 86 | 1088 / 0 / 0 / 0 |

其中本次新增 72 项；不把较早的定向执行再相加计数。已执行命令，均退出 0：

```bash
mvn -pl infrastructure/ai/nebula-ai-rag,infrastructure/ai/nebula-ai-spring -am compile -DskipTests -q
mvn -pl infrastructure/ai/nebula-ai-rag,infrastructure/ai/nebula-ai-spring -am test -q
mvn -pl infrastructure/ai/nebula-ai-rag,infrastructure/ai/nebula-ai-spring -am package -DskipTests -q
```

另执行正式 RAG 与桥接定向测试；检查 22 个相关 Java 文件的行尾空白和依赖边界，RAG 不 import Agent/业务或 Spring AI SDK，不引用 verification 探针。已核对受控值类型、入口和桥接类进入 JAR。

当前本地 JAR 的 SHA-256：

```text
nebula-ai-rag-2.1.1-SNAPSHOT.jar
290c82c40df1503e1f4e2433e09448698387093fbaa2b3914bfb8de80dc745ca
nebula-ai-agent-2.1.1-SNAPSHOT.jar
7bdd9fda39adba96c1b6a129bdb6087b40ebd453fd7ff7245c04aa0496742194
nebula-ai-spring-2.1.1-SNAPSHOT.jar
4f1e921877d89dcf5f2be0e64a31c5040dc57afadb9e3fac73990a453ae85281
```

## 4. 未完成与下一步

- SIA 的真实来源能力、索引过滤、服务身份、公开语料目录、网络客户端限制和独立类型 Bean 尚未接入本入口，G-RAG-SCOPE 不标整体通过。
- 未实现生产 MCP 客户端、集中 Agent 自动配置、中性示例及完整 SIA 业务接入；框架历史投影、同参数复用协议和真实成本档案等原待办仍保留。
- SDK 消费测试使用显式来源与模型/存储替身；没有调用生产模型、来源 API、数据库或浏览器，也没有执行生产排空和旧写退役。
- 未创建分支、工作树或新增委派轮次；未 install、commit、push、deploy。普通 RAG 兼容证据来自相关正式模块测试，不等于所有业务应用均已回归。
