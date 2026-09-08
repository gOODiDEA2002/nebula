package io.nebula.ai.agent.model;

import io.nebula.ai.agent.api.AgentPromptFactory;
import io.nebula.ai.agent.api.AgentTaskPolicy;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.schema.SchemaRegistry;
import io.nebula.ai.agent.tool.AgentToolPolicy;
import io.nebula.ai.agent.tool.ToolBinding;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/** 一次运行的固定业务绑定；不包含 SDK，也不让框架理解业务 payload。 */
public record AgentTaskBinding(TaskPolicyVersion version, String initialPhase, AgentTaskPolicy policy, AgentToolPolicy toolPolicy,
                               List<ToolBinding> tools, AgentPromptFactory prompts,
                               BiFunction<AgentRunRequest, AgentExecutionContext, TaskUpdate> initializer,
                               SchemaRegistry.CompiledSchema inputSchema, SchemaRegistry.CompiledSchema stateSchema,
                               Map<String, SchemaRegistry.CompiledSchema> artifactSchemas,
                               ValidatedProposal.ProposalContract proposal, AgentModelProfile model,
                               int maxRepairs, Duration leaseDuration, boolean parallelTools) {
    public AgentTaskBinding {
        Objects.requireNonNull(version); Objects.requireNonNull(policy); Objects.requireNonNull(toolPolicy);
        io.nebula.ai.agent.internal.ProtocolValues.id(initialPhase);
        tools = List.copyOf(tools); Objects.requireNonNull(prompts); Objects.requireNonNull(initializer);
        Objects.requireNonNull(inputSchema); Objects.requireNonNull(stateSchema); artifactSchemas = Map.copyOf(artifactSchemas);
        Objects.requireNonNull(proposal); Objects.requireNonNull(model); Objects.requireNonNull(leaseDuration);
        if (tools.isEmpty() || maxRepairs < 0 || maxRepairs > 128 || leaseDuration.isNegative() || leaseDuration.isZero()
                || leaseDuration.compareTo(Duration.ofDays(1)) > 0) throw new IllegalArgumentException("INVALID_TASK_BINDING");
    }

    public void validateArtifact(Artifact artifact) {
        var schema = artifactSchemas.get(artifact.type() + ":" + artifact.schemaVersion());
        if (schema == null) throw new IllegalArgumentException("ARTIFACT_SCHEMA_UNAVAILABLE");
        schema.requireValid(artifact.payload());
    }

    public void validateUpdate(String runId, TaskUpdate update) {
        if (!runId.equals(update.runId())) throw new IllegalArgumentException("TASK_UPDATE_RUN_MISMATCH");
        stateSchema.requireValid(update.state());
        update.artifacts().forEach(this::validateArtifact);
    }
}
