package io.nebula.ai.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolEffectContractTest {
    private static final Map<String, Object> SCHEMA = Map.of("type", "object", "additionalProperties", false);

    @Test
    void effectRecordAcceptsOnlyV2AndMonotonicIdentityPreservingTransitions() {
        var owner = new ToolEffectOwnerKey("d".repeat(64));
        var prepared = new ToolEffectRecord("2.0", owner.digest(), "operation", "run", "replace", "integration-guide.md",
                "a".repeat(64), "b".repeat(64), "c".repeat(64), null,
                ToolEffectState.PREPARED, 0, "2026-09-18T00:00:00Z", null);
        var applied = prepared.transition(ToolEffectState.APPLIED, "c".repeat(64),
                "2026-09-18T00:00:01Z", null);

        assertThat(applied.revision()).isEqualTo(1);
        assertThat(applied.reference().state()).isEqualTo(ToolEffectState.APPLIED);
        assertThatThrownBy(() -> applied.transition(ToolEffectState.PREPARED, null,
                "2026-09-18T00:00:02Z", null)).hasMessage("INVALID_EFFECT_TRANSITION");
        assertThatThrownBy(() -> new ToolEffectRecord("1.0", owner.digest(), "operation", "run", "replace", "target",
                "a".repeat(64), "b".repeat(64), "c".repeat(64), null,
                ToolEffectState.PREPARED, 0, "2026-09-18T00:00:00Z", null)).hasMessage("INVALID_EFFECT_VERSION");
    }

    @Test
    void ownerKeyIncludesTheCompleteTrustedIdentity() {
        var first = new ToolCatalogSnapshot.Identity("run", "app", "service", "user", "scope",
                Set.of("write"), Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
        var otherUser = new ToolCatalogSnapshot.Identity("run", "app", "service", "other", "scope",
                Set.of("write"), Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));

        assertThat(ToolEffectOwnerKey.from(first)).isNotEqualTo(ToolEffectOwnerKey.from(otherUser));
        assertThat(ToolEffectOwnerKey.from(first).digest()).matches("[0-9a-f]{64}");
    }

    @Test
    void controlledWriteBindingRequiresControlledSourceAndPersistentStore() {
        var descriptor = ToolCatalogSnapshot.Descriptor.controlledWrite("replace", "replace.local", "replace_text", "v2",
                Set.of("write"), ToolCatalogSnapshot.DataClass.DELEGATED, "p2", SCHEMA, SCHEMA, Map.of());
        var readSource = new AgentToolSource() {
            public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of(descriptor)); }
            public AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context) { return null; }
        };
        var planner = (ToolPlanner) (run, arguments, context) -> null;
        var projector = new ToolResultProjector() {
            public String version() { return "p2"; }
            public ToolProjection project(AgentToolResult result, AgentExecutionContext context) { return null; }
        };

        assertThatThrownBy(() -> new ToolBinding(descriptor, readSource, planner, projector,
                new ToolResultLimits(1024, 512), Duration.ofSeconds(1)))
                .hasMessage("CONTROLLED_WRITE_SOURCE_REQUIRED");
    }

    @Test
    void controlledSourceCannotUseTheOrdinaryInvokeEntryPoint() {
        ControlledWriteToolSource source = new ControlledWriteToolSource() {
            public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of()); }
            public ToolEffectPreparation prepareEffect(ToolInvocation invocation,
                                                       AgentExecutionContext context) { return null; }
            public ToolExecutionOutcome invokePrepared(ToolInvocation invocation, ToolEffectRecord prepared,
                                                       ToolEffectOwnerKey owner, ToolEffectStore store,
                                                       AgentExecutionContext context) { return null; }
            public ToolExecutionOutcome inspectEffect(ToolInvocation invocation, String operationId,
                                                      ToolEffectOwnerKey owner, ToolEffectStore store,
                                                      AgentExecutionContext context) {
                return null;
            }
        };

        assertThatThrownBy(() -> source.invoke(null, null)).hasMessage("CONTROLLED_WRITE_REQUIRES_PREPARED");
    }
}
