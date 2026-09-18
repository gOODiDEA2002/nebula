package io.nebula.ai.agent.tool;

import java.util.Objects;

/** 持久准备的 CAS 结果；只有 created=true 的调用方拥有本次写派发权。 */
public record ToolEffectPrepareResult(ToolEffectRecord record, boolean created) {
    public ToolEffectPrepareResult { Objects.requireNonNull(record); }
}
