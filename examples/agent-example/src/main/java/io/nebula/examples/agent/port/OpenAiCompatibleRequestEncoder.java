package io.nebula.examples.agent.port;

import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.core.model.ChatMessage;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ToolCall;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** DeepSeek/OpenAI 兼容非流式请求的唯一编码器，供网关与计量器共用。 */
public final class OpenAiCompatibleRequestEncoder {
    private final String model;
    public OpenAiCompatibleRequestEncoder(String model) {
        if (model == null || model.isBlank()) throw new IllegalArgumentException("MODEL_REQUIRED");
        this.model = model;
    }

    public byte[] encode(ChatRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model); body.put("messages", request.getMessages().stream().map(this::message).toList());
        if (request.getTemperature() != null) body.put("temperature", request.getTemperature());
        if (request.getMaxTokens() != null) body.put("max_tokens", request.getMaxTokens());
        if (request.getTopP() != null) body.put("top_p", request.getTopP());
        body.put("stream", false);
        body.put("thinking", Map.of("type", "disabled"));
        if (request.getTools() != null && !request.getTools().isEmpty()) {
            body.put("tools", request.getTools().stream().map(tool -> Map.of("type", "function", "function", Map.of(
                    "name", tool.getName(), "description", tool.getDescription() == null ? "" : tool.getDescription(),
                    "parameters", tool.getParametersSchema()))).toList());
            body.put("tool_choice", request.getToolChoice() == null ? "auto" : request.getToolChoice());
        } else {
            body.put("response_format", Map.of("type", "json_object"));
        }
        return ProtocolJson.write(body).getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, Object> message(ChatMessage message) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("role", role(message.getRole())); value.put("content", message.getContent());
        if (message.getToolCallId() != null) value.put("tool_call_id", message.getToolCallId());
        if (message.getToolName() != null) value.put("name", message.getToolName());
        if (message.getToolCalls() != null && !message.getToolCalls().isEmpty()) {
            value.put("tool_calls", message.getToolCalls().stream().map(this::toolCall).toList());
        }
        return value;
    }

    private Map<String, Object> toolCall(ToolCall call) {
        return Map.of("id", call.getId(), "type", "function", "function", Map.of(
                "name", call.getName(), "arguments", call.getArgumentsJson()));
    }

    private static String role(ChatMessage.MessageRole role) {
        return switch (role) {
            case SYSTEM -> "system"; case USER -> "user"; case ASSISTANT -> "assistant";
            case TOOL, TOOL_RESPONSE -> "tool";
        };
    }
}
