package io.nebula.examples.agent.task;

import io.nebula.ai.agent.api.AgentTaskPolicy;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.model.AgentRunView;
import io.nebula.ai.agent.model.FinalizationResult;
import io.nebula.ai.agent.model.StopReason;
import io.nebula.ai.agent.model.TaskAssessment;
import io.nebula.ai.agent.model.TaskUpdate;
import io.nebula.ai.agent.model.TerminalDecision;
import io.nebula.ai.agent.model.ValidatedProposal;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.examples.agent.tool.DocumentLookup;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务策略：本示例中「业务规则」的全部所在。
 *
 * <p>框架不理解业务，因此四件事必须由应用回答：<br>
 * 1. {@link #assess} 这一轮该继续取证、澄清、收敛还是直接失败，以及本轮允许用哪些工具；<br>
 * 2. {@link #acceptToolResult} 工具结果如何变成任务状态（框架只保证结果自洽，不判断它够不够用）；<br>
 * 3. {@link #finalizeResult} 模型终稿是否满足完成条件，成果制品是什么；<br>
 * 4. {@link #finishWithAvailableResult} 预算、期限或取消导致提前收尾时，用现有材料给出什么结论。</p>
 *
 * <p>本示例的规则很简单：没有证据先取证；证据到手就收敛；取证失败（含范围被拒）直接失败，
 * 不允许模型在没有证据的情况下作答。</p>
 */
public final class DocQaTaskPolicy implements AgentTaskPolicy {
    private final Clock clock;

    public DocQaTaskPolicy(Clock clock) { this.clock = clock; }

    @Override
    public TaskAssessment assess(AgentRunView run) {
        String last = String.valueOf(run.state().getOrDefault("lastToolStatus", "NONE"));
        if ("OK".equals(last)) {
            return new TaskAssessment("1.0", "FINALIZE", DocQaTask.PHASE_ANSWER, List.of(), List.of(), null);
        }
        if ("NONE".equals(last)) {
            return new TaskAssessment("1.0", "CONTINUE", DocQaTask.PHASE_GATHER, List.of(DocumentLookup.TOOL_ID), List.of(), null);
        }
        // 取证失败或被范围拒绝：不再给模型第二次机会，直接判失败，避免无证据作答。
        return new TaskAssessment("1.0", "FAIL", DocQaTask.PHASE_FAILED, List.of(), List.of(), null);
    }

    @Override
    public TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("lastToolStatus", result.status());
        List<Artifact> artifacts = List.of();
        if ("OK".equals(result.status())) {
            // 这里读到的是投影之后的 modelView，正文已经被白名单裁掉。
            state.put("documentRef", String.valueOf(result.modelView().get("documentRef")));
            state.put("excerpt", String.valueOf(result.modelView().get("excerpt")));
            // 工具带回的证据制品由应用决定是否落进运行快照；框架只会自动留一张执行收据，
            // 不会把工具返回的业务制品替应用收下。正文只存在于这里，模型侧看不到。
            artifacts = result.artifacts();
        }
        return new TaskUpdate("1.0", run.runId(), state, artifacts, List.of());
    }

    @Override
    public FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal) {
        String answer = String.valueOf(proposal.payload().get("answer"));
        Object documentRef = run.state().get("documentRef");
        if (!"OK".equals(run.state().get("lastToolStatus")) || documentRef == null || answer.isBlank()) {
            return new FinalizationResult("1.0", "REJECTED", List.of(), List.of(), List.of("EVIDENCE_REQUIRED"));
        }
        var artifact = new Artifact("answer", "ANSWER", "1.0",
                Map.of("answer", answer, "documentRef", String.valueOf(documentRef)),
                List.of(String.valueOf(documentRef)), "COMPLETE", clock.instant().toString());
        return new FinalizationResult("1.0", "COMPLETE", List.of(artifact), List.of(), List.of());
    }

    @Override
    public TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason) {
        // 本示例没有可交付的部分成果，因此统一收敛为 FAILED/CANCELLED，不伪造 PARTIAL。
        String outcome = reason == StopReason.CANCELLED ? "CANCELLED" : "FAILED";
        return new TerminalDecision("1.0", outcome, reason.name(), List.of(), List.of());
    }
}
