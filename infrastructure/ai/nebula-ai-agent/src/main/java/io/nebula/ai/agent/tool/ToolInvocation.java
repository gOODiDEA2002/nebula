package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.schema.ProtocolJson;
import java.util.Map;
import java.util.Objects;
import static io.nebula.ai.agent.internal.ProtocolValues.ids;

/** 保留原始参数，参数 JSON 无效时仍由执行器生成配对失败结果。 */
public record ToolInvocation(String runId, String invocationId, String wireName,
                             String catalogRevision, String argumentsJson) {
    public ToolInvocation {
        ids(runId, invocationId, wireName, catalogRevision);
        Objects.requireNonNull(argumentsJson);
    }

    public Map<String, Object> arguments() { return ProtocolJson.readObject(argumentsJson); }
}
