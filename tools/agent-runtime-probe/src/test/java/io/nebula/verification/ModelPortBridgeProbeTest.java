package io.nebula.verification;

import io.nebula.ai.core.model.ChatMessage;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ToolCall;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 仅验证 Nebula 完整轮次协议与 SDK 之间可桥接，不替换 Hy3 传输。 */
public class ModelPortBridgeProbeTest {
    private static final RunContext CONTEXT = new RunContext("owner-not-for-model", Instant.MAX, new AtomicBoolean());

    @Test
    void fullMessagesAndMultipleToolResultsKeepIdentityAndArguments() {
        AtomicReference<ChatRequest> received = new AtomicReference<>();
        Bridge bridge = new Bridge((request, context) -> {
            assertThat(context).isSameAs(CONTEXT);
            received.set(request);
            return io.nebula.ai.core.model.ChatResponse.builder().content("answer")
                    .finishReason("stop").usage(new io.nebula.ai.core.model.ChatResponse.Usage(17, 3, 20)).build();
        }, CONTEXT);
        var assistant = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{\"q\":\"物位\"}"),
                new AssistantMessage.ToolCall("c2", "function", "second", "{}"))).build();
        var results = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("c1", "first", "{\"found\":true}"),
                new ToolResponseMessage.ToolResponse("c2", "second", "{\"found\":false}"))).build();
        ChatResponse response = bridge.call(new Prompt(List.of(new SystemMessage("system"), new UserMessage("question"),
                assistant, results), ToolCallingChatOptions.builder().model("test-route").maxTokens(512)
                .temperature(0.2).topP(0.7).stopSequences(List.of("END")).build()));

        assertThat(received.get().getMessages()).extracting(ChatMessage::getRole).containsExactly(
                ChatMessage.MessageRole.SYSTEM, ChatMessage.MessageRole.USER, ChatMessage.MessageRole.ASSISTANT,
                ChatMessage.MessageRole.TOOL_RESPONSE, ChatMessage.MessageRole.TOOL_RESPONSE);
        assertThat(received.get().getMessages().get(2).getToolCalls()).extracting(ToolCall::getId).containsExactly("c1", "c2");
        assertThat(received.get().getMessages().get(3).getToolCallId()).isEqualTo("c1");
        assertThat(received.get().getMessages().get(4).getToolCallId()).isEqualTo("c2");
        assertThat(received.get().getModel()).isEqualTo("test-route");
        assertThat(received.get().getMaxTokens()).isEqualTo(512);
        assertThat(received.get().getStop()).containsExactly("END");
        assertThat(JsonMapper.shared().writeValueAsString(received.get())).doesNotContain(CONTEXT.owner());
        assertThat(response.getMetadata().getUsage().getTotalTokens()).isEqualTo(20);
        assertThat(response.getResult().getMetadata().getFinishReason()).isEqualTo("stop");
    }

    @Test
    void malformedToolArgumentsArePreservedForExecutorSchemaRejection() {
        Bridge bridge = new Bridge((request, context) -> io.nebula.ai.core.model.ChatResponse.builder()
                .content(null).finishReason("tool_calls").toolCalls(List.of(
                        new ToolCall("a", "lookup", "{bad"), new ToolCall("b", "lookup", "{}"))).build(), CONTEXT);
        ChatResponse response = bridge.call(new Prompt("question", bridge.getOptions()));
        assertThat(response.getResult().getOutput().getToolCalls()).extracting(AssistantMessage.ToolCall::arguments)
                .containsExactly("{bad", "{}");
        assertThat(response.getResult().getOutput().getText()).isEmpty();
    }

    @Test
    void unknownAndPartialUsageCannotMasqueradeAsMeasuredZero() {
        for (var usage : java.util.Arrays.asList(null, new io.nebula.ai.core.model.ChatResponse.Usage(10, null, null),
                new io.nebula.ai.core.model.ChatResponse.Usage(10, 2, null))) {
            Bridge bridge = new Bridge((request, context) -> io.nebula.ai.core.model.ChatResponse.builder()
                    .content("answer").finishReason("length").usage(usage).build(), CONTEXT);
            ChatResponse response = bridge.call(new Prompt("question", bridge.getOptions()));
            assertThat(response.getMetadata().<Boolean>get("usageKnown")).isFalse();
            if (usage != null) {
                assertThat(response.getMetadata().<Integer>get("measuredPromptTokens")).isEqualTo(10);
            }
            assertThat(response.getResult().getMetadata().getFinishReason()).isEqualTo("length");
        }
    }

    @Test
    void deadlineAndCancellationRejectBeforeGatewayAndDoNotRetry() {
        AtomicInteger attempts = new AtomicInteger();
        for (var context : List.of(new RunContext("owner", Instant.EPOCH, new AtomicBoolean()),
                new RunContext("owner", Instant.MAX, new AtomicBoolean(true)))) {
            Bridge bridge = new Bridge((request, identity) -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("must not execute");
            }, context);
            assertThatThrownBy(() -> bridge.call(new Prompt("question", bridge.getOptions())))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(attempts).hasValue(0);
    }

    @Test
    void failurePassesThroughExactlyOnceAndGenericOptionsFailClosed() {
        AtomicInteger attempts = new AtomicInteger();
        RuntimeException failure = new IllegalStateException("PROVIDER_QUOTA");
        Bridge bridge = new Bridge((request, context) -> {
            attempts.incrementAndGet();
            throw failure;
        }, CONTEXT);
        assertThatThrownBy(() -> bridge.call(new Prompt("question", bridge.getOptions()))).isSameAs(failure);
        assertThat(attempts).hasValue(1);
        assertThatThrownBy(() -> bridge.call(new Prompt("question", ChatOptions.builder().build())))
                .hasMessage("TOOL_OPTIONS_REQUIRED");
        assertThat(attempts).hasValue(1);
    }

    @Test
    void sdkLoopCallsNebulaPortWithoutASecondModelOrToolLoop() {
        var run = new AdvisorExtensionProbeTest.Run();
        List<ChatRequest> requests = new ArrayList<>();
        Bridge bridge = new Bridge((request, context) -> {
            requests.add(request);
            run.modelCalls++;
            if (run.modelCalls == 1) {
                return io.nebula.ai.core.model.ChatResponse.builder().content("").finishReason("tool_calls")
                        .usage(new io.nebula.ai.core.model.ChatResponse.Usage(10, 2, 12))
                        .toolCalls(List.of(new ToolCall("c1", "lookup", "{}"))).build();
            }
            return io.nebula.ai.core.model.ChatResponse.builder().content("accepted").finishReason("stop")
                    .usage(new io.nebula.ai.core.model.ChatResponse.Usage(15, 2, 17)).build();
        }, CONTEXT);
        var client = org.springframework.ai.chat.client.ChatClient.builder(bridge,
                io.micrometer.observation.ObservationRegistry.NOOP, null, null,
                new AdvisorExtensionProbeTest.GovernedBuilder(run)).defaultOptions(run.toolOptions().mutate()).build();
        assertThat(client.prompt("question").call().content()).isEqualTo("accepted");
        assertThat(requests).hasSize(2);
        assertThat(requests.getFirst().getTools()).extracting(io.nebula.ai.core.model.ToolDefinition::getName)
                .containsExactly("lookup");
        assertThat(requests.getLast().getMessages()).extracting(ChatMessage::getRole)
                .contains(ChatMessage.MessageRole.ASSISTANT, ChatMessage.MessageRole.TOOL_RESPONSE);
        assertThat(run.toolCalls).isEqualTo(1);
        assertThat(run.rawCallbackCalls).isZero();
        assertThat(run.usedTokens).isEqualTo(29);
    }

    public record RunContext(String owner, Instant deadline, AtomicBoolean cancelled,
                             java.util.function.BooleanSupplier expired) {
        public RunContext(String owner, Instant deadline, AtomicBoolean cancelled) {
            this(owner, deadline, cancelled, () -> !Instant.now().isBefore(deadline));
        }

        void check() {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("CANCELLED");
            }
            if (expired.getAsBoolean()) {
                throw new IllegalStateException("DEADLINE");
            }
        }
    }

    @Test
    void connectedContextUsesRunClockInsteadOfReinterpretingUtcMetadata() {
        var expired = new AtomicBoolean();
        var context = new RunContext("owner", Instant.EPOCH, new AtomicBoolean(), expired::get);
        context.check();
        expired.set(true);
        assertThatThrownBy(context::check).hasMessage("DEADLINE");
    }

    public static final class Bridge implements ChatModel {
        private final BiFunction<ChatRequest, RunContext, io.nebula.ai.core.model.ChatResponse> gateway;
        private final RunContext context;

        public Bridge(BiFunction<ChatRequest, RunContext, io.nebula.ai.core.model.ChatResponse> gateway, RunContext context) {
            this.gateway = gateway;
            this.context = context;
        }

        @Override
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().build();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            context.check();
            if (!(prompt.getOptions() instanceof ToolCallingChatOptions options)) {
                throw new IllegalArgumentException("TOOL_OPTIONS_REQUIRED");
            }
            var callbacks = options.getToolCallbacks() == null ? List.<org.springframework.ai.tool.ToolCallback>of()
                    : options.getToolCallbacks();
            ChatRequest request = ChatRequest.builder().messages(messages(prompt)).model(options.getModel())
                    .maxTokens(options.getMaxTokens()).temperature(options.getTemperature()).topP(options.getTopP())
                    .frequencyPenalty(options.getFrequencyPenalty()).presencePenalty(options.getPresencePenalty())
                    .stop(options.getStopSequences()).tools(callbacks.stream().map(callback -> {
                        var definition = callback.getToolDefinition();
                        @SuppressWarnings("unchecked")
                        Map<String, Object> schema = JsonMapper.shared().readValue(definition.inputSchema(), Map.class);
                        return new io.nebula.ai.core.model.ToolDefinition(definition.name(), definition.description(), schema);
                    }).toList()).toolChoice(callbacks.isEmpty() ? "none" : "auto").build();
            var result = gateway.apply(request, context);
            context.check();
            var usage = result.getUsage();
            boolean known = usage != null && usage.getPromptTokens() != null && usage.getCompletionTokens() != null
                    && usage.getTotalTokens() != null;
            var metadata = ChatResponseMetadata.builder().keyValue("usageKnown", known);
            if (usage != null && usage.getPromptTokens() != null) {
                metadata.keyValue("measuredPromptTokens", usage.getPromptTokens());
            }
            if (usage != null && usage.getCompletionTokens() != null) {
                metadata.keyValue("measuredCompletionTokens", usage.getCompletionTokens());
            }
            if (known) {
                metadata.usage(new DefaultUsage(usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens()));
            }
            var calls = result.getToolCalls() == null ? List.<ToolCall>of() : result.getToolCalls();
            var output = AssistantMessage.builder().content(Objects.toString(result.getContent(), ""))
                    .toolCalls(calls.stream().map(call -> new AssistantMessage.ToolCall(call.getId(), "function",
                            call.getName(), call.getArgumentsJson())).toList()).build();
            return new ChatResponse(List.of(new Generation(output,
                    ChatGenerationMetadata.builder().finishReason(result.getFinishReason()).build())), metadata.build());
        }

        private List<ChatMessage> messages(Prompt prompt) {
            List<ChatMessage> messages = new ArrayList<>();
            for (var message : prompt.getInstructions()) {
                switch (message) {
                    case SystemMessage system -> messages.add(ChatMessage.system(system.getText()));
                    case UserMessage user -> messages.add(ChatMessage.user(user.getText()));
                    case AssistantMessage assistant -> messages.add(ChatMessage.assistantToolCalls(assistant.getText(),
                            assistant.getToolCalls().stream().map(call -> new ToolCall(call.id(), call.name(), call.arguments())).toList()));
                    case ToolResponseMessage tool -> tool.getResponses().forEach(result ->
                            messages.add(ChatMessage.toolResponse(result.id(), result.name(), result.responseData())));
                    default -> throw new IllegalArgumentException("UNSUPPORTED_MESSAGE");
                }
            }
            return List.copyOf(messages);
        }
    }
}
