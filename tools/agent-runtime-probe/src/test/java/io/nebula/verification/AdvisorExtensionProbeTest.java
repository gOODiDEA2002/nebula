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
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 仅验证真实 SDK 扩展点，不把本地夹具当作完整运行时、Hy3 或业务验收。
 */
class AdvisorExtensionProbeTest {

    @Test
    void boot4ContextAndSdkCanUseOneControlledLoop() {
        Run run = new Run(tool("lookup"), text("accepted"));
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ChatClient.class, run::client);
            context.refresh();
            assertThat(context.getBean(ChatClient.class).prompt("question").call().content()).isEqualTo("accepted");
        }
        assertThat(run.modelCalls).isEqualTo(2);
        assertThat(run.toolCalls).isEqualTo(1);
        assertThat(run.rawCallbackCalls).isZero();
        assertThat(run.events).containsExactly("before", "model", "after", "tool", "before", "model", "after", "commit", "complete");
    }

    @Test
    void rejectedTextCanContinueInsideSdkWithoutSyntheticToolCall() {
        Run run = new Run(text("rejected"), text("accepted"));
        assertThat(run.execute()).isEqualTo("accepted");
        assertThat(run.modelCalls).isEqualTo(2);
        assertThat(run.toolCalls).isZero();
        assertThat(run.prompts.getLast().getInstructions()).anyMatch(m -> "repair proposal".equals(m.getText()));
    }

    @Test
    void parallelProposalUsesOneManagerAndOnlyProjectsPublicToolData() {
        Run run = new Run(tools("lookup", "lookup"), text("accepted"));
        assertThat(run.execute()).isEqualTo("accepted");
        assertThat(run.toolCalls).isEqualTo(2);
        assertThat(run.rawCallbackCalls).isZero();
        assertThat(run.prompts.getLast().getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(m -> m.getResponses().stream()).map(ToolResponseMessage.ToolResponse::responseData))
                .containsExactly("public-value", "public-value");
        assertThat(run.artifacts).containsExactly("internal-value", "internal-value");
        assertThat(run.usedTokens).isEqualTo(24);
    }

    @Test
    void unknownOrPhaseDeniedToolNeverExecutesRemoteBinding() {
        for (String name : List.of("unknown", "lookup")) {
            Run run = new Run(tool(name));
            run.finalizeOnly = "lookup".equals(name);
            assertThatThrownBy(run::execute).isInstanceOf(IllegalStateException.class).hasMessage("TOOL_DENIED");
            assertThat(run.toolCalls).isZero();
            assertThat(run.rawCallbackCalls).isZero();
            assertThat(run.events).doesNotContain("complete");
        }
    }

    @Test
    void finalizationCanHideAllToolsWhileKeepingSdkLoopHooks() {
        Run run = new Run(text("accepted"));
        run.finalizeOnly = true;
        run.execute();
        assertThat(((ToolCallingChatOptions) run.prompts.getFirst().getOptions()).getToolCallbacks()).isEmpty();
        assertThat(run.events).containsExactly("before", "model", "after", "commit", "complete");
    }

    @Test
    void modelBudgetBoundsNonToolRepairAndHasNoHiddenRetry() {
        Run run = new Run(text("rejected"), text("rejected"), text("accepted"));
        run.maxModelCalls = 2;
        assertThatThrownBy(run::execute).isInstanceOf(IllegalStateException.class).hasMessage("MODEL_BUDGET");
        assertThat(run.modelCalls).isEqualTo(2);
        assertThat(run.toolCalls).isZero();
        assertThat(run.events).doesNotContain("complete");
    }

    @Test
    void failedCommitCannotPublishSuccessOrRetryTheModel() {
        Run run = new Run(text("accepted"));
        run.failCommit = true;
        assertThatThrownBy(run::execute).isInstanceOf(IllegalStateException.class).hasMessage("COMMIT_FAILED");
        assertThat(run.modelCalls).isEqualTo(1);
        assertThat(run.events).endsWith("commit").doesNotContain("complete");
    }

    @Test
    void independentRunsDoNotShareAdvisorMutableState() {
        Run first = new Run(tool("lookup"), text("accepted"));
        Run second = new Run(text("accepted"));
        first.execute();
        second.execute();
        assertThat(second.toolCalls).isZero();
        assertThat(second.artifacts).isEmpty();
        assertThat(first.modelCalls).isEqualTo(2);
        assertThat(second.modelCalls).isEqualTo(1);
    }

    static ChatResponse text(String value) {
        return response(new AssistantMessage(value));
    }

    static ChatResponse tool(String name) {
        return tools(name);
    }

    static ChatResponse tools(String... names) {
        List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            calls.add(new AssistantMessage.ToolCall("call-" + i, "function", names[i], "{}"));
        }
        return response(AssistantMessage.builder().content("").toolCalls(calls).build());
    }

    static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)), ChatResponseMetadata.builder()
                .usage(new DefaultUsage(10, 2)).build());
    }

    static final class Run implements ChatModel, ToolCallingManager {
        final Deque<ChatResponse> responses;
        final List<String> events = new ArrayList<>();
        final List<String> artifacts = new ArrayList<>();
        final List<Prompt> prompts = new ArrayList<>();
        int modelCalls;
        int toolCalls;
        int rawCallbackCalls;
        int usedTokens;
        int maxModelCalls = 8;
        boolean needsAnotherTurn;
        boolean finalizeOnly;
        boolean failCommit;

        Run(ChatResponse... responses) {
            this.responses = new ArrayDeque<>(List.of(responses));
        }

        ChatClient client() {
            return ChatClient.builder(this, ObservationRegistry.NOOP, null, null, new GovernedBuilder(this))
                    .defaultOptions(toolOptions().mutate()).build();
        }

        String execute() {
            return client().prompt("question").call().content();
        }

        @Override
        public ChatOptions getOptions() {
            return toolOptions();
        }

        ChatOptions toolOptions() {
            return ToolCallingChatOptions.builder().toolCallbacks(new ToolCallback() {
                @Override
                public ToolDefinition getToolDefinition() {
                    return ToolDefinition.builder().name("lookup").description("Read a public fact")
                            .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}").build();
                }

                @Override
                public String call(String input) {
                    rawCallbackCalls++;
                    throw new IllegalStateException("RAW_CALLBACK_BYPASS");
                }
            }).build();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            modelCalls++;
            events.add("model");
            prompts.add(prompt);
            return responses.removeFirst();
        }

        @Override
        public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
            return options.getToolCallbacks().stream().map(ToolCallback::getToolDefinition).toList();
        }

        @Override
        public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
            List<Message> history = new ArrayList<>(prompt.getInstructions());
            history.add(response.getResult().getOutput());
            if (!response.hasToolCalls()) {
                history.add(new UserMessage("repair proposal"));
            } else {
                List<ToolResponseMessage.ToolResponse> results = new ArrayList<>();
                for (var call : response.getResult().getOutput().getToolCalls()) {
                    if (finalizeOnly || !"lookup".equals(call.name())) {
                        throw new IllegalStateException("TOOL_DENIED");
                    }
                    events.add("tool");
                    toolCalls++;
                    artifacts.add("internal-value");
                    results.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), "public-value"));
                }
                history.add(ToolResponseMessage.builder().responses(results).build());
            }
            return ToolExecutionResult.builder().conversationHistory(history).returnDirect(false).build();
        }
    }

    static final class GovernedBuilder extends ToolCallingAdvisor.Builder<GovernedBuilder> {
        private final Run run;

        GovernedBuilder(Run run) {
            this.run = run;
        }

        @Override
        protected ToolCallingAdvisor.Builder<?> newCopy() {
            return new GovernedBuilder(run);
        }

        @Override
        public ToolCallingAdvisor build() {
            return new GovernedAdvisor(run);
        }
    }

    static final class GovernedAdvisor extends ToolCallingAdvisor {
        private final Run run;

        GovernedAdvisor(Run run) {
            super(run, response -> run.needsAnotherTurn, DEFAULT_ORDER, true);
            this.run = run;
        }

        @Override
        protected ChatClientRequest doBeforeCall(ChatClientRequest request, CallAdvisorChain chain) {
            if (run.modelCalls >= run.maxModelCalls) {
                throw new IllegalStateException("MODEL_BUDGET");
            }
            run.events.add("before");
            if (!run.finalizeOnly) {
                return request;
            }
            return request.mutate().prompt(new Prompt(request.prompt().getInstructions(),
                    ToolCallingChatOptions.builder().toolCallbacks(List.of()).build())).build();
        }

        @Override
        protected ChatClientResponse doAfterCall(ChatClientResponse response, CallAdvisorChain chain) {
            run.events.add("after");
            run.usedTokens += response.chatResponse().getMetadata().getUsage().getTotalTokens();
            run.needsAnotherTurn = response.chatResponse().hasToolCalls()
                    || !"accepted".equals(response.chatResponse().getResult().getOutput().getText());
            return response;
        }

        @Override
        protected ChatClientResponse doFinalizeLoop(ChatClientResponse response, CallAdvisorChain chain) {
            run.events.add("commit");
            if (run.failCommit) {
                throw new IllegalStateException("COMMIT_FAILED");
            }
            run.events.add("complete");
            return response;
        }
    }
}
