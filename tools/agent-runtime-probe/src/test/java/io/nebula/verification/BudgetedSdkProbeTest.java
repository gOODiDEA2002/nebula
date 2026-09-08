package io.nebula.verification;

import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.nebula.verification.ExecutionBudget.Purpose.EXECUTION;
import static io.nebula.verification.ExecutionBudget.Purpose.FINALIZATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 真实 SDK 驱动与共同账本联用；模型、来源和存储均为确定性夹具。 */
class BudgetedSdkProbeTest {
    private static final String ACCEPTED = "{\"answer\":\"supported\"}";

    @Test
    void sdkAndNestedModelAttemptsShareOneBudgetAndKeepFinalReservation() {
        var run = new Harness(3, 4, 100, calls("lookup"), answer(ACCEPTED));
        run.cost = new ExecutionBudget.Cost(2, 1, 20);
        assertThat(run.execute()).isEqualTo("COMPLETED");
        assertThat(run.sdkModelCalls).isEqualTo(2);
        assertThat(run.budget.snapshot().models()).isEqualTo(3);
        assertThat(run.budget.snapshot().remote()).isEqualTo(2);
        assertThat(run.budget.snapshot().chargedTokens()).isEqualTo(44);
        assertThat(run.budget.snapshot().estimatedAttempts()).isEqualTo(1);
        assertThat(run.budget.snapshot().reservedTokens()).isZero();
        assertThat(run.rawCalls).isZero();
        assertThat(run.events).endsWith("commit:COMPLETED", "event:COMPLETED");
        assertThat(((ToolCallingChatOptions) run.prompts.getLast().getOptions()).getToolCallbacks()).isEmpty();
    }

    @Test
    void allToolsReserveInResponseOrderBeforeAnySourceDispatch() {
        var run = new Harness(4, 3, 100, calls("lookup", "lookup"), answer(ACCEPTED));
        run.cost = new ExecutionBudget.Cost(2, 0, 0);
        assertThat(run.execute()).isEqualTo("COMPLETED");
        assertThat(run.budget.snapshot().tools()).isEqualTo(1);
        assertThat(run.budget.snapshot().remote()).isEqualTo(2);
        assertThat(run.events).containsSubsequence("admit:call-0", "deny:call-1", "source:call-0");
        var replies = run.prompts.getLast().getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(m -> m.getResponses().stream()).toList();
        assertThat(replies).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("call-0", "call-1");
        assertThat(replies).extracting(ToolResponseMessage.ToolResponse::responseData)
                .containsExactly("public-fact", "DENIED:REMOTE_LIMIT");
    }

    @Test
    void unknownAndIdentityDeniedCallsProducePairedRejectionsWithZeroSourceCalls() {
        for (boolean denied : List.of(false, true)) {
            var run = new Harness(4, 4, 100, calls(denied ? "lookup" : "unknown"), answer(ACCEPTED));
            run.identityAllowed = !denied;
            run.execute();
            assertThat(run.budget.snapshot().remote()).isZero();
            assertThat(run.budget.snapshot().tools()).isZero();
            assertThat(run.rawCalls).isZero();
            assertThat(run.events).contains("deny:call-0");
        }
    }

    @Test
    void schemaAndSemanticRejectionsShareOneRepairLimitInsideSdk() {
        var run = new Harness(6, 4, 180, answer("{broken"), answer("{\"answer\":\"unsupported\"}"), answer(ACCEPTED));
        run.maxRepairs = 1;
        assertThat(run.execute()).isEqualTo("FAILED");
        assertThat(run.sdkModelCalls).isEqualTo(2);
        assertThat(run.semanticChecks).isEqualTo(1);
        assertThat(run.repairs).isEqualTo(2);
        assertThat(run.events).contains("checkpoint:rejected", "stop:REPAIR_LIMIT")
                .doesNotContain("event:COMPLETED");
        assertThat(run.prompts.getLast().getInstructions()).anyMatch(m -> "repair proposal".equals(m.getText()));
    }

