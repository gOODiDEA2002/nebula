package io.nebula.ai.rag.evidence;

/** returnedCount=-1 表示未取得合法列表；retainedCount 表示实际保留的材料数。 */
public record RetrievalTrace(String retrieverId, String variantId, Status status, ScopeCheck scopeCheck,
                              boolean dispatched, int attempts, int returnedCount, int retainedCount,
                              long elapsedMs, String errorCode) {
    public enum Status { OK, EMPTY, SCOPE_REJECTED, TIMED_OUT, FAILED, CANCELLED }
    public enum ScopeCheck { ACCEPTED, REJECTED }

    public RetrievalTrace {
        EvidenceValues.identifier(retrieverId);
        EvidenceValues.identifier(variantId);
        java.util.Objects.requireNonNull(status);
        java.util.Objects.requireNonNull(scopeCheck);
        if (errorCode != null) EvidenceValues.identifier(errorCode);
        if (attempts < 0 || returnedCount < -1 || retainedCount < 0 || elapsedMs < 0
                || dispatched != (attempts > 0) || retainedCount > Math.max(0, returnedCount)) {
            throw new IllegalArgumentException("INVALID_RETRIEVAL_TRACE");
        }
        boolean success = status == Status.OK || status == Status.EMPTY;
        if (success != (errorCode == null) || (success && (!dispatched || returnedCount != retainedCount))
                || status == Status.OK && retainedCount == 0 || status == Status.EMPTY && retainedCount != 0
                || !success && retainedCount != 0
                || (status == Status.SCOPE_REJECTED) != (scopeCheck == ScopeCheck.REJECTED)
                || status == Status.SCOPE_REJECTED && (dispatched || returnedCount != -1)) {
            throw new IllegalArgumentException("INVALID_RETRIEVAL_TRACE");
        }
    }
}
