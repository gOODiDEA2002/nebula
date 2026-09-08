# Nebula Agent 正式模块基础增量验收

2026-09-06，源码基线 `58ebd3f0`，变更尚未提交。依据：[实现文档](../../design/agent-framework-implementation.md)。

## 已实现范围

正式 `infrastructure/ai/nebula-ai-agent` 加入根 reactor，包含公共请求/快照/制品、六类执行结果、8 份版本化 Schema、登记与编解码、工具目录以及预算/上下文基础。对应 NB-01 和 NB-02/03 的部分内容，不是完整 Runtime。

目录强制校验输入/输出 Schema，不再接受空校验回调。公开签名不暴露 SDK 或业务类型。数字精度、null、深冻结、重复/尾随 JSON、外部引用、超限及未知字段均有拒绝测试。模型只接收显式数据与同一覆盖摘要，结果上限由绑定传入，不固定为 SIA 数值。空 Purpose 不能借用终稿截止。

旧探针冻结为历史证据，不继续扩建或维护新功能；正式测试直接引用正式类，不导入探针源码。

## 已执行验证

以下命令在 Nebula 根目录执行，均退出 0，范围为 Agent 模块和 Maven 必要依赖：

```bash
mvn -pl infrastructure/ai/nebula-ai-agent -am compile -DskipTests -q
mvn -pl infrastructure/ai/nebula-ai-agent -am test -q
mvn -pl infrastructure/ai/nebula-ai-agent -am package -DskipTests -q
mvn -pl infrastructure/ai/nebula-ai-agent -am verify -q
```

Agent 模块 Surefire 为 `186 / 0 / 0 / 0`（tests / failures / errors / skipped），不累计历史探针或依赖测试。按测试类分别为：预算 19、上下文 7、执行编解码 33、全模块公开边界 2、请求/快照 25、JSON 12、Schema 兼容 16、Schema 公开边界 12、Schema 登记 43、目录 17。

本地 JAR：`infrastructure/ai/nebula-ai-agent/target/nebula-ai-agent-2.1.1-SNAPSHOT.jar`。最终 `verify` 后 SHA-256：`a4a2ec219230b549cd7a4f3a136a7b4156d4dd35a2f5aa84616cff882f53fdea`。已用 `jar tf` 确认正式类和全部 8 份 Schema 在包内；该 JAR 不是已发布的不可变制品。

最终空白检查无错误，25 处本地文档链接与锚点通过。仅检查本次范围，不扩大到无关业务。

## 尚未完成

公共端口与受信执行上下文、工具执行器、Spring AI 唯一驱动、受控 RAG、真实 MCP、持久存储/恢复/事件适配、自动配置和中性示例尚未完成，NB-01–09 不整体勾选。SIA 六卡、真实工具、事务及页面接线尚未实施。

本次未调用真实模型、源接口或数据库，未做浏览器/生产验收；没有 install、deploy、提交、推送或部署 SIA。原 C01–C19/R01–R09、身份范围、规模、排空/旧写退役及回退条件全部保留。

下一步为 NB-01 剩余端口与执行上下文、NB-02 唯一工具执行器，然后接 NB-04 驱动；不能把 Schema 通过等同于来源可信、预算传输接入或业务完成。
