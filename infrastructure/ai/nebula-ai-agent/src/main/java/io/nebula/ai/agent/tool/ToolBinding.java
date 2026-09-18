package io.nebula.ai.agent.tool;

import java.time.Duration;
import java.util.Objects;

/** 由应用装配的固定执行绑定，不向模型或策略暴露来源实例。 */
public record ToolBinding(ToolCatalogSnapshot.Descriptor descriptor, AgentToolSource source,
                          ToolPlanner planner, ToolResultProjector projector,
                          ToolResultLimits limits, Duration timeout) {
    public ToolBinding {
        Objects.requireNonNull(descriptor); Objects.requireNonNull(source); Objects.requireNonNull(planner);
        Objects.requireNonNull(projector); Objects.requireNonNull(limits); Objects.requireNonNull(timeout);
        if (descriptor.executionMode() == ExecutionMode.CONTROLLED_WRITE && !(source instanceof ControlledWriteToolSource)) {
            throw new IllegalArgumentException("CONTROLLED_WRITE_SOURCE_REQUIRED");
        }
        if (descriptor.executionMode() == ExecutionMode.READ_ONLY && source instanceof ControlledWriteToolSource) {
            throw new IllegalArgumentException("READ_ONLY_SOURCE_REQUIRED");
        }
        if (!descriptor.projectionVersion().equals(projector.version())) throw new IllegalArgumentException("PROJECTION_VERSION_MISMATCH");
        if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("INVALID_TOOL_TIMEOUT");
        }
    }
}
