package io.nebula.examples.agent.port;

import io.nebula.ai.agent.api.AgentModelGateway;
import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ChatResponse;
import io.nebula.ai.core.model.ToolCall;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 单次发送、无隐藏重试的 DeepSeek/OpenAI 兼容模型网关。 */
public final class DeepSeekHttpModelGateway implements AgentModelGateway {
    private final HttpClient client;
    private final URI endpoint;
    private final String apiKey;
    private final Duration timeout;
    private final OpenAiCompatibleRequestEncoder encoder;

    public DeepSeekHttpModelGateway(HttpClient client, URI endpoint, String apiKey, Duration timeout,
                                    OpenAiCompatibleRequestEncoder encoder) {
        if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("MODEL_API_KEY_REQUIRED");
        this.client = client; this.endpoint = endpoint; this.apiKey = apiKey; this.timeout = timeout; this.encoder = encoder;
    }

    @Override public ChatResponse nextTurn(ChatRequest request, AgentExecutionContext context) throws Exception {
        byte[] body = encoder.encode(request);
        var transport = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Authorization", "Bearer " + apiKey).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        context.modelPermit().start();
        HttpResponse<String> response = client.send(transport, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("MODEL_HTTP_" + response.statusCode());
        }
        try { return decode(response.body()); }
        catch (RuntimeException invalid) { throw new IllegalStateException("MODEL_RESPONSE_INVALID", invalid); }
    }

    @SuppressWarnings("unchecked")
    private ChatResponse decode(String raw) {
        Map<String, Object> root = ProtocolJson.readObject(raw);
        List<Object> choices = (List<Object>) root.get("choices");
        if (choices == null || choices.isEmpty()) throw new IllegalArgumentException("choices");
        Map<String, Object> choice = (Map<String, Object>) choices.getFirst();
        Map<String, Object> message = (Map<String, Object>) choice.get("message");
        List<ToolCall> calls = new ArrayList<>();
        Object rawCalls = message.get("tool_calls");
        if (rawCalls instanceof List<?> list) for (Object item : list) {
            Map<String, Object> call = (Map<String, Object>) item;
            Map<String, Object> function = (Map<String, Object>) call.get("function");
            calls.add(new ToolCall(String.valueOf(call.get("id")), String.valueOf(function.get("name")),
                    String.valueOf(function.get("arguments"))));
        }
        ChatResponse.Usage usage = null;
        if (root.get("usage") instanceof Map<?, ?> rawUsage) {
            Map<String, Object> u = (Map<String, Object>) rawUsage;
            usage = new ChatResponse.Usage(integer(u.get("prompt_tokens")), integer(u.get("completion_tokens")), integer(u.get("total_tokens")));
        }
        return ChatResponse.builder().id(text(root.get("id"))).model(text(root.get("model")))
                .content(message.get("content") == null ? "" : String.valueOf(message.get("content")))
                .finishReason(text(choice.get("finish_reason"))).toolCalls(calls.isEmpty() ? null : List.copyOf(calls))
                .usage(usage).metadata(Map.of("provider", "deepseek")).build();
    }

    private static Integer integer(Object value) { return value instanceof Number n ? n.intValue() : null; }
    private static String text(Object value) { return value == null ? null : String.valueOf(value); }
}
