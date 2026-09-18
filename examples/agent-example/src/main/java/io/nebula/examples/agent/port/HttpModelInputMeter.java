package io.nebula.examples.agent.port;

import io.nebula.ai.agent.context.ModelInputMeter;
import io.nebula.ai.core.model.ChatRequest;

/** 按真实 UTF-8 HTTP body 字节加最大输出 token 给出保守上界。 */
public final class HttpModelInputMeter implements ModelInputMeter {
    private final OpenAiCompatibleRequestEncoder encoder;
    public HttpModelInputMeter(OpenAiCompatibleRequestEncoder encoder) { this.encoder = encoder; }
    @Override public String id() { return "openai-http-body-utf8-v1"; }
    @Override public long tokenUpperBound(ChatRequest request) {
        return Math.addExact(encoder.encode(request).length, request.getMaxTokens() == null ? 0 : request.getMaxTokens());
    }
}
