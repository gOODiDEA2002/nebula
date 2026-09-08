package io.nebula.ai.agent.tool;

import java.util.Set;

import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

/**
 * 单条来源追踪。状态表与工具层共用八状态（NB-D02）：
 * DENIED 表示调用权限被拒（身份、目录、策略、重复调用或来源自报权限失败，可发生在派发前后）；
 * SCOPE_REJECTED 表示数据范围在派发前被拒，恒 scopeCheck=REJECTED 且未派发；派发后才发现的范围问题以 FAILED/LATE_SCOPE_REJECTION 表达。
 * {@code reusedFromInvocationId} 非空表示本条观测复用自同一 run 内更早调用的来源观测（NB-D03）：
 * 复用条目不派发、范围校验必须为 PASSED、状态只能是 OK/EMPTY/PARTIAL，returnedCount 沿用原观测。
 */
public record SourceTrace(String traceId, String sourceId, String bindingId, String scopeCheck, boolean dispatched,
                          String status, int returnedCount, long elapsedMillis, String versionState, String sourceVersion,
                          String partition, String errorCode, String reusedFromInvocationId) {
    private static final Set<String> REUSABLE = Set.of("OK", "EMPTY", "PARTIAL");

    /** 未复用的来源追踪；等价于 reusedFromInvocationId 为空。 */
    public SourceTrace(String traceId, String sourceId, String bindingId, String scopeCheck, boolean dispatched,
                       String status, int returnedCount, long elapsedMillis, String versionState, String sourceVersion,
                       String partition, String errorCode) {
        this(traceId, sourceId, bindingId, scopeCheck, dispatched, status, returnedCount, elapsedMillis, versionState, sourceVersion, partition, errorCode, null);
    }

    public SourceTrace {
        ids(traceId, sourceId, bindingId); scopeCheck = oneOf(scopeCheck, "PASSED", "REJECTED", "NOT_CHECKED");
        status = resultStatus(status); versionState = oneOf(versionState, "KNOWN", "UNKNOWN");
        if (versionState.equals("KNOWN") != (sourceVersion != null)) throw invalid("SOURCE_VERSION");
        if (sourceVersion != null) id(sourceVersion); if (partition != null) id(partition); if (errorCode != null) id(errorCode);
        boolean reused = reusedFromInvocationId != null;
        if (reused) {
            id(reusedFromInvocationId);
            if (dispatched || !scopeCheck.equals("PASSED") || !REUSABLE.contains(status) || errorCode != null) throw invalid("SOURCE_REUSE");
        }
        if (returnedCount < 0 || elapsedMillis < 0 || !dispatched && !reused && returnedCount != 0) throw invalid("SOURCE_COUNT");
        if (dispatched && !scopeCheck.equals("PASSED") || status.equals("SCOPE_REJECTED") != scopeCheck.equals("REJECTED") || status.equals("SCOPE_REJECTED") && dispatched) throw invalid("SOURCE_SCOPE");
        if (REUSABLE.contains(status) && !dispatched && !reused) throw invalid("SOURCE_DISPATCH");
        if (FAILURES.contains(status) && (errorCode == null || returnedCount != 0)) throw invalid("SOURCE_ERROR");
        if (status.equals("EMPTY") && returnedCount != 0 || status.equals("OK") && returnedCount == 0) throw invalid("SOURCE_STATUS");
    }

    public boolean reused() { return reusedFromInvocationId != null; }
}
