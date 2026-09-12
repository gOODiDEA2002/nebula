# Agent 历史折叠本地验收

本轮新增模型档案 historyRetainedRounds，保留原五参构造默认 0；完整轮次在工具响应/修复后登记，旧轮仅在模型视图折叠，事实和制品保持完整。引用桩由可信工具结果构造，最终请求依旧经过唯一 executor 计量。模型、工具失败诊断保留 runId 和稳定原因，不输出私密异常正文。

主控在任务工作树 d5134d9b 加未提交差异上独立执行 JDK 21、-Pdev、Agent/Spring/RAG/autoconfigure/example 的 -am test：3333 项，0 失败/错误，3 项可选 Stealth 集成跳过；目标 Agent/Spring/自动配置/示例无跳过。旧 2.1.2 JAR 编译的消费者在本轮 2.1.3-SNAPSHOT 下链接成功。仅承诺原构造及访问器，不扩写成全部反射/序列化消费者兼容。

正式运行时脚本网关请求 9829→6546 字节，见[完整载荷](2026-09-12-history-folding.json)。这是本地序列化结果，不是真实模型 token/容量/费用测量。SIA 配套完成 v3 与旧版本持久消费，综合证据见 [SIA 验收](/Users/andy/DevOps/SourceCode/vocoor-projects/sia-agent-framework/docs/verification/agent-framework-foundation/2026-09-12-local-implementation/README.md)。

CI ref 保护 10 个真实 Git 夹具和有效 Maven version 读取通过；GitLab CI Lint 合法。远端 main 仍允许 Maintainer 直推且 MR 未要求流水线成功，必须先按授权补齐。当前未提交或发布；2.1.3-SNAPSHOT 只安装在本轮独立 Maven 仓库，固定版本发布另行执行。
