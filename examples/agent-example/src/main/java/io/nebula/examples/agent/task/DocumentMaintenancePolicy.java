package io.nebula.examples.agent.task;

import io.nebula.ai.agent.api.AgentTaskPolicy;
import io.nebula.ai.agent.artifact.Artifact;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.tool.*;
import io.nebula.examples.agent.tool.DocumentMaintenanceToolCatalog;
import io.nebula.examples.agent.support.ExampleWorkspace;

import java.time.Clock;
import java.util.*;

/** 根据已接受版本、读取和效果事实动态开放工具。 */
public final class DocumentMaintenancePolicy implements AgentTaskPolicy {
    private final Clock clock;
    public DocumentMaintenancePolicy(Clock clock) { this.clock = clock; }

    @Override public TaskAssessment assess(AgentRunView run) {
        Map<String, Object> s = run.state();
        String status = String.valueOf(s.get("lastToolStatus"));
        if (!Set.of("NONE", "OK").contains(status)) return assessment("FAIL", "FAILED", List.of());
        boolean searched = Boolean.TRUE.equals(s.get("searchSeen"));
        boolean read = Boolean.TRUE.equals(s.get("readSeen"));
        boolean release = Boolean.TRUE.equals(s.get("releaseFound"));
        String mode = String.valueOf(run.input().get("mode"));
        boolean explicit = Boolean.TRUE.equals(run.input().get("explicitModification"));
        String effect = String.valueOf(s.getOrDefault("effectState", "NONE"));
        if ("UNKNOWN".equals(effect) || "NOT_APPLIED".equals(effect)) return assessment("FAIL", "FAILED", List.of());
        if (searched && !release) return assessment("FINALIZE", "ANSWER", List.of());
        if ("query".equals(mode) && searched) return assessment("FINALIZE", "ANSWER", List.of());
        if (("preview".equals(mode) || !explicit) && searched && read) return assessment("FINALIZE", "ANSWER", List.of());
        if ("VERIFIED".equals(effect)) return assessment("FINALIZE", "ANSWER", List.of());
        if ("APPLIED".equals(effect)) return assessment("CONTINUE", "VERIFY", List.of(DocumentMaintenanceToolCatalog.READ));
        if (searched && read && release && documentLatest(s)) return assessment("FINALIZE", "ANSWER", List.of());
        var allowed = new ArrayList<String>();
        if (!searched) allowed.add(DocumentMaintenanceToolCatalog.SEARCH);
        if (!read && !"query".equals(mode)) allowed.add(DocumentMaintenanceToolCatalog.READ);
        if (searched && read && release && "apply".equals(mode) && explicit) allowed.add(DocumentMaintenanceToolCatalog.REPLACE);
        if (allowed.isEmpty()) return assessment("FAIL", "FAILED", List.of());
        return assessment("CONTINUE", "GATHER", allowed);
    }

    @Override public TaskUpdate acceptToolResult(AgentRunView run, AgentToolResult result) {
        return acceptToolOutcome(run, ToolExecutionOutcome.readOnly(result));
    }

    @Override public TaskUpdate acceptToolOutcome(AgentRunView run, ToolExecutionOutcome outcome) {
        AgentToolResult result = outcome.result();
        var state = new LinkedHashMap<String, Object>(run.state());
        state.put("lastToolStatus", result.status());
        if (DocumentMaintenanceToolCatalog.SEARCH.equals(result.toolId()) && "OK".equals(result.status())) {
            state.put("searchSeen", true); state.put("catalogRevision", result.modelView().get("catalogRevision"));
            List<?> releases = (List<?>) result.modelView().get("releases");
            state.put("releaseFound", !releases.isEmpty());
            if (!releases.isEmpty()) {
                @SuppressWarnings("unchecked") Map<String, Object> latest = (Map<String, Object>) releases.getFirst();
                state.put("releaseRef", latest.get("releaseRef")); state.put("targetVersion", latest.get("version"));
            }
        } else if (DocumentMaintenanceToolCatalog.READ.equals(result.toolId()) && "OK".equals(result.status())) {
            state.put("readSeen", true); state.put("documentHash", result.modelView().get("contentHash"));
            state.put("documentContent", result.modelView().get("content"));
            if (Objects.equals(state.get("expectedAfterHash"), result.modelView().get("contentHash"))) state.put("effectState", "VERIFIED");
        } else if (DocumentMaintenanceToolCatalog.REPLACE.equals(result.toolId()) && outcome.effect() != null) {
            state.put("effectState", outcome.effect().state().name()); state.put("operationId", outcome.effect().operationId());
            state.put("expectedAfterHash", outcome.effect().intendedAfterHash()); state.put("diff", result.modelView().get("diff"));
        }
        addProposedDiff(run, state);
        return new TaskUpdate("1.0", run.runId(), state, List.of(), List.of());
    }

