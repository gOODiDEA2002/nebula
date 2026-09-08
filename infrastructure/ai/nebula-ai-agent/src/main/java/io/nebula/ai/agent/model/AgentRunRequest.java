package io.nebula.ai.agent.model;

import io.nebula.ai.agent.schema.ProtocolJson;
import java.util.Map;

import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 不可变运行输入，身份校验由服务端执行上下文负责。 */
public record AgentRunRequest(String schemaVersion, String runId, String sessionId, String messageId,
                      String taskDefinitionId, String taskDefinitionVersion, Map<String, Object> input,
                      String inputHash, String previousSnapshotRef) {
    public AgentRunRequest {
        version(schemaVersion); ids(runId, sessionId, messageId, taskDefinitionId, taskDefinitionVersion);
        if (previousSnapshotRef != null) id(previousSnapshotRef);
        input = ProtocolJson.immutableObject(input);
        if (!hash(taskDefinitionId, taskDefinitionVersion, input, previousSnapshotRef).equals(inputHash)) {
            throw new IllegalArgumentException("INPUT_HASH_MISMATCH");
        }
    }

    public static String hash(String taskId, String taskVersion, Map<String, Object> input, String previous) {
        ids(taskId, taskVersion);
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("taskDefinitionId", taskId);
        fields.put("taskDefinitionVersion", taskVersion);
        fields.put("input", ProtocolJson.immutableObject(input));
        if (previous != null) {
            id(previous);
            fields.put("previousSnapshotRef", previous);
        }
        return ProtocolJson.fingerprint(fields, ProtocolJson.MAX_ENVELOPE_BYTES);
    }
}
