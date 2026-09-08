# Nebula Agent MCP 客户端验收（NB-07 / N5）

2026-09-08，源码基线 `58ebd3f0`，变更未提交。依据：[实现文档](../../design/agent-framework-implementation.md) §8.2，SIA 任务清单 N5。消费方：SIA `source-insight-llm`（默认关闭，本轮不启用）。

## 1. 决定

- 依赖只取 `org.springframework.ai:spring-ai-mcp`（optional），它由 Spring AI BOM 管版本并传递 MCP Java SDK，本身不带自动配置。不用 `spring-ai-starter-mcp-client-*`：那套 starter 会把远端工具直接注册成可调用的 ToolCallback，与 §8.2「目录发现不能自动暴露工具」直接冲突。
- 发现与调用分离。`connect()` 才建连并一次冻结目录；构造函数不建连，因为「配置了服务器」不等于「已获准受理任务」。冻结后运行期远端目录变化（新增、下线、schema 改动）都不改写本次快照，模型在同一次运行里看到的工具集合不变。
- 远端工具只有同时满足「显式登记」「远端确实声明」「远端 inputSchema 与登记值逐字一致」才进入快照；其余记入 `rejected`，不暴露也不可调用。映射版本随登记固定，作为来源版本进入观测。
- 纯文本结果只由已登记的 `McpResultMapper` 解释成受控视图，没有原文直通的缺省实现；映射失败是显式错误码，不是空成功。
- 远端调用经 `McpAgentToolSource` 走既有 `ToolExecutor`：远端尝试计入同一 `ToolPermit`，与本地工具共用执行器、预算、超时与取消语义，不另建一条执行路径。
- 反向请求策略沿用已冻结的 `McpReverseRequestPolicy`：握手声明的 `ClientCapabilities` 全空，不注册任何反向回调，`sampling/createMessage`、`elicitation/create`、`roots/list` 一律 METHOD_NOT_FOUND + `MCP_REVERSE_REQUEST_UNSUPPORTED`，只回显请求 id；`ping` 不算反向请求。
- 令牌由应用的 `McpCredentialProvider` 解析，只在传输层写入一次 `Authorization` 头，不进入工具参数、事件载荷、结果视图与普通日志。
- 首版不登记资源解释器，`listResources`/`readResource` 显式拒绝（`MCP_RESOURCE_NOT_SUPPORTED`），避免未经解释的资源正文成为事实。
- 装配沿用已有开关 `nebula.ai.mcp.client.enabled`（默认 false）。服务器地址不再从配置文件读取，改由应用提供唯一一个 `McpServerRegistration` Bean；旧的 `nebula.ai.mcp.client.server-url` 若被设置即启动失败，而不是静默忽略。

## 2. 变更文件

| 位置 | 变更 |
|---|---|
| spring `mcp/SpringAIMcpClientService.java` | 重写。真实同步客户端：连接冻结目录、受控调用、显式拒绝、幂等关闭；中性端口方法接到同一条受控路径 |
| spring `mcp/McpServerRegistration.java` | 新增。显式登记且获准的服务器：地址、MCP 路径、超时、工具清单；标识长度上界保证目录版本合法 |
| spring `mcp/McpToolRegistration.java` | 新增。登记的远端工具：toolId、远端名、固定 inputSchema、结果映射器（映射版本即来源版本） |
| spring `mcp/McpDirectorySnapshot.java` | 新增。单次连接冻结的目录：暴露集合、拒绝原因、由服务器标识与映射版本派生的目录版本 |
| spring `mcp/McpResultMapper.java`、`McpRemoteResult.java` | 新增。远端文本/结构化结果与受控视图之间的唯一解释入口 |
| spring `mcp/McpSubjects.java` | 新增。从工具参数解析主体清单，供计划与逐主体状态使用 |
| spring `mcp/McpCredentialProvider.java` | 新增。令牌解析入口，`none()` 表示显式无凭证 |
| spring `mcp/McpClientException.java`、`McpErrorCodes.java` | 新增。只携带稳定错误码的失败信号与 12 个码常量 |
| spring `mcp/McpReverseRequestPolicy.java` | 新增。固定反向请求策略：空能力声明、拒绝码与拒绝响应构造 |
| spring `mcp/McpAgentToolSource.java` | 新增。AgentToolSource 适配：按冻结目录发现、计划器判范围、调用计入 ToolPermit、失败按来源语义收敛 |
| spring `pom.xml` | 新增 optional `spring-ai-mcp`；测试域新增 `tomcat-embed-core`（跑本地真实 MCP Server） |
| autoconfigure `ai/AIAutoConfiguration.java` | 替换占位 Bean：`@ConditionalOnClass` 缺类降级、要求唯一登记、拒绝配置文件地址、`destroyMethod="close"`；新增装配检查拒绝多实现 |
| autoconfigure `pom.xml` | 新增 optional `spring-ai-mcp` |
| spring 测试 `mcp/LocalMcpTestServer.java` | 新增。内嵌 Tomcat + `HttpServletStreamableServerTransportProvider` 的真实 MCP Server，可增删工具、计数请求、捕获授权头 |
| spring 测试 `mcp/SpringAIMcpClientServiceTest.java` | 新增 17 例，全部跑真实 JSON-RPC over HTTP |
| spring 测试 `mcp/McpAgentToolSourceTest.java` | 新增 9 例，驱动真实 `ToolExecutor` 与 `ExecutionBudget` |
| autoconfigure 测试 `ai/McpClientAutoConfigurationTest.java` | 新增 10 例，覆盖装配五类场景 |
| 实现文档 §1.2 迁移表、§8.2；agent `README.md` | 删除「MCP Client 仍有占位路径」「真实客户端仍按工作包交付」的旧表述，改写为已落地的行为与开关 |

