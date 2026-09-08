package io.nebula.ai.agent.artifact;

import io.nebula.ai.agent.schema.ProtocolJson;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 业务制品的公共外壳；载荷必须另经相应业务 Schema 校验。 */
public record Artifact(String artifactId, String type, String schemaVersion, Map<String, Object> payload,
                       List<String> evidenceRefs, String completeness, String createdAt) {
    public Artifact {
        ids(artifactId, type, schemaVersion); payload = ProtocolJson.immutableObject(payload);
        evidenceRefs = uniqueIds(evidenceRefs, 2000);
        if (!Set.of("COMPLETE", "PARTIAL").contains(completeness)) throw invalid("ARTIFACT_COMPLETENESS");
        utc(createdAt);
    }
}
