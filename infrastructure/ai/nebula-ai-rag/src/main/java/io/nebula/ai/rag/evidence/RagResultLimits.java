package io.nebula.ai.rag.evidence;

/** UTF-8 JSON 结果上限；网络接收上限由每个来源绑定另行声明。 */
public record RagResultLimits(int sourceBytes, int resultBytes) {
    public RagResultLimits {
        if (sourceBytes < 128 || sourceBytes > 1_048_576 || resultBytes < 16_384
                || resultBytes > 4_194_304 || sourceBytes > resultBytes) {
            throw new IllegalArgumentException("INVALID_RAG_LIMITS");
        }
    }
}
