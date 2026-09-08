package io.nebula.ai.agent.recovery;

import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.artifact.EntityRef;
import io.nebula.ai.agent.budget.AgentBudgetSnapshot;
import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.event.EventPosition;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RecoveryTestSupport {
    static final String NOW = "2026-09-06T00:10:00Z";
    static final String PAST = "2026-09-06T00:02:00Z";
    static final String FUTURE = "2026-09-06T00:20:00Z";

    private RecoveryTestSupport() { }

    static AgentRunSnapshot snapshot(String status, long revision, String lease, String deadline, List<Artifact> artifacts) {
        var data = new LinkedHashMap<String, Object>();
        data.put("unknown", null);
        data.put("amount", new BigDecimal("25.0000000000000001"));
        data.put("originalSubjects", List.of("service-1", "service-2"));
        var request = new AgentRunRequest("1.0", "run", "session", "message", "task", "v1", data,
                AgentRunRequest.hash("task", "v1", data, null), null);
        var descriptor = new ToolCatalogSnapshot.Descriptor("lookup", "local.v1", "lookup_wire", "catalog-v1", true,
                Set.of("read"), ToolCatalogSnapshot.DataClass.PUBLIC, "projection-v1",
                Map.of("type", "object", "additionalProperties", false), Map.of("type", "object"), Map.of("version", "v1"));
        var limits = new ExecutionBudget.Limits(8, 64, 128, 400_000, 40_000);
        var deadlines = new ExecutionBudget.Deadlines(60_000, 90_000, 120_000, 1);
        var counters = new ExecutionBudget.Snapshot(2, 3, 4, 1, 2, 321, 456, true, 1, null);
        return new AgentRunSnapshot("1.0", "run", revision, status, request,
                new TaskPolicyVersion("task", "v1", "catalog-v1", "v1", "v1", "projection-v1"), List.of(descriptor),
                new AgentBudgetSnapshot(limits, deadlines, counters, 1, 2), "VERIFY", data, artifacts,
                List.of(new EntityRef("example", "SERVICE", "service-1"), new EntityRef("example", "SERVICE", "service-2")),
                lease, deadline, revision * EventPosition.SEQUENCE_BLOCK, null);
    }

    static Artifact artifact() {
        var value = new LinkedHashMap<String, Object>();
        value.put("unverified", null); value.put("value", new BigDecimal("1.0000000000000001"));
        return new Artifact("artifact-1", "SERVICE_CHECK", "v1", value, List.of("evidence-1"), "PARTIAL", PAST);
    }

    static AgentRunSnapshot active() { return snapshot("RUNNING", 7, PAST, PAST, List.of(artifact())); }

    static AgentRunSnapshot terminal(AgentRunSnapshot value, RecoveryDecision decision) {
        return new AgentRunSnapshot(value.schemaVersion(), value.runId(), value.revision() + 1, decision.status(), value.request(),
                value.policy(), value.catalog(), value.budget(), value.phase(), value.state(), value.artifacts(), value.entities(),
                value.leaseUntil(), value.runDeadline(), (value.revision() + 1) * EventPosition.SEQUENCE_BLOCK, decision.reasonCode());
    }

    static AgentExecutionContext context(String runId, String user) {
        // 应用时钟故意不同；恢复只能使用 store 提供的数据库观察时间。
        return new AgentExecutionContext(new ToolCatalogSnapshot.Identity(runId, "app", "svc", user, "scope", Set.of("recover"), Set.of()),
                new ExecutionBudget(new ExecutionBudget.Limits(2, 2, 2, 1000, 100),
                        new ExecutionBudget.Deadlines(1, 2, 5000, 1), () -> 0),
                new CancellationSignal(), Clock.fixed(Instant.parse("2040-01-01T00:00:00Z"), ZoneOffset.UTC), "trace");
    }
}