`McpClientService` 中性端口签名未改，`McpToolAdapter` 与 MCP Server 侧未受影响。

## 3. 用例与断言

| 场景 | 测试 | 断言 |
|---|---|---|
| 连接与真实调用 | `SpringAIMcpClientServiceTest.connectsFreezesDirectoryAndCallsRealServer` | 本地真实 Server 上冻结目录只含登记工具，`call` 返回映射后的视图，重复 `connect()` 返回同一份快照 |
| 未获准服务器 | 同类 `rejectsUnapprovedServerWithoutAnyRemoteCall` | 抛 `MCP_SERVER_NOT_APPROVED`，服务端请求计数为 0 |
| 未连接 | 同类 `unconnectedClientRefusesDirectoryAndCallsWithoutRemoteRequests` | 目录与调用都抛 `MCP_NOT_CONNECTED`，零远端请求 |
| 远端多出工具 | 同类 `doesNotExposeUnregisteredRemoteToolsAndRefusesCallingThem` | 未登记工具不进快照，调用抛 `MCP_TOOL_NOT_REGISTERED` |
| schema 漂移 | 同类 `rejectsRegisteredToolWhenRemoteSchemaDiffers` | 登记但 schema 不一致的工具记 `MCP_SCHEMA_MISMATCH`，不暴露 |
| 远端缺工具 | 同类 `rejectsRegisteredToolMissingOnRemote` | 记 `MCP_TOOL_ABSENT`，不暴露 |
| 目录变更 | 同类 `runtimeDirectoryChangesDoNotRewriteTheFrozenSnapshot` | 连接后服务端增删工具：快照与目录版本不变，新工具不可调用，已下线工具的调用是显式远端失败 |
| 远端报错 | 同类 `remoteToolErrorNeverBecomesEmptySuccess` | `isError=true` 抛 `MCP_REMOTE_TOOL_ERROR`，不返回空视图 |
| 映射失败 | 同类 `mappingFailureIsExplicitAndRemoteTextNeverBecomesFactDirectly` | 抛 `MCP_MAPPING_FAILED`；远端原文不出现在结果里 |
| 断线 | 同类 `disconnectedServerFailsExplicitlyInsteadOfReturningEmpty` | 服务端停机后调用抛 `MCP_REMOTE_CALL_FAILED` |
| 关闭 | 同类 `closeIsIdempotentAndCallsAfterCloseFailExplicitly` | 重复关闭无副作用，关闭后调用抛 `MCP_CLOSED` |
| 关闭边界 | 同类 `externallyInjectedClientIsNotClosedByTheFramework` | 框架关闭后外部注入的客户端仍可用 |
| 凭据 | 同类 `credentialGoesToAuthorizationHeaderOnlyAndNeverIntoResultsOrLogs` | 令牌只出现在服务端收到的 Authorization 头；结果视图与 ROOT DEBUG 日志中均无该串 |
| 反向请求 | 同类 `reverseRequestsAreNotOfferedAndAreRefusedAtRuntime` | 服务端看到的客户端能力 sampling/elicitation/roots 均为 null，`createMessage` 未被受理 |
| 资源 | 同类 `resourcesAreRefusedBecauseNoRegisteredInterpreterExists` | `listResources`/`readResource` 抛 `MCP_RESOURCE_NOT_SUPPORTED` |
| 中性端口 | 同类 `neutralPortExposesOnlyFrozenToolsAndRoutesThroughTheControlledPath` | `listTools`/`callTool` 只见冻结工具，且走同一受控 `call` |
| 登记校验 | 同类 `invalidRegistrationsAreRefusedBeforeAnyConnection` | 空标识、非法路径、越界超时、重复工具在建连前即 `MCP_INVALID_REGISTRATION` |
| 执行器一致 | `McpAgentToolSourceTest.remoteToolRunsThroughTheSameExecutorBudgetAndProjection` | 状态 OK、模型视图为映射结果、`usage.remoteRequests=1`、预算远端计数 1、预留归零、trace 的 sourceVersion 为目录版本 |
| 超范围 | 同类 `outOfScopeCallIsRejectedBeforeAnyRemoteRequest` | 结果 `SCOPE_REJECTED`，服务端请求计数为 0 |
| 已关闭 | 同类 `closedClientFailsExplicitlyWithoutRemoteUsage` | FAILED + `SOURCE_REPORTED_FAILURE`，远端用量为 0，模型视图为空 |
| 目录拒绝 | 同类 `toolRejectedByTheFrozenDirectoryCannotBeCalled` | 被冻结目录拒绝的工具不出现在 discover，调用不发起远端请求 |
| 远端失败 | 同类 `remoteFailureIsNeverReportedAsEmptySuccess` | FAILED、覆盖不完整、`remoteRequests=1`（已分发） |
| 预算耗尽 | 同类 `exhaustedRemoteBudgetStopsTheCallBeforeTheRemoteRequest` | FAILED + `REMOTE_LIMIT`，零远端请求 |
| 发现范围 | 同类 `discoveryOnlyExposesFrozenRegisteredToolsAndIgnoresRuntimeAdditions` | 运行期服务端新增工具不进入 discover |
| 绑定校验 | 同类 `unregisteredBindingIsRefusedWhenBuildingThePlanner` | 未登记 toolId 的计划器构造即拒绝；远端成本下界校验生效 |
| 映射版本 | 同类 `mapperVersionIsPinnedByTheRegistration` | 映射版本随登记固定 |
| 默认关闭 | `McpClientAutoConfigurationTest.disabledByDefaultRegistersNoClient` | 不写开关时既无 `McpClientService` 也无装配检查 Bean |
| 显式开启 | 同类 `enabledWithSingleRegistrationBuildsRealClientWithoutConnecting` | 装配出 `SpringAIMcpClientService`；启动阶段不建连，未连接前调用抛 `MCP_NOT_CONNECTED` |
| 缺登记 / 多登记 | 同类 `enabledWithoutRegistrationFailsStartup`、`multipleRegistrationsFailStartup` | 启动失败于 `MCP_SINGLE_REGISTRATION_REQUIRED: count=0 / count=2` |
| 配置地址 | 同类 `configuredServerUrlFailsStartup` | 设置 `server-url` 即 `MCP_CLIENT_URL_NOT_SUPPORTED`，不静默忽略 |
| 缺类降级 | 同类 `sdkClassAbsentStartsWithoutClient` | 过滤 `McpSyncClient` 类后上下文照常启动，无客户端 Bean |
| 多实现 | 同类 `applicationClientBeanTakesPrecedence`、`duplicateClientBeansFailStartup` | 应用自带 Bean 时框架让位；两个候选（含 Primary）启动失败于 `MCP_SINGLE_CLIENT_REQUIRED: count=2` |
| 关闭资源 | 同类 `contextCloseClosesFrameworkOwnedClient` | 上下文关闭后该客户端的调用抛 `MCP_CLOSED` |
| 凭证可选 | 同类 `credentialProviderIsOptionalAndApplicationSuppliedWhenPresent` | 应用提供的凭证提供者被采纳；装配阶段不读取令牌 |

