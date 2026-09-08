# N7 制品发布执行记录（2026-09-08）

本文记录 Agent 运行时框架首次发布到共享 Nexus 的完整过程与验证结果。发布本身不等于验收：R01–R09 的缺口仍以 [发布证据索引](2026-09-08-n7-release-evidence-index.md) 为准。

## 1. 授权与范围

用户明确授权发布 Nebula agent 制品，理由是 SIA 侧的 S8 验收必须以发布坐标构建，而不是联编 reactor。发布写入共享 Nexus，影响其他消费方，因此按 [AGENTS.md](../../../AGENTS.md) 的交付流程执行：任务分支 → 推送触发 verify → MR → 合并 main → main 流水线 publish。全程没有直接向 main 提交或推送。

## 2. 提交清单

分支 `feature/agent-runtime-foundation`，基线 `58ebd3f0`，共 254 个文件、+24444/-72。

| 提交 | 内容 |
| --- | --- |
| `ab1bf54d` | `feat(ai-agent)` 核心模块（领域模型、状态机、工具契约、预算与审计、证据句柄与存储抽象）+ 根 pom 登记 |
| `eafb1d55` | `feat(ai-rag)` 受控证据通道，普通问答路径行为不变 |
| `db785ee4` | `feat(ai-spring)` Agent SDK 运行时 + 真实 MCP 客户端 |
| `9302e929` | `feat(autoconfigure)` 自动装配，`nebula.ai.agent.enabled` 默认关闭 |
| `8ff1f9c0` | `feat(examples)` agent-example 最小接入示例 |
| `4970240f` | `test(tools)` agent-runtime-probe 运行时契约探针 |
| `f674ea16` | `docs(agent)` 设计、实现说明与 R01–R09 证据索引 |
| `09419bb1` | `docs(process)` 分支、工作树与制品发布流程约定 |
| `7157e9a1` | `test(ai-spring)` 消除 CI 暴露的两处用例竞态（见第 4 节） |

## 3. 推送前的本地验证

CI 的 `publish` 阶段在 main 上不跑前置 `verify`，且带 `-fae`：中途失败会让 reactor 前段模块已经推上 Nexus、后段 SKIPPED，消费方拿到混版快照。因此推送前先在本地跑与 CI 等价的整仓构建。

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -o -B -fae -pl '!examples' verify
```

- 结果：`BUILD SUCCESS`，`Total time: 02:39 min`，`FAILURE [` 计数 0。
- 受影响四模块（计数前已删除旧 `TEST-*.xml`，只认 XML 根节点求和）：`nebula-ai-agent` 367、`nebula-ai-spring` 151、`nebula-ai-rag` 1729、`nebula-autoconfigure` 217，合计 **2464**，failures/errors/skipped 全 0，与既有基线一致。
- `examples` 不参与 CI reactor，另跑 `mvn -o -B -pl examples/agent-example -am test`：9 项全绿。

这一步的价值是可量化的：它先抓到一个会让 main publish 中途失败的偶发用例（`LocalMcpTestServer` 用 `setPort(0)` 从内核临时端口段取号，整仓构建里撞上前置模块留下的 TIME_WAIT 四元组被 RST，表现为 `HTTP/1.1 header parser received no bytes`），改为在 20000–29999 段取号后复验通过。该修复含在 `db785ee4` 中。本地四次运行只命中一次，修复依据是日志证据与端口分配机理，不是「复现→修复→不再复现」的闭环，如实标注。

## 4. CI 流水线

| 流水线 | 提交 | 阶段 | 结果 |
| --- | --- | --- | --- |
| 5630 | `09419bb1` | verify | **failed** |
| 5631 | `7157e9a1` | verify | success |
| 5633 | `bf65139c`（MR !1 合并提交） | publish | success，1017 s |

5630 的失败是本地整仓构建没有暴露、CI 才命中的**测试竞态**，不是运行时缺陷：

1. `AgentRagExecutionContextsTest.parentCancellationClosesResourceAndRejectsLateValueAndNextSource` — 取消时 `CancellationSignal.cancel()` 按注册顺序先 fire `future.cancel(true)` 中断来源线程；来源被唤醒后退出 try-with-resources，`Registration.close()` 把回调置为失效，与主线程 fire 取消回调抢跑（CAS `active` true→false）。谁先谁赢：本地几乎总是 fire 先赢，CI 上 CPU 争抢时来源先赢，于是「取消关闭了资源」这件事观测不到。生产语义两条路径等价（`RagAttemptContext` 里 response 自身也在 try-with-resources 中，回调没跑也不泄漏），因此只改测试：两个同类用例改为来源忽略中断，让取消回调成为唯一且稳定的关闭路径。
2. `nestedRagUsesDedicatedBoundedPoolWhileOuterToolIsOccupied` — 本地复跑时命中的第二处偶发（该用例原注释已提到「便于定位偶发」但未定位）。融合阶段与来源检索共用同一个 RAG 池，队列容量取 0（`SynchronousQueue`）时，融合的提交会撞上刚执行完的来源线程归位前的交接窗口，被 `AbortPolicy` 拒掉，结果是 `fusionErrorCode=FUSION_FAILURE`、引用为空。内层池队列改为 1，并发上限仍是 1，被测的内外池隔离约束不变；该行为作为**已知限制 11** 写入 [模块 README](../../../infrastructure/ai/nebula-ai-agent/README.md)，接入方把 RAG 池队列配成 0 会真的踩到。

修复后复验：该用例类空载 8/8、外加 4 个 CPU 满载进程下 4/4，共 12 次全绿；整仓 verify 复跑 `BUILD SUCCESS`，四模块计数仍为 367/151/1729/217 = 2464，无回归。

## 5. 发布结果

main 流水线 5633 的 `publish` job（`mvn -B -pl '!examples' deploy`，不跳测试）成功：

- **73 个模块全部 SUCCESS，SKIPPED 计数 0**，不存在前段已推、后段跳过的混版风险。
- 快照时间戳统一为 `20260908.143914`，四个关键制品：
  - `nebula-ai-agent-2.1.1-20260908.143914-1.jar`
  - `nebula-ai-rag-2.1.1-20260908.143914-8.jar`
  - `nebula-ai-spring-2.1.1-20260908.143914-9.jar`
  - `nebula-autoconfigure-2.1.1-20260908.143914-9.jar`
- 仓库：`https://nexus.vocoor.com/repository/maven-snapshots/com/nebula-projects/`，源码 jar 一并上传。

## 6. 必须知道的三件事

1. **发布的是可变坐标，不是不可变坐标**。版本仍是 `${revision}` = `2.1.1-SNAPSHOT`。下一次向 main 推送会产生新的时间戳快照，`2.1.1-SNAPSHOT` 解析到的将是新制品。需要复现本次构建的消费方，必须指向时间戳快照 `2.1.1-20260908.143914-*`，或等待一次真正的版本冻结。发布证据索引第 3 节第 1 条所说的「不可变坐标尚未冻结」在这一点上仍然成立。
2. **发布不改变 R01–R09 的覆盖程度**。R05（真实模型通道）、R06（真实数据库 CAS）、R07（六卡夹具，需 SIA 侧回答）、R08（性能与成本基线）、R09（工作量与运维增量）的缺口原样保留，见 [发布证据索引](2026-09-08-n7-release-evidence-index.md) 第 2、3 节。
3. **消费方无需改动坐标**。SIA 六个服务的 `<nebula.version>` 本就是 `2.1.1-SNAPSHOT`，`nebula-ai-agent` 依赖直接写 `${nebula.version}`，发布后可直接解析，不需要改任何 pom。
