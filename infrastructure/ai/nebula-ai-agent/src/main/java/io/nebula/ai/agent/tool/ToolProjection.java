package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.schema.ProtocolJson;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 模型与用户白名单载荷；投影不能改写调用身份、来源或实耗。 */
public record ToolProjection(Map<String, Object> modelView, List<Artifact> artifacts, ToolCoverage coverage) {
    public ToolProjection {
        modelView = ProtocolJson.immutableObject(modelView);
        artifacts = List.copyOf(artifacts);
        Objects.requireNonNull(coverage);
    }
}
