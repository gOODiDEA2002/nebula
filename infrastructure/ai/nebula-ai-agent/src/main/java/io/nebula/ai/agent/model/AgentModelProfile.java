package io.nebula.ai.agent.model;

import java.time.Duration;
import java.util.Objects;
import static io.nebula.ai.agent.internal.ProtocolValues.ids;

/**
 * 模型档案。准入要求档案带有安全上界：上下文与输出 Token 上界、单次超时都必须在框架封顶之内，
 * 缺失或超出封顶的档案不得进入运行时（规格 §9.1，不用无限值代替）。
 */
public record AgentModelProfile(String profileId, String model, int maxOutputTokens, long contextTokenLimit,
                                Duration timeout, int historyRetainedRounds) {
    /** 保留旧字节码构造入口；默认不折叠历史。 */
    public AgentModelProfile(String profileId, String model, int maxOutputTokens, long contextTokenLimit, Duration timeout) {
        this(profileId, model, maxOutputTokens, contextTokenLimit, timeout, 0);
    }
    /** 单次调用允许的最大上下文 Token 上界；超过视为没有安全上界。 */
    public static final long MAX_CONTEXT_TOKENS = 8_388_608L;
    /** 单次调用允许的最大输出 Token 上界。 */
    public static final int MAX_OUTPUT_TOKENS = 1_048_576;
    /** 单次调用允许的最长超时。 */
    public static final Duration MAX_TIMEOUT = Duration.ofMinutes(30);

    public AgentModelProfile {
        ids(profileId, model); Objects.requireNonNull(timeout);
        if (maxOutputTokens < 1 || maxOutputTokens > MAX_OUTPUT_TOKENS || contextTokenLimit < maxOutputTokens
                || contextTokenLimit > MAX_CONTEXT_TOKENS || timeout.isNegative() || timeout.isZero()
                || timeout.compareTo(MAX_TIMEOUT) > 0 || historyRetainedRounds < 0) throw new IllegalArgumentException("INVALID_MODEL_PROFILE");
    }
}
