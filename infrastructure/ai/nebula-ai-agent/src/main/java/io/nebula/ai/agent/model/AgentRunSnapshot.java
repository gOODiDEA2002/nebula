package io.nebula.ai.agent.model;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.artifact.EntityRef;
import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.schema.SchemaRegistry;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.agent.tool.ExecutionMode;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 完整持久快照；只存标准值与版本，不保存模型会话或凭证。 */
public record AgentRunSnapshot(String schemaVersion, String runId, long revision, String status, AgentRunRequest request,
                       TaskPolicyVersion policy, List<ToolCatalogSnapshot.Descriptor> catalog,
                       AgentBudgetSnapshot budget, String phase, Map<String, Object> state, List<Artifact> artifacts,
                       List<EntityRef> entities, String leaseUntil, String runDeadline, long eventSequence,
                       String reasonCode) {
    public AgentRunSnapshot {
        if (!Set.of("1.0", "2.0").contains(schemaVersion)) throw invalid("VERSION");
        ids(runId, phase);
        if (!java.util.Set.of("CREATED", "RUNNING", "CLARIFIED", "COMPLETED", "PARTIAL", "FAILED", "CANCELLED").contains(status) || revision < 0 || revision > EventPosition.MAX_REVISION
                || eventSequence != revision * EventPosition.SEQUENCE_BLOCK
                || status.equals("CREATED") && revision != 0) throw invalid("POSITION");
        if (request == null || policy == null || budget == null || !runId.equals(request.runId())
                || !policy.taskDefinitionId().equals(request.taskDefinitionId())
                || !policy.taskDefinitionVersion().equals(request.taskDefinitionVersion())) throw invalid("REQUEST_POLICY");
        catalog = List.copyOf(catalog); artifacts = List.copyOf(artifacts); entities = List.copyOf(entities);
        if (catalog.isEmpty() || catalog.size() > 128 || artifacts.size() > 128 || entities.size() > 2000) throw invalid("INDEX_LIMIT");
        uniqueIds(catalog.stream().map(ToolCatalogSnapshot.Descriptor::toolId).toList(), 128);
        uniqueIds(catalog.stream().map(ToolCatalogSnapshot.Descriptor::bindingId).toList(), 128);
        uniqueIds(catalog.stream().map(ToolCatalogSnapshot.Descriptor::wireName).toList(), 128);
        for (var tool : catalog) {
            if (schemaVersion.equals("1.0") && tool.executionMode() != ExecutionMode.READ_ONLY) {
                throw invalid("SNAPSHOT_EXECUTION_MODE");
            }
            if (!tool.catalogRevision().equals(policy.catalogRevision()) || !tool.projectionVersion().equals(policy.projectionPolicyVersion())) throw invalid("CATALOG_VERSION");
            SchemaRegistry.compile(tool.inputSchema());
            SchemaRegistry.compile(tool.outputSchema());
        }
        uniqueIds(artifacts.stream().map(Artifact::artifactId).toList(), 128);
        if (schemaVersion.equals("1.0") && artifacts.stream().anyMatch(artifact ->
                "AGENT_EXECUTION_RECORD".equals(artifact.type()) && "2.0".equals(artifact.schemaVersion()))) {
            throw invalid("SNAPSHOT_EXECUTION_RECORD_VERSION");
        }
        if (Set.copyOf(entities).size() != entities.size()) throw invalid("ENTITY_DUPLICATE");
        if (Set.of("PARTIAL", "COMPLETED").contains(status) && artifacts.isEmpty()) throw invalid("ARTIFACT_REQUIRED");
        state = ProtocolJson.immutableObject(state); utc(leaseUntil); utc(runDeadline);
        if (reasonCode != null) id(reasonCode);
    }
}
