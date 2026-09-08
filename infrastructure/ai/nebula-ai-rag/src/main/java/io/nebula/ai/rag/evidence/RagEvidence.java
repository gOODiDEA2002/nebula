package io.nebula.ai.rag.evidence;

import java.util.Map;

/** 不可变检索材料；source 只表示检索方法，业务权威由消费方映射。 */
public record RagEvidence(String id, String content, Map<String, Object> metadata, double score, String source) {
    public RagEvidence {
        EvidenceValues.text(id, 512, false);
        EvidenceValues.text(content, 1_048_576, false);
        if (source != null) EvidenceValues.text(source, 128, false);
        if (!Double.isFinite(score)) throw new IllegalArgumentException("INVALID_SOURCE_RESULT");
        metadata = EvidenceValues.freezeMetadata(metadata);
        if (EvidenceValues.bytes(java.util.Arrays.asList(id, content, metadata, score, source)) > 1_048_576) {
            throw new IllegalArgumentException("RESULT_LIMIT");
        }
    }
}
