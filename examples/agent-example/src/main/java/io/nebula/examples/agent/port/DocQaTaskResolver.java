package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentTaskResolver;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentTaskBinding;
import io.nebula.examples.agent.task.DocQaTask;
import io.nebula.examples.agent.tool.DocumentLookupSource;

import java.time.Clock;
import java.util.Objects;

/**
 * 端口一：AgentTaskResolver —— 应用负责「这次运行到底是什么任务」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>把请求里的任务标识与版本解析成一份完整的 {@link AgentTaskBinding}：输入/状态/制品 Schema、
 *       工具目录、提示词工厂、任务策略、模型档案、租约与修复次数。</li>
 *   <li>保证同一个 {@code taskDefinitionId + taskDefinitionVersion} 永远解析出同一份绑定，
 *       否则续跑与恢复会读到与快照不一致的策略版本。</li>
 *   <li>为历史快照提供按原版本解析的能力（{@code resolveSnapshot}）。本示例只有一个版本，
 *       因此沿用接口默认实现：默认实现会比对 {@code binding.version()} 与快照里的 {@code policy()}，
 *       不一致直接抛 {@code POLICY_VERSION_UNAVAILABLE}，绝不用最新策略顶替历史策略。</li>
 * </ul>
 * 框架不替应用记住任务定义，也不会在版本对不上时「就近取一个」。
 */
public final class DocQaTaskResolver implements AgentTaskResolver {

    private final DocumentLookupSource source;
    private final Clock clock;

    public DocQaTaskResolver(DocumentLookupSource source, Clock clock) {
        this.source = Objects.requireNonNull(source);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public AgentTaskBinding resolve(AgentRunRequest request, AgentExecutionContext context) {
        if (!DocQaTask.TASK_ID.equals(request.taskDefinitionId())
                || !DocQaTask.TASK_VERSION.equals(request.taskDefinitionVersion())) {
            throw new IllegalStateException("TASK_DEFINITION_UNAVAILABLE");
        }
        return DocQaTask.binding(source, clock);
    }
}
