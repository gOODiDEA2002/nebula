package io.nebula.ai.spring.agent;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.AgentModelExecutor;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.model.AgentModelProfile;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.core.model.ChatMessage;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ToolCall;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** SDK 内部桥接；不另选模型传输，不在 ChatModel 内执行工具或重试。 */
final class GatewayChatModel implements ChatModel {
    private final AgentModelExecutor executor;
    private final AgentExecutionContext context;
    private final AgentModelProfile profile;
    private final Supplier<ExecutionBudget.Purpose> purpose;

    GatewayChatModel(AgentModelExecutor executor, AgentExecutionContext context, AgentModelProfile profile,
                     Supplier<ExecutionBudget.Purpose> purpose) {
        this.executor = executor; this.context = context; this.profile = profile; this.purpose = purpose;
    }

    @Override public ChatOptions getOptions() { return ToolCallingChatOptions.builder().build(); }

    @Override public ChatResponse call(Prompt prompt) {
        if (!(prompt.getOptions() instanceof ToolCallingChatOptions options)) throw new IllegalArgumentException("TOOL_OPTIONS_REQUIRED");
        var callbacks = options.getToolCallbacks() == null ? List.<org.springframework.ai.tool.ToolCallback>of() : options.getToolCallbacks();
        ChatRequest request = ChatRequest.builder().messages(fromSdk(prompt.getInstructions())).model(options.getModel())
                .maxTokens(options.getMaxTokens()).temperature(options.getTemperature()).topP(options.getTopP())
                .frequencyPenalty(options.getFrequencyPenalty()).presencePenalty(options.getPresencePenalty())
                .stop(options.getStopSequences()).tools(callbacks.stream().map(callback -> {
                    var definition = callback.getToolDefinition();
                    return new io.nebula.ai.core.model.ToolDefinition(definition.name(), definition.description(), ProtocolJson.readObject(definition.inputSchema()));
                }).toList()).toolChoice(callbacks.isEmpty() ? "none" : "auto").build();
        io.nebula.ai.core.model.ChatResponse result;
        try { result = executor.call(request, context, profile, purpose.get()); }
        catch (RuntimeException failure) { throw failure; }
        catch (Exception failure) { throw new ModelCallFailure(failure); }
        var usage = result.getUsage();
        boolean known = usage != null && usage.getPromptTokens() != null && usage.getCompletionTokens() != null && usage.getTotalTokens() != null;
        var metadata = ChatResponseMetadata.builder().keyValue("usageKnown", known);
        if (usage != null) {
            if (usage.getPromptTokens() != null) metadata.keyValue("measuredPromptTokens", usage.getPromptTokens());
            if (usage.getCompletionTokens() != null) metadata.keyValue("measuredCompletionTokens", usage.getCompletionTokens());
            if (usage.getTotalTokens() != null) metadata.keyValue("measuredTotalTokens", usage.getTotalTokens());
            if (known) metadata.usage(new DefaultUsage(usage.getPromptTokens(), usage.getCompletionTokens(), usage.getTotalTokens()));
        }
        var toolCalls = result.getToolCalls() == null ? List.<ToolCall>of() : List.copyOf(result.getToolCalls());
        var output = AssistantMessage.builder().content(Objects.toString(result.getContent(), "")).toolCalls(toolCalls.stream()
                .map(call -> new AssistantMessage.ToolCall(call.getId(), "function", call.getName(), call.getArgumentsJson())).toList()).build();
        return new ChatResponse(List.of(new Generation(output, ChatGenerationMetadata.builder().finishReason(result.getFinishReason()).build())), metadata.build());
    }

    static List<ChatMessage> fromSdk(List<Message> source) {
        var messages = new ArrayList<ChatMessage>();
        for (var message : source) {
            switch (message) {
                case SystemMessage system -> messages.add(ChatMessage.system(system.getText()));
                case UserMessage user -> messages.add(ChatMessage.user(user.getText()));
                case AssistantMessage assistant -> messages.add(ChatMessage.assistantToolCalls(assistant.getText(), assistant.getToolCalls().stream()
                        .map(call -> new ToolCall(call.id(), call.name(), call.arguments())).toList()));
                case ToolResponseMessage tool -> tool.getResponses().forEach(result -> messages.add(ChatMessage.toolResponse(result.id(), result.name(), result.responseData())));
                default -> throw new IllegalArgumentException("UNSUPPORTED_MESSAGE");
            }
        }
        return List.copyOf(messages);
    }

    static List<Message> toSdk(List<ChatMessage> source) {
        var messages = new ArrayList<Message>();
        for (var message : source) {
            switch (message.getRole()) {
                case SYSTEM -> messages.add(new SystemMessage(message.getContent()));
                case USER -> messages.add(new UserMessage(message.getContent()));
                case ASSISTANT -> messages.add(AssistantMessage.builder().content(message.getContent()).toolCalls(
                        message.getToolCalls() == null ? List.of() : message.getToolCalls().stream()
                                .map(call -> new AssistantMessage.ToolCall(call.getId(), "function", call.getName(), call.getArgumentsJson())).toList()).build());
                case TOOL_RESPONSE -> messages.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                        message.getToolCallId(), message.getToolName(), message.getContent()))).build());
                default -> throw new IllegalArgumentException("UNSUPPORTED_MESSAGE");
            }
        }
        return List.copyOf(messages);
    }

    static final class ModelCallFailure extends RuntimeException { ModelCallFailure(Exception cause) { super("MODEL_FAILED", cause); } }
}
