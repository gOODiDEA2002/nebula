package io.nebula.ai.agent.internal;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentRunSnapshot;
import io.nebula.ai.agent.model.TerminalDecision;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.ToolResultLimits;
import io.nebula.ai.agent.tool.ToolEffectReference;
import io.nebula.ai.agent.tool.ToolEffectState;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 给确定性终态保留一个收据及序列化空间；检查用上界不会写回业务快照。 */
public final class SnapshotCapacity {
    private static final JsonMapper JSON = JsonMapper.builder().enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    // 公共 ID 允许控制字符；JSON 的最坏情况是每字符六字节转义，不能按三字节中文估算。
    private static final String MAX_ID_BYTES = String.valueOf((char) 1).repeat(128);
    private static final String TYPE = "AGENT_EXECUTION_RECORD";

    private SnapshotCapacity() { }

    public static void requireClosable(AgentRunSnapshot snapshot, AgentExecutionContext context) {
        requireReceipts(snapshot, List.of(), context);
    }

    public static void requireReceipts(AgentRunSnapshot snapshot, List<ToolResultLimits> limits, AgentExecutionContext context) {
        requireReceipts(snapshot, limits, 0, context);
    }

    public static void requireReceipts(AgentRunSnapshot snapshot, List<ToolResultLimits> limits,
                                       int effectReferences, AgentExecutionContext context) {
        if (effectReferences < 0 || effectReferences > limits.size()) throw exceeded();
        if ((long) snapshot.artifacts().size() + limits.size() + effectReferences + 1 > 128
                || snapshot.revision() >= EventPosition.MAX_REVISION) throw exceeded();
        var tree = (ObjectNode) JSON.readTree(ProtocolCodec.write(snapshot));
        boundMutableMetadata(tree);
        var failure = new TerminalDecision("1.0", "CANCELLED", "SNAPSHOT_LIMIT", List.of(), List.of());
        long required = bytes(tree) + artifactBytes(RuntimeArtifacts.decision("TERMINAL", failure, context)) + 1;
        var empty = new Artifact("0".repeat(36), TYPE, "1.0", Map.of("kind", "TOOL_RESULT", "value", Map.of()),
                List.of(), "COMPLETE", context.now().toString());
        long receiptOverhead = artifactBytes(empty) - 2;
        long payloadOverhead = bytes(JSON.valueToTree(empty.payload())) - 2;
        for (var limit : limits) {
            if (payloadOverhead + limit.resultBytes() > ProtocolJson.MAX_PAYLOAD_BYTES) throw exceeded();
            required += receiptOverhead + limit.resultBytes() + 1;
        }
        if (effectReferences > 0) {
            var reference = new ToolEffectReference("2.0", "0".repeat(64), MAX_ID_BYTES, MAX_ID_BYTES, MAX_ID_BYTES,
                    MAX_ID_BYTES, "0".repeat(64), "0".repeat(64), "0".repeat(64), "0".repeat(64),
                    ToolEffectState.UNKNOWN, EventPosition.MAX_REVISION, "9999-12-31T23:59:59.999999999Z", MAX_ID_BYTES);
            long effectBytes = artifactBytes(RuntimeArtifacts.effect(reference, context)) + 1;
            required += effectBytes * effectReferences;
        }
        if (required > ProtocolJson.MAX_ENVELOPE_BYTES) throw exceeded();
    }

    private static void boundMutableMetadata(ObjectNode snapshot) {
        snapshot.put("revision", EventPosition.MAX_REVISION);
        snapshot.put("eventSequence", EventPosition.MAX_SEQUENCE);
        snapshot.put("status", "CANCELLED");
        snapshot.put("phase", MAX_ID_BYTES);
        snapshot.put("reasonCode", MAX_ID_BYTES);
        var budget = (ObjectNode) snapshot.get("budget");
        budget.put("proposalRepairs", Integer.MAX_VALUE);
        var counters = (ObjectNode) budget.get("counters");
        for (var property : List.copyOf(counters.properties())) {
            if (property.getValue().isNumber()) counters.put(property.getKey(), Long.MAX_VALUE);
        }
        counters.put("finalReserved", false);
        counters.put("stopReason", MAX_ID_BYTES);
    }

    private static long artifactBytes(Artifact artifact) {
        var tree = (ObjectNode) JSON.valueToTree(artifact);
        // UTC 字符串在公共值类型中至多 40 字符，实际收据 ID 固定为 UUID。
        tree.put("createdAt", "0".repeat(40));
        return bytes(tree);
    }

    private static int bytes(JsonNode tree) { return tree.toString().getBytes(StandardCharsets.UTF_8).length; }

    public static boolean isCapacityFailure(Throwable failure) {
        return failure instanceof CapacityException || failure.getMessage() != null
                && List.of("RUN_PROTOCOL_BYTE_LIMIT", "RUN_PROTOCOL_JSON_RESOURCE_LIMIT", "RUN_PROTOCOL_INDEX_LIMIT").contains(failure.getMessage());
    }

    public static CapacityException exceeded() { return new CapacityException(); }

    public static final class CapacityException extends IllegalArgumentException {
        private CapacityException() { super("SNAPSHOT_LIMIT"); }
    }
}
