package io.nebula.ai.agent.model;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.artifact.EntityRef;
import io.nebula.ai.agent.schema.ProtocolJson;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record TaskUpdate(String schemaVersion, String runId, Map<String, Object> state, List<Artifact> artifacts, List<EntityRef> entities) {
    public TaskUpdate {
        version(schemaVersion); id(runId); state = ProtocolJson.immutableObject(state); artifacts = checkedArtifacts(artifacts); entities = List.copyOf(entities);
        if (entities.size() > 2000 || Set.copyOf(entities).size() != entities.size()) throw invalid("ENTITY_INDEX");
    }
}