    @Test
    void rejectedProposalCanBeRepairedWithoutSyntheticTools() {
        var run = new Harness(4, 4, 150, answer("{\"extra\":true}"), answer(ACCEPTED));
        assertThat(run.execute()).isEqualTo("COMPLETED");
        assertThat(run.semanticChecks).isEqualTo(1);
        assertThat(run.budget.snapshot().tools()).isZero();
        assertThat(run.sdkModelCalls).isEqualTo(2);
    }

    @Test
    void initialClarificationOrFailureCommitsWithoutAnyModel() {
        for (String status : List.of("CLARIFIED", "FAILED")) {
            var run = new Harness(2, 2, 100);
            run.initialTerminal = status;
            assertThat(run.execute()).isEqualTo(status);
            assertThat(run.sdkModelCalls).isZero();
            assertThat(run.events).containsExactly("commit:" + status, "event:" + status);
        }
    }

    @Test
    void maliciousToolCallInFinalizationCannotReachManager() {
        var run = new Harness(2, 2, 100, calls("lookup"));
        run.purpose = FINALIZATION;
        assertThat(run.execute()).isEqualTo("FAILED");
        assertThat(run.budget.snapshot().tools()).isZero();
        assertThat(run.events).contains("stop:POLICY_VIOLATION");
    }

    @Test
    void lateModelResultIsChargedButCannotBecomeAReportAfterCancellation() {
        var run = new Harness(2, 2, 100, answer(ACCEPTED));
        run.afterDispatch = run.budget::cancel;
        assertThat(run.execute()).isEqualTo("CANCELLED");
        assertThat(run.budget.snapshot().chargedTokens()).isEqualTo(12);
        assertThat(run.semanticChecks).isZero();
        assertThat(run.events).doesNotContain("event:COMPLETED").endsWith("commit:CANCELLED", "event:CANCELLED");
    }

    @Test
    void unavailableFinalUsageIsNotZeroAndACommitFailureCannotTriggerAnotherModel() {
        var unknown = new ChatResponse(List.of(new Generation(new AssistantMessage(ACCEPTED))),
                ChatResponseMetadata.builder().keyValue("usageKnown", false).build());
        var run = new Harness(2, 2, 100, unknown);
        run.purpose = FINALIZATION;
        run.failCommit = true;
        assertThatThrownBy(run::execute).isInstanceOf(CommitFailure.class);
        assertThat(run.sdkModelCalls).isEqualTo(1);
        assertThat(run.budget.snapshot().chargedTokens()).isEqualTo(20);
        assertThat(run.budget.snapshot().estimatedAttempts()).isEqualTo(1);
        assertThat(run.events).containsExactly("commit:COMPLETED");
    }

    @Test
    void nestedModelCannotConsumeTheReservedFinalAttempt() {
        var run = new Harness(2, 4, 100, calls("lookup"), answer(ACCEPTED));
        run.cost = new ExecutionBudget.Cost(1, 1, 20);
        run.execute();
        assertThat(run.budget.snapshot().models()).isEqualTo(2);
        assertThat(run.budget.snapshot().remote()).isZero();
        assertThat(run.events).contains("deny:call-0");
    }

    @Test
    void cancellationClosesAllPreviouslyAdmittedToolReservations() {
        var run = new Harness(4, 4, 100, calls("lookup", "lookup"));
        run.cancelInFirstSource = true;
        assertThat(run.execute()).isEqualTo("CANCELLED");
        assertThat(run.budget.snapshot().remote()).isEqualTo(1);
        assertThat(run.budget.snapshot().reservedRemote()).isZero();
        assertThat(run.events).contains("admit:call-0", "admit:call-1", "source:call-0")
                .doesNotContain("source:call-1", "event:COMPLETED");
    }

