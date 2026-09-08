package io.nebula.ai.rag.evidence;

import io.nebula.ai.rag.retriever.RetrievalResult;
import io.nebula.ai.rag.transform.QueryVariant;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 显式受控来源绑定；声明能力不替代源适配器的真实过滤和权限验收。 */
public record RagSourceBinding(String id, Set<RagScope.Capability> capabilities, double weight,
                               long timeoutMillis, int maxResponseBytes, Set<String> metadataKeys,
                               Retriever retriever) {
    public RagSourceBinding {
        EvidenceValues.identifier(id);
        capabilities = Set.copyOf(capabilities);
        metadataKeys = Set.copyOf(metadataKeys);
        Objects.requireNonNull(retriever);
        if (!Double.isFinite(weight) || weight <= 0 || timeoutMillis < 1 || timeoutMillis > 60_000
                || maxResponseBytes < 1 || maxResponseBytes > 4_194_304
                || capabilities.size() > 128 || metadataKeys.size() > 64) {
            throw new IllegalArgumentException("INVALID_RAG_BINDING");
        }
        metadataKeys.forEach(EvidenceValues::identifier);
    }

    @FunctionalInterface
    public interface Retriever {
        List<RetrievalResult> retrieve(QueryVariant query, int topK, List<RagScope.Constraint> requiredScope,
                                       RagAttemptContext context) throws Exception;
    }
}
