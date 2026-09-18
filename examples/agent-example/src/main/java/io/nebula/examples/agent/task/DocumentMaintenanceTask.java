package io.nebula.examples.agent.task;

import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.SchemaRegistry;
import io.nebula.ai.agent.tool.*;
import io.nebula.examples.agent.support.ExampleWorkspace;
import io.nebula.examples.agent.tool.*;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 真实模型驱动的 Atlas SDK 文档维护任务绑定。 */
public final class DocumentMaintenanceTask {
    public static final String TASK_ID = "document_maintenance";
    public static final String TASK_VERSION = "1";

    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("instruction", "mode", "explicitModification", "product", "path"),
            "properties", Map.of(
                    "instruction", Map.of("type", "string", "minLength", 1, "maxLength", 1000),
                    "mode", Map.of("type", "string", "enum", List.of("query", "preview", "apply")),
                    "explicitModification", Map.of("type", "boolean"),
                    "product", Map.of("type", "string", "minLength", 1, "maxLength", 64),
                    "path", Map.of("type", "string", "enum", List.of(ExampleWorkspace.DOCUMENT))));
    private static final Map<String, Object> STATE_SCHEMA = Map.of(
            "type", "object", "additionalProperties", true,
            "required", List.of("searchSeen", "readSeen", "lastToolStatus"),
            "properties", Map.of(
                    "searchSeen", Map.of("type", "boolean"), "readSeen", Map.of("type", "boolean"),
                    "lastToolStatus", Map.of("type", "string")));
    private static final Map<String, Object> RESULT_SCHEMA = Map.of(
            "type", "object", "additionalProperties", true,
            "required", List.of("outcome", "answer"), "properties", Map.of(
                    "outcome", Map.of("type", "string"), "answer", Map.of("type", "string")));
    private static final Map<String, Object> PROPOSAL_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("outcome", "answer", "citations"), "properties", Map.of(
                    "outcome", Map.of("type", "string", "enum", List.of("ANSWERED", "PROPOSED", "UPDATED", "UNCHANGED", "NO_MATCH")),
                    "answer", Map.of("type", "string", "minLength", 1),
                    "citations", Map.of("type", "array", "items", Map.of("type", "string"))));

    private DocumentMaintenanceTask() { }

    public static AgentTaskBinding binding(ExampleWorkspace workspace, ToolEffectStore effects, Clock clock,
                                           AgentModelProfile profile, DocumentFaults faults) {
        var projector = new IdentityToolProjector(faults);
        var catalog = new ReleaseCatalog();
        var tools = List.of(
                new ToolBinding(DocumentMaintenanceToolCatalog.searchDescriptor(), new SearchReleasesSource(catalog),
                        new DocumentMaintenancePlanner(DocumentMaintenanceToolCatalog.SEARCH), projector,
                        new ToolResultLimits(131_072, 32_768), Duration.ofSeconds(10)),
                new ToolBinding(DocumentMaintenanceToolCatalog.readDescriptor(), new ReadDocumentSource(workspace, effects, faults),
                        new DocumentMaintenancePlanner(DocumentMaintenanceToolCatalog.READ), projector,
                        new ToolResultLimits(131_072, 96_000), Duration.ofSeconds(10)),
                new ToolBinding(DocumentMaintenanceToolCatalog.replaceDescriptor(), new ReplaceTextSource(workspace, catalog, faults),
                        new DocumentMaintenancePlanner(DocumentMaintenanceToolCatalog.REPLACE), projector,
                        new ToolResultLimits(131_072, 32_768), Duration.ofSeconds(10)));
        var version = new TaskPolicyVersion(TASK_ID, TASK_VERSION, DocumentMaintenanceToolCatalog.REVISION,
                "document-state-1", "document-result-1", DocumentMaintenanceToolCatalog.PROJECTION);
        return new AgentTaskBinding(version, "GATHER", new DocumentMaintenancePolicy(clock),
                new DocumentMaintenanceToolPolicy(), tools, new DocumentMaintenancePrompts(),
                (request, context) -> new TaskUpdate("1.0", request.runId(),
                        Map.of("searchSeen", false, "readSeen", false, "lastToolStatus", "NONE"), List.of(), List.of()),
                SchemaRegistry.compile(INPUT_SCHEMA), SchemaRegistry.compile(STATE_SCHEMA),
                Map.of("DOCUMENT_RESULT:1.0", SchemaRegistry.compile(RESULT_SCHEMA)),
                ValidatedProposal.register("document_maintenance_result", "1", PROPOSAL_SCHEMA), profile,
                2, Duration.ofMinutes(10), false);
    }
}