    static ChatResponse answer(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(10, 2)).keyValue("usageKnown", true).build());
    }

    static ChatResponse calls(String... names) {
        var toolCalls = new ArrayList<AssistantMessage.ToolCall>();
        for (int i = 0; i < names.length; i++) toolCalls.add(new AssistantMessage.ToolCall("call-" + i, "function", names[i], "{}"));
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(toolCalls).build())),
                ChatResponseMetadata.builder().usage(new DefaultUsage(10, 2)).keyValue("usageKnown", true).build());
    }

    static final class CommitFailure extends RuntimeException { }

    static final class Harness implements ChatModel, ToolCallingManager {
        private static final com.networknt.schema.Schema PROPOSAL = SchemaCompatibilityProbeTest.compile("""
                {"type":"object","required":["answer"],"additionalProperties":false,
                 "properties":{"answer":{"type":"string","maxLength":80}}}
                """);
        final ExecutionBudget budget;
        final ArrayDeque<ChatResponse> responses;
        final List<String> events = new ArrayList<>();
        final List<Prompt> prompts = new ArrayList<>();
        ExecutionBudget.Purpose purpose = EXECUTION;
        ExecutionBudget.Cost cost = new ExecutionBudget.Cost(1, 0, 0);
        int sdkModelCalls;
        int semanticChecks;
        int repairs;
        int maxRepairs = 2;
        int rawCalls;
        boolean again;
        boolean identityAllowed = true;
        boolean validEvidence;
        boolean failCommit;
        boolean cancelInFirstSource;
        String initialTerminal;
        String committed;
        Runnable afterDispatch = () -> { };
        java.util.function.Function<ExecutionBudget.ToolPermit, String> controlledSource;

        Harness(int modelLimit, int remoteLimit, long tokens, ChatResponse... responses) {
            this(ExecutionBudgetProbeTest.budget(modelLimit, 8, remoteLimit, tokens, new AtomicLong()), responses);
        }

        Harness(ExecutionBudget budget, ChatResponse... responses) {
            this.budget = budget;
            this.responses = new ArrayDeque<>(Arrays.asList(responses));
        }

        String execute() {
            if (initialTerminal != null) return commit(initialTerminal);
            try {
                ChatClient.builder(this, ObservationRegistry.NOOP, null, null, new Builder(this))
                        .defaultOptions(getOptions().mutate()).build().prompt("question").call().chatResponse();
                return committed;
            } catch (CommitFailure failure) {
                throw failure;
            } catch (IllegalStateException stop) {
                events.add("stop:" + stop.getMessage());
                return commit("CANCELLED".equals(budget.snapshot().stopReason()) ? "CANCELLED"
                        : validEvidence ? "PARTIAL" : "FAILED");
            }
        }

        String commit(String status) {
            budget.requireCommitTime();
            events.add("commit:" + status);
            if (failCommit) throw new CommitFailure();
            committed = status;
            events.add("event:" + status);
            return status;
        }

        @Override
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().toolCallbacks(new ToolCallback() {
                @Override public ToolDefinition getToolDefinition() {
                    return ToolDefinition.builder().name("lookup").description("Read public fact")
                            .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}").build();
                }
                @Override public String call(String input) {
                    rawCalls++;
                    throw new IllegalStateException("RAW_TOOL_BYPASS");
                }
            }).build();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            try (var permit = budget.model(purpose, purpose == EXECUTION ? 40 : 20)) {
                permit.start();
                sdkModelCalls++;
                prompts.add(prompt);
                var response = responses.removeFirst();
                afterDispatch.run();
                var usage = response.getMetadata().getUsage();
                boolean known = Boolean.TRUE.equals(response.getMetadata().get("usageKnown"));
                permit.settle(known ? new ExecutionBudget.Usage(usage.getPromptTokens().longValue(),
                        usage.getCompletionTokens().longValue(), usage.getTotalTokens().longValue()) : null);
                budget.requireCurrentResult(purpose);
                return response;
            }
        }

        @Override
        public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
            return options.getToolCallbacks().stream().map(ToolCallback::getToolDefinition).toList();
        }

        record Admitted(AssistantMessage.ToolCall call, ExecutionBudget.ToolPermit permit, String denial) { }

        @Override
        public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
            List<Message> history = new ArrayList<>(prompt.getInstructions());
            history.add(response.getResult().getOutput());
            if (!response.hasToolCalls()) {
                history.add(new UserMessage("repair proposal"));
            } else {
                List<Admitted> admitted = new ArrayList<>();
                for (var call : response.getResult().getOutput().getToolCalls()) {
                    try {
                        if (!identityAllowed || !"lookup".equals(call.name())) throw new IllegalStateException("TOOL_DENIED");
                        admitted.add(new Admitted(call, budget.tool(cost), null));
                        events.add("admit:" + call.id());
                    } catch (IllegalStateException denial) {
                        admitted.add(new Admitted(call, null, "DENIED:" + denial.getMessage()));
                        events.add("deny:" + call.id());
                    }
                }
                List<ToolResponseMessage.ToolResponse> results = new ArrayList<>();
                try {
                    for (var item : admitted) {
                        String data = item.denial();
                        if (item.permit() != null) {
                            try (var permit = item.permit()) {
                                events.add("source:" + item.call().id());
                                if (controlledSource != null) {
                                    data = controlledSource.apply(permit);
                                    budget.requireCurrentResult(EXECUTION);
                                } else {
                                    for (int i = 0; i < cost.remote(); i++) {
                                        permit.remoteAttempt();
                                        if (cancelInFirstSource) budget.cancel();
                                    }
                                    if (cost.models() > 0) {
                                        try (var model = permit.model(cost.tokens())) { model.start(); }
                                    }
                                    budget.requireCurrentResult(EXECUTION);
                                    validEvidence = true;
                                    data = "public-fact";
                                }
                            }
                        }
                        results.add(new ToolResponseMessage.ToolResponse(item.call().id(), item.call().name(), data));
                    }
                } finally {
                    for (var item : admitted) {
                        if (item.permit() != null) item.permit().close();
                    }
                }
                history.add(ToolResponseMessage.builder().responses(results).build());
                purpose = FINALIZATION;
            }
            return ToolExecutionResult.builder().conversationHistory(history).returnDirect(false).build();
        }

        void assess(ChatResponse response) {
            if (response.hasToolCalls()) {
                if (purpose == FINALIZATION) throw new IllegalStateException("POLICY_VIOLATION");
                again = true;
                return;
            }
            boolean accepted = false;
            tools.jackson.databind.JsonNode proposal;
            try {
                proposal = SchemaCompatibilityProbeTest.parse(response.getResult().getOutput().getText());
            } catch (RuntimeException invalidJson) {
                proposal = null;
            }
            // 解析失败不执行 Schema 或语义规则；校验器内部故障不能伪装成可修复的模型正文错误。
            if (proposal != null && PROPOSAL.validate(proposal).isEmpty()) {
                semanticChecks++;
                accepted = "supported".equals(proposal.path("answer").asString());
            }
            again = !accepted;
            if (again) {
                events.add("checkpoint:rejected");
                if (++repairs > maxRepairs) throw new IllegalStateException("REPAIR_LIMIT");
            }
        }
    }

    static final class Builder extends ToolCallingAdvisor.Builder<Builder> {
        private final Harness run;
        Builder(Harness run) { this.run = run; }
        @Override protected ToolCallingAdvisor.Builder<?> newCopy() { return new Builder(run); }
        @Override public ToolCallingAdvisor build() { return new Advisor(run); }
    }

    static final class Advisor extends ToolCallingAdvisor {
        private final Harness run;
        Advisor(Harness run) {
            super(run, response -> run.again, DEFAULT_ORDER, true);
            this.run = run;
        }
        @Override protected ChatClientRequest doBeforeCall(ChatClientRequest request, CallAdvisorChain chain) {
            if (run.purpose != FINALIZATION) return request;
            return request.mutate().prompt(new Prompt(request.prompt().getInstructions(),
                    ToolCallingChatOptions.builder().toolCallbacks(List.of()).build())).build();
        }
        @Override protected ChatClientResponse doAfterCall(ChatClientResponse response, CallAdvisorChain chain) {
            run.assess(response.chatResponse());
            return response;
        }
        @Override protected ChatClientResponse doFinalizeLoop(ChatClientResponse response, CallAdvisorChain chain) {
            run.commit("COMPLETED");
            return response;
        }
    }
}
