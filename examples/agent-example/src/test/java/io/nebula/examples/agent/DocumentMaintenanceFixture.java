package io.nebula.examples.agent;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.model.AgentModelProfile;
import io.nebula.ai.agent.model.AgentTaskBinding;
import io.nebula.ai.agent.tool.ToolBinding;
import io.nebula.examples.agent.support.ExampleWorkspace;
import io.nebula.examples.agent.support.LocalToolEffectStore;
import io.nebula.examples.agent.task.DocumentMaintenanceTask;
import io.nebula.examples.agent.tool.DocumentFaults;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

final class DocumentMaintenanceFixture {
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-18T00:00:00Z"), ZoneOffset.UTC);
    // 功能测试会同步写入文档和效果记录，使用独立的有限等待。工具超时行为由框架专项测试覆盖。
    private static final Duration FUNCTIONAL_WAIT = Duration.ofMinutes(2);

    private DocumentMaintenanceFixture() { }

    static ExecutionBudget budget() {
        return new ExecutionBudget(new ExecutionBudget.Limits(16, 32, 32, 2_000_000, 500_000),
                new ExecutionBudget.Deadlines(300_000, 360_000, 420_000, 1), () -> 0L);
    }

    static AgentTaskBinding binding(ExampleWorkspace workspace, LocalToolEffectStore effects, DocumentFaults faults) {
        var profile = new AgentModelProfile("test", "test-model", 512, 100_000, FUNCTIONAL_WAIT, 0);
        var binding = DocumentMaintenanceTask.binding(workspace, effects, CLOCK, profile, faults);
        var tools = binding.tools().stream().map(tool -> new ToolBinding(tool.descriptor(), tool.source(),
                tool.planner(), tool.projector(), tool.limits(), FUNCTIONAL_WAIT)).toList();
        return new AgentTaskBinding(binding.version(), binding.initialPhase(), binding.policy(), binding.toolPolicy(),
                tools, binding.prompts(), binding.initializer(), binding.inputSchema(), binding.stateSchema(),
                binding.artifactSchemas(), binding.proposal(), binding.model(), binding.maxRepairs(),
                binding.leaseDuration(), binding.parallelTools());
    }
}