测试用的 MCP Server 是内嵌 Tomcat 上的真实 `McpSyncServer`（Streamable HTTP），客户端走真实 JSON-RPC，不是 mock 桩。

## 4. 执行结果

四模块 reactor（`infrastructure/ai/nebula-ai-agent,nebula-ai-spring,nebula-ai-rag,autoconfigure/nebula-autoconfigure`）全量，统计前已删除旧 Surefire XML，退出码 0，XML 写入区间 `09:11:55` 至 `09:13:15`：

| 模块 | 测试类 | tests / failures / errors / skipped |
|---|---|---|
| nebula-ai-agent | 22 | 367 / 0 / 0 / 0 |
| nebula-ai-spring | 18 | 151 / 0 / 0 / 0（+26） |
| nebula-ai-rag | 38 | 1,729 / 0 / 0 / 0 |
| nebula-autoconfigure | 35 | 217 / 0 / 0 / 0（+10） |

数字取自各模块 `target/surefire-reports/TEST-*.xml` 根节点属性求和，不是日志行统计。

## 5. 反例与修正

每处防护都做了反向构造：删掉防护后跑对应测试类，确认立刻失败，再还原。以下为实测结果（均为独立执行，还原后与基线逐字节一致）。

| 去掉的防护 | 立即失败的用例 |
|---|---|
| `connect()` 的 `approved` 判定 | `rejectsUnapprovedServerWithoutAnyRemoteCall` |
| 冻结目录的 schema 逐字比对 | `rejectsRegisteredToolWhenRemoteSchemaDiffers` |
| `connect()` 复用已冻结快照 | `connectsFreezesDirectoryAndCallsRealServer` |
| `directory()` 返回冻结快照（改为每次向远端重新发现） | `runtimeDirectoryChangesDoNotRewriteTheFrozenSnapshot`、`disconnectedServerFailsExplicitlyInsteadOfReturningEmpty`、`doesNotExposeUnregisteredRemoteToolsAndRefusesCallingThem`、`rejectsRegisteredToolWhenRemoteSchemaDiffers` |
| `directory()` 的 `closed` 判定 | `closeIsIdempotentAndCallsAfterCloseFailExplicitly` |
| `close()` 的 `ownsClient` 判定 | `externallyInjectedClientIsNotClosedByTheFramework` |
| 空 `ClientCapabilities`（改为声明 sampling） | `reverseRequestsAreNotOfferedAndAreRefusedAtRuntime` |
| 计划器的范围判定（恒 true） | `outOfScopeCallIsRejectedBeforeAnyRemoteRequest` |
| `invoke()` 调用前的 `exposes` 判定 | `toolRejectedByTheFrozenDirectoryCannotBeCalled` |
| `discover()` 只暴露冻结工具的过滤 | `toolRejectedByTheFrozenDirectoryCannotBeCalled` |
| 装配的唯一登记校验 | `enabledWithoutRegistrationFailsStartup`、`multipleRegistrationsFailStartup` |
| 装配对 `server-url` 的拒绝 | `configuredServerUrlFailsStartup` |
| 装配检查的多实现拒绝 | `duplicateClientBeansFailStartup` |
| Bean 上的 `@ConditionalOnClass` | `sdkClassAbsentStartsWithoutClient` |
| Bean 的关闭动作（`destroyMethod=""`） | `contextCloseClosesFrameworkOwnedClient` |

