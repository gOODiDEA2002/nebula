# Nebula Agent 启动装配增量验收

2026-09-06，Nebula 基线 `58ebd3f0`，变更未提交。对应 [框架实现文档](../../design/agent-framework-implementation.md) §9 / NB-08；应用接入见 [模块说明](../../../infrastructure/ai/nebula-ai-agent/README.md)。

结论：正式自动配置、资源生命周期和容器内中性运行验证通过。完整指标、MCP 客户端、框架余项和 SIA 真实接入仍未完成；不把本增量称为 NB-01–09 或整体业务验收通过。

## 1. 正式实现与问题修正

- AgentAutoConfiguration 在集中 imports 文件中注册一次；Agent 依赖为 optional。默认关闭时仅绑定纯属性并检查开关写法，不创建执行池或要求业务端口。
- 可选类型隔离在 AgentRuntimeConfiguration；显式启用却缺 Agent、Spring 适配、ToolCallingAdvisor 或 Schema 校验库时明确失败。RAG 未启用不要求其类，启用独立 RAG 池才增加依赖检查。
- 应用显式提供七类唯一端口：任务解析器、模型 Gateway、输入计量器、普通与恢复 store、恢复策略解析器、事件 sink。没有缺省内存 store 或模型传输替代；重复端口有 Primary 仍失败。
- 只装配单一 SpringAiAgentRuntime、AgentModelExecutor 和 DefaultAgentRunRecovery。模型执行器不依赖任务注册器，允许业务工具反向使用同一模型执行器而不形成装配循环。
- 模型、外层来源和可选 RAG 使用不同有界池；外部同名池可替换，错误共用或已经关闭会被拒绝。正常关闭及启动失败均释放框架自建池，取消已排队工作；外部共享资源的销毁由应用明确配置。
- 独立 RAG 开关只创建资源，不增加全局 Retriever/RagPipeline。与普通 RAG 同容器启用时，原管线与检索器对象保持一致。

新反例实际发现：Spring 属性绑定接受 `enabled=yes/on/1`，但条件配置没有进入启用路径，导致应用成功启动却不存在 Runtime。外层无可选类型依赖的检查现只接受 true/false，明确拒绝这些别名；RAG 开关同样处理。此次新增测试的包导入、预算快照访问层级及检索器名称预期也已按正式代码修正。

Spring Boot 4.1.0 的条件装配约定通过 Context7 核对 [官方对应版本文档](https://github.com/spring-projects/spring-boot/blob/v4.1.0/documentation/spring-boot-docs/src/docs/antora/modules/reference/pages/features/developing-auto-configuration.adoc)，实际行为以正式配置的 FilteredClassLoader 和 ApplicationContextRunner 测试为准。

## 2. 本次测试

同一次最终 Maven 执行的 Surefire XML 写入区间为 `2026-09-06T12:52:30.073Z` 至 `2026-09-06T12:52:37.811Z`，12 个 AI 自动配置 suite，共 **128 / 0 / 0 / 0**（tests / failures / errors / skipped）。

| 范围 | 数量 | 主要断言 |
|---|---|---|
| AgentAutoConfigurationTest | 59 | 关闭、缺类、七端口缺失/歧义、唯一内核、严格属性、有界资源、失败与正常关闭、应用资源所有权、无装配环、普通 RAG 共存、注册唯一 |
| AgentAutoConfigurationRuntimeTest | 1 | 容器创建的真实 SDK Runtime：模型发送晚于 begin，提交先于事件，完整快照读回，usage 核销，同消息读取不再次调用模型 |
| 既有普通 AI/RAG 自动配置 | 68 | AI 参数、向量提供方、Chroma、RAG 基础/索引/状态/变换/重排/搜索配置回归 |

新增 60 项，直接引用正式模块。中性运行的模型、业务策略和 store 是显式测试端口；没有调用真实聊天模型，不证明 SIA 报告、真实数据库或来源权限正确。

已执行命令均最终退出 0，测试成功后才打包：

```bash
mvn -pl autoconfigure/nebula-autoconfigure -am compile -DskipTests -q
mvn -pl autoconfigure/nebula-autoconfigure -am test -Dtest=AgentAutoConfigurationTest,AgentAutoConfigurationRuntimeTest,AIAutoConfigurationOptionsTest,AIVectorStoreProviderConditionTest,CustomChromaVectorStoreTest,RagAutoConfigurationConditionTest,RagIndexingConditionTest,RagIndexingStateGuardTest,RagR4ConditionTest,RagReindexConditionTest,RagSearchRetrieverConditionTest,RagTransformConditionTest -Dsurefire.failIfNoSpecifiedTests=false -q
mvn -pl autoconfigure/nebula-autoconfigure -am package -DskipTests -q
```

测试选择器只运行上述自动配置范围；`-am` 编译和打包其依赖，不表示所有依赖模块的测试本轮全部重跑。此前受控 RAG 的 1088 项不计入本次结果。故障注入的启动 WARN 属于反例；既有向量配置测试中的连接/版本检查告警不作为生产服务健康证明。

## 3. 制品与检查

已核对 `nebula-autoconfigure-2.1.1-SNAPSHOT.jar` 包含三份 Agent 主类、Properties 的三个嵌套类和唯一自动配置注册。SHA-256：

```text
a2bff548621e4584108975412fcca9eecd4b14df0c1e53b144f0ad813a5dafd2
```

已检查 5 个相关 Java 文件的行尾空白、业务/探针依赖与调试输出，外层配置不 import 可选 Agent/SDK 类型；两仓相关 diff 检查通过。6 份实现/接入/任务/证据文档的 68 个本地链接、28 个锚点、围栏与 JSON 示例检查通过。

固定测试类、源码、属性、说明与证据同批检查；部署前仍需冻结不可变制品坐标和完整消费组合，不能只依赖 SNAPSHOT 名称。本次未 install、commit、push 或 deploy，没有分支/工作树、新探针或新增委派。

## 4. 剩余范围

- NB-08 全套 Micrometer 指标未实现；当前事件失败日志不是 run/model/tool/commit 及预算指标。
- 真实 MCP 客户端、上下文联合投影、同参数复用协议和完整框架交付仍按原工作包继续。
- SIA 尚需真实 Hy3 计量档案、七类应用端口、六卡工具与证据、受控 RAG 来源映射、matching 事务和页面接入；本次只同步交接文档与实施记录，未修改 SIA 业务代码。
- 生产来源/权限、旧任务排空、旧回写关闭、历史只读及回退演练未执行。完整目标保持进行中。
