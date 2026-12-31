package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.schema.ProtocolJson;

import java.util.List;
import java.util.Map;

/** 从可信运行身份生成的不可逆存储分区键，不接受模型或工具来源传入。 */
public record ToolEffectOwnerKey(String digest) {
    public ToolEffectOwnerKey {
        ToolEffectIntent.requireHash(digest);
    }

    public static ToolEffectOwnerKey from(ToolCatalogSnapshot.Identity identity) {
        var value = Map.<String, Object>of(
                "runId", identity.runId(),
                "applicationId", identity.applicationId(),
                "servicePrincipal", identity.servicePrincipal(),
                "userRef", identity.userRef(),
                "scopeDigest", identity.scopeDigest(),
                "scopes", identity.scopes().stream().sorted().toList(),
                "visibleClasses", identity.visibleClasses().stream().map(Enum::name).sorted().toList());
        return new ToolEffectOwnerKey(ProtocolJson.fingerprint(value, ProtocolJson.MAX_PAYLOAD_BYTES));
    }
}