两点需要记录，不能算「每条防护各有一条专属用例」：

- `discover()` 的过滤与 `invoke()` 的 `exposes` 判定由同一条用例 `toolRejectedByTheFrozenDirectoryCannotBeCalled` 同时钉住（该用例既断言 discover 为空，也断言调用不发起远端请求）。单独去掉任一处都会让它失败，已分别实测。
- `destroyMethod = "close"` 是显式声明；即使删掉该属性，Spring 仍会按 `close()` 方法名推断销毁方法，因此「删属性」不会让用例失败。反向构造改为把销毁动作彻底关掉（`destroyMethod = ""`），此时 `contextCloseClosesFrameworkOwnedClient` 立即失败，说明该用例守的是真实的关闭行为而不是注解写法。

过程中的一处真实缺陷：`McpAgentToolSourceTest` 首轮 9 例中 6 例以 `TIMED_OUT` 失败。根因是夹具把 `ExecutionBudget` 的时钟传成 `System::nanoTime`，而 `Deadlines` 是账本自身时钟里的绝对值，构造出来就已经越过执行截止。改用固定时钟（与 `ToolExecutorTest` 一致）后全部通过。这是测试夹具错误，不是实现缺陷，但它说明预算截止时间的语义容易被误用，已在夹具处以注释固定。

## 6. 结论与边界

- N5 验收条件「真实 MCP 客户端 + 本地真实 Server 契约测试 + 装配启动场景」成立：发现、调用、拒绝、关闭四类行为各有独立用例，连接/断线/目录变更/错误/关闭五类契约场景在真实 JSON-RPC 链路上跑通，装配层覆盖默认关闭、显式开启、缺登记、多登记、配置地址、缺类降级、多实现、关闭释放。
- 默认关闭，SIA 不启用；未引入任何真实生产 MCP 服务器地址或凭据，测试里的地址均为本机临时端口或 `127.0.0.1:1`。
- 未验证：真实 Vocoor MCP 服务器的可用性与鉴权（仍须单独通过 G-MCP-AUTH）、stdio 与 SSE 传输（本轮只实现并验证 Streamable HTTP）、多服务器并存的装配形态（当前限定唯一登记）、长连接重连与会话过期后的自动恢复（当前语义是失败即显式抛出，由应用决定是否重连）、MCP 指标接入 `AgentMetrics`（本轮未加指标）。
- 未提交、未部署、未安装共享 SNAPSHOT，无生产行为改动。