    @Override public FinalizationResult finalizeResult(AgentRunView run, ValidatedProposal proposal) {
        String mode = String.valueOf(run.input().get("mode"));
        Map<String, Object> state = run.state();
        String expected;
        if (!Boolean.TRUE.equals(state.get("releaseFound"))) expected = "NO_MATCH";
        else if ("query".equals(mode)) expected = "ANSWERED";
        else if ("preview".equals(mode) || !Boolean.TRUE.equals(run.input().get("explicitModification"))) expected = "PROPOSED";
        else if ("VERIFIED".equals(state.get("effectState"))) expected = "UPDATED";
        else if (documentLatest(state)) expected = "UNCHANGED";
        else return rejected("WRITE_VERIFICATION_REQUIRED");
        if (!expected.equals(proposal.payload().get("outcome"))) return rejected("OUTCOME_MISMATCH");
        @SuppressWarnings("unchecked") List<String> citations = (List<String>) proposal.payload().get("citations");
        if (!validCitations(expected, state, citations)) return rejected("CITATION_EVIDENCE_MISMATCH");
        String answer = groundedAnswer(expected, run, state);
        var payload = new LinkedHashMap<String, Object>();
        payload.put("outcome", expected); payload.put("answer", answer);
        copy(state, payload, "releaseRef", "targetVersion", "documentHash", "operationId", "diff", "effectState");
        var artifact = new Artifact("document-result", "DOCUMENT_RESULT", "1.0", payload, List.of(), "COMPLETE", clock.instant().toString());
        return new FinalizationResult("1.0", "COMPLETE", List.of(artifact), List.of(), List.of());
    }

    @Override public TerminalDecision finishWithAvailableResult(AgentRunView run, StopReason reason) {
        return new TerminalDecision("1.0", reason == StopReason.CANCELLED ? "CANCELLED" : "FAILED", reason.name(), List.of(), List.of());
    }

    private static TaskAssessment assessment(String decision, String phase, List<String> tools) {
        return new TaskAssessment("1.0", decision, phase, tools, List.of(), null);
    }
    private static FinalizationResult rejected(String code) { return new FinalizationResult("1.0", "REJECTED", List.of(), List.of(), List.of(code)); }
    private static boolean documentLatest(Map<String, Object> state) {
        List<String> dependencyLines = String.valueOf(state.getOrDefault("documentContent", "")).lines()
                .filter(line -> line.startsWith("当前依赖：Atlas SDK ")).toList();
        return dependencyLines.size() == 1 && dependencyLines.getFirst().equals("当前依赖：Atlas SDK 1.4.2");
    }
    private static boolean validCitations(String outcome, Map<String, Object> state, List<String> citations) {
        if (citations == null || citations.isEmpty()) return false;
        Set<String> accepted = new HashSet<>();
        copyString(state, accepted, "catalogRevision"); copyString(state, accepted, "releaseRef");
        if (Boolean.TRUE.equals(state.get("readSeen"))) accepted.add(io.nebula.examples.agent.support.ExampleWorkspace.DOCUMENT);
        if (!accepted.containsAll(citations) || citations.size() != new HashSet<>(citations).size()) return false;
        if ("NO_MATCH".equals(outcome)) return citations.equals(List.of(String.valueOf(state.get("catalogRevision"))));
        if (!citations.contains(String.valueOf(state.get("releaseRef")))) return false;
        return "ANSWERED".equals(outcome) || citations.contains(io.nebula.examples.agent.support.ExampleWorkspace.DOCUMENT);
    }
    private static void addProposedDiff(AgentRunView run, Map<String, Object> state) {
        if (state.containsKey("effectState")) return;
        if (!Boolean.TRUE.equals(state.get("releaseFound")) || !Boolean.TRUE.equals(state.get("readSeen"))) return;
        String oldLine = exactDependencyLine(String.valueOf(state.get("documentContent")));
        String newLine = "当前依赖：" + run.input().get("product") + " " + state.get("targetVersion");
        state.put("diff", "-" + oldLine + "\n+" + newLine);
    }
    private static String exactDependencyLine(String content) {
        return content.lines().filter(line -> line.matches("当前依赖：Atlas SDK 1\\.[0-9]+\\.[0-9]+"))
                .reduce((first, second) -> { throw new IllegalArgumentException("DEPENDENCY_LINE_NOT_UNIQUE"); })
                .orElseThrow(() -> new IllegalArgumentException("DEPENDENCY_LINE_MISSING"));
    }
    private static String groundedAnswer(String outcome, AgentRunView run, Map<String, Object> state) {
        String product = String.valueOf(run.input().get("product"));
        return switch (outcome) {
            case "NO_MATCH" -> "冻结版本目录中没有 " + product + " 1.x stable 版本。";
            case "ANSWERED" -> product + " 1.x 最新稳定版本是 " + state.get("targetVersion") + "（" + state.get("releaseRef") + "）。";
            case "PROPOSED" -> "建议按以下差异更新 " + ExampleWorkspace.DOCUMENT + "：\n" + state.get("diff");
            case "UPDATED" -> "已更新并核验 " + ExampleWorkspace.DOCUMENT + "：\n" + state.get("diff");
            case "UNCHANGED" -> ExampleWorkspace.DOCUMENT + " 已是 " + product + " " + state.get("targetVersion") + "。";
            default -> throw new IllegalArgumentException("INVALID_DOCUMENT_OUTCOME");
        };
    }
    private static void copyString(Map<String, Object> from, Set<String> to, String key) {
        if (from.get(key) != null) to.add(String.valueOf(from.get(key)));
    }
    private static void copy(Map<String, Object> from, Map<String, Object> to, String... keys) {
        for (String key : keys) if (from.get(key) != null) to.put(key, from.get(key));
    }
}
