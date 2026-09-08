package io.nebula.ai.rag.evidence;

/** 只读取证请求；权限不从查询参数或生成开关取得。 */
public record RagEvidenceQuery(String text, int topK) {
    public RagEvidenceQuery {
        if (text == null || text.isBlank() || text.length() > 4_000 || topK < 1 || topK > 100) {
            throw new IllegalArgumentException("INVALID_RAG_QUERY");
        }
    }
}
