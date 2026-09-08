package io.nebula.ai.agent.model;

import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.schema.SchemaRegistry;

import java.util.Map;

import static io.nebula.ai.agent.internal.ProtocolValues.*;

/** 只证明当前提议符合已登记结构；语义和完成条件仍由任务策略判断。 */
public final class ValidatedProposal {
    private final String schemaId;
    private final String schemaVersion;
    private final Map<String, Object> payload;

    private ValidatedProposal(String schemaId, String schemaVersion, Map<String, Object> payload) {
        this.schemaId = schemaId;
        this.schemaVersion = schemaVersion;
        this.payload = payload;
    }

    public String schemaId() { return schemaId; }
    public String schemaVersion() { return schemaVersion; }
    public Map<String, Object> payload() { return payload; }

    public static ProposalContract register(String schemaId, String schemaVersion, Map<String, Object> definition) {
        return new ProposalContract(schemaId, schemaVersion, definition);
    }

    public static final class ProposalContract {
        private final String schemaId;
        private final String schemaVersion;
        private final SchemaRegistry.CompiledSchema schema;

        private ProposalContract(String schemaId, String schemaVersion, Map<String, Object> definition) {
            ids(schemaId, schemaVersion);
            this.schemaId = schemaId;
            this.schemaVersion = schemaVersion;
            this.schema = SchemaRegistry.compile(definition);
        }

        public ValidatedProposal parse(String raw) {
            var payload = ProtocolJson.readObject(raw);
            if (!schema.validate(payload).isEmpty()) throw invalid("PROPOSAL_SCHEMA");
            return new ValidatedProposal(schemaId, schemaVersion, payload);
        }

        public ValidatedProposal read(String raw) {
            var payload = ProtocolCodec.readProposalPayload(raw, schemaId, schemaVersion);
            return parse(ProtocolJson.write(payload));
        }
    }
}
