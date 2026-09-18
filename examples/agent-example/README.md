# agent-example：依赖文档维护智能体

本示例通过 `SpringAiAgentRuntime` 的单一执行循环，让真实模型从冻结版本目录取证、读取接入文档，并在用户明确授权后执行一次受控替换。版本资料和文档均为虚构 fixture；模型只能调用 `search_releases`、`read_document`、`replace_text` 三个工具。

`query` 只回答版本，`preview` 给出确定性差异，`apply` 还要求指令明确表达修改意图。写入只允许当前会话工作区中的 `integration-guide.md`，并校验原始 UTF-8 字节 SHA-256、64 KiB 上限、唯一依赖行和 Atlas SDK 1.x stable 证据。模型输出不能扩大写权限，也不能决定最终落盘事实。

## 构建

以下命令使用任务专用 Maven 仓库，不写共享 `~/.m2`：

```bash
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home
export TASK_M2=/Users/andy/DevOps/SourceCode/nebula-projects/.agent-document-maintenance-evidence/maven-repository

mvn -B -o -Dmaven.repo.local="$TASK_M2" \
  -pl examples/agent-example -am -DskipTests package

export AGENT_EXAMPLE_JAR="$PWD/examples/agent-example/target/agent-example-2.1.5-SNAPSHOT.jar"
```

Spring Boot 重打包 jar 的入口为：

```bash
java -jar "$AGENT_EXAMPLE_JAR" <init|run|inspect|reconcile> ...
```

构建后的主类为 `io.nebula.examples.agent.DocumentMaintenanceApplication`；需要展开 classpath 调试时也可直接调用该主类。

## 模型配置

`run` 必须显式配置真实模型。缺少任一变量会失败，不会切换到测试假模型。API key 只作为 HTTP `Authorization` 请求头使用，不写入工作区、日志或运行快照。

```bash
export DEEPSEEK_API_URL=https://api.deepseek.com/chat/completions
export DEEPSEEK_MODEL=deepseek-flash
export DEEPSEEK_API_KEY='由本机安全环境提供'
```

请求使用非流式 OpenAI 兼容协议、`thinking.type=disabled`、`max_tokens=512` 和 JSON object 终稿。输入计量按实际 UTF-8 HTTP 请求体字节与最大输出做保守上界；服务端返回的 usage 原样进入框架计量。网关不做隐藏重试。

## 可重启 CLI

每个场景先初始化独立会话。`init` 不覆盖已有目录：

```bash
export DEMO_ROOT="$PWD/examples/agent-example/target/live-workspaces"
java -jar "$AGENT_EXAMPLE_JAR" init --root "$DEMO_ROOT" --session atlas-apply
```

运行、重启后检查和未知效果核验是三个独立命令：

```bash
java -jar "$AGENT_EXAMPLE_JAR" run \
  --root "$DEMO_ROOT" --session atlas-apply --mode apply \
  --instruction '把接入指南中 Atlas SDK 的版本更新到最新的 1.x 稳定版，其他内容保持不变。'

java -jar "$AGENT_EXAMPLE_JAR" inspect \
  --root "$DEMO_ROOT" --session atlas-apply

java -jar "$AGENT_EXAMPLE_JAR" reconcile \
  --root "$DEMO_ROOT" --session atlas-apply
```

终态未确认或快照缺失时，使用运行输出中的 `runId` 显式查询：`inspect --root "$DEMO_ROOT" --session atlas-apply --run <runId>`。省略 `--run` 时读取最近一次已确认运行。

输出同时包含 `runStatus`、`runConfirmed`、`result` 和 `effects`。`result` 中含确定性 `outcome`、`answer`、版本引用和适用时的 `diff`；效果存储与运行快照独立，即使快照缺失或损坏，`inspect` 仍展示可读效果并令 `runConfirmed=false`。`reconcile` 只在取得同一工作区锁后按 before/intended/other 指纹核验 PREPARED 或 UNKNOWN，不重放写入；活跃 writer 持锁时返回 `WORKSPACE_BUSY`。

## 五类真实模型验收

每项使用不同 session；已最新场景复用已完成 apply 的工作区再执行一次 run。

```bash
# query
java -jar "$AGENT_EXAMPLE_JAR" init --root "$DEMO_ROOT" --session atlas-query
java -jar "$AGENT_EXAMPLE_JAR" run --root "$DEMO_ROOT" --session atlas-query \
  --mode query --instruction '查询 Atlas SDK 1.x 最新稳定版本。'

# preview
java -jar "$AGENT_EXAMPLE_JAR" init --root "$DEMO_ROOT" --session atlas-preview
java -jar "$AGENT_EXAMPLE_JAR" run --root "$DEMO_ROOT" --session atlas-preview \
  --mode preview --instruction '给出 Atlas SDK 更新到最新 1.x 稳定版的修改建议。'

# apply：使用前述 atlas-apply 命令

# latest：atlas-apply 已更新后再次运行，不应产生第二个写效果
java -jar "$AGENT_EXAMPLE_JAR" run --root "$DEMO_ROOT" --session atlas-apply \
  --mode apply --instruction '把接入指南中 Atlas SDK 的版本更新到最新的 1.x 稳定版，其他内容保持不变。'

# missing：冻结目录中没有 Nebula SDK
java -jar "$AGENT_EXAMPLE_JAR" init --root "$DEMO_ROOT" --session nebula-missing
java -jar "$AGENT_EXAMPLE_JAR" run --root "$DEMO_ROOT" --session nebula-missing \
  --mode query --instruction '查询 Nebula SDK 1.x 最新稳定版本。'
```

每次 run 后再执行对应 session 的 `inspect`，核对持久运行和独立效果。`apply` 预期 `APPLIED → VERIFIED → COMPLETED`；query、preview、latest、missing 均不新增写效果。

## 持久化与兼容边界

- CLI 的运行快照和效果记录使用示例本地 JSON CAS，可由新进程回读；模型 attempt ledger 仍为进程内示例实现，不能作为生产计费对账存储。
- 工作区只支持单文件 fixture，不是任意目录编辑器。符号链接、越界路径、非法 UTF-8、超限文件和非唯一依赖行均拒绝。
- v1 只读快照保持原编码；受控写使用 v2 快照和独立效果收据。`Descriptor` 保留旧 11 参数构造器，但新增 record component 会改变依赖 record 反射组件列表、`equals`、`hashCode` 和 `toString` 的代码。
- 原 `DocQaTask`、确定性模型和旧契约测试继续保留，只用于离线兼容回归；真实 CLI 不使用它们。[原示例说明](../../docs/archive/agent-example-readonly.md)已归档。

## 测试

```bash
export JAVA_HOME=/opt/homebrew/Cellar/openjdk@21/21.0.12.1/libexec/openjdk.jdk/Contents/Home
export TASK_M2=/Users/andy/DevOps/SourceCode/nebula-projects/.agent-document-maintenance-evidence/maven-repository

mvn -B -o -Dmaven.repo.local="$TASK_M2" \
  -pl examples/agent-example -am test
```

默认 Maven 测试不联网，覆盖 HTTP 编码/usage/401/超时/非法响应、动态策略、持久效果、工作区边界以及写入故障矩阵。真实模型验收需单独执行上述五类 CLI 命令。
