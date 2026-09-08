package io.nebula.ai.rag.evidence;

import java.util.List;
import java.util.Set;

/** 不设伪装全源成功的布尔字段；调用方必须消费逐路状态及融合错误。 */
public record RagEvidenceResult(List<RagEvidence> references, List<RagEvidenceRoute> routes, String fusionErrorCode) {
    public RagEvidenceResult {
        references = List.copyOf(references);
        routes = List.copyOf(routes);
        if (fusionErrorCode != null && (!Set.of("FUSION_FAILURE", "INVALID_FUSION_RESULT", "RESULT_LIMIT",
                "DEADLINE", "CANCELLED").contains(fusionErrorCode) || !references.isEmpty())) {
            throw new IllegalArgumentException("INVALID_FUSION_RESULT");
        }
    }

    public List<RetrievalTrace> traces() { return routes.stream().map(RagEvidenceRoute::trace).toList(); }
}
