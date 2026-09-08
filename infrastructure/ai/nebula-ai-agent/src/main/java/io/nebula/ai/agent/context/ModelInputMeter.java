package io.nebula.ai.agent.context;

import io.nebula.ai.core.model.ChatRequest;

/** 应用提供已验证的计量器；上界覆盖完整消息、工具 Schema、传输附加内容和最大输出。 */
public interface ModelInputMeter {
    String id();
    long tokenUpperBound(ChatRequest request);
}
