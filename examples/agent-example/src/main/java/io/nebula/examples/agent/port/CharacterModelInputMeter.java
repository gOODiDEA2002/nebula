package io.nebula.examples.agent.port;

import io.nebula.ai.agent.context.ModelInputMeter;
import io.nebula.ai.core.model.ChatRequest;
import io.nebula.ai.core.model.ToolDefinition;

import io.nebula.ai.agent.schema.ProtocolJson;

/**
 * 端口三：ModelInputMeter —— 应用负责「这次请求最多会花掉多少 token」。
 * <p>
 * 应用要负的责任：
 * <ul>
 *   <li>返回的必须是**上界**，不是估算的中位数。框架用它做预算预留、上下文窗口校验，以及崩溃后
 *       未结清尝试的保守计费；估低了就等于预算失效。</li>
 *   <li>上界必须覆盖完整消息、工具 Schema、传输层附加内容和最大输出，不能只算用户提问。</li>
 *   <li>{@link #id()} 要能唯一标识计量口径，换算法就换 id，方便回溯历史账本。</li>
 * </ul>
 * 本示例用「字符数 + 最大输出」这种明显偏保守的口径：常见分词器下 token 数不会超过字符数，
 * 示例因此不需要引入任何分词库。真实接入必须换成与所用模型一致的分词器。
 */
public final class CharacterModelInputMeter implements ModelInputMeter {

    /** 传输层信封、角色标记等固定开销的保守留量。 */
    private static final long ENVELOPE_ALLOWANCE = 256L;

    private final long maxOutputTokens;

    public CharacterModelInputMeter(long maxOutputTokens) {
        if (maxOutputTokens < 1) throw new IllegalArgumentException("INVALID_MAX_OUTPUT");
        this.maxOutputTokens = maxOutputTokens;
    }

    @Override
    public String id() {
        return "example-character-upper-bound-1";
    }

    @Override
    public long tokenUpperBound(ChatRequest request) {
        long characters = 0;
        for (var message : request.getMessages()) {
            characters += message.getContent() == null ? 0 : message.getContent().length();
            characters += ENVELOPE_ALLOWANCE;
        }
        if (request.getTools() != null) {
            for (ToolDefinition tool : request.getTools()) {
                characters += ProtocolJson.write(tool.getParametersSchema()).length();
                characters += ENVELOPE_ALLOWANCE;
            }
        }
        return characters + maxOutputTokens + ENVELOPE_ALLOWANCE;
    }
}
