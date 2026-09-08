package io.nebula.ai.agent.tool;

import java.util.Objects;

/** 许可策略仅见固定描述，不持有可自行调用的来源对象。 */
public record ResolvedTool(ToolCatalogSnapshot.Descriptor descriptor) {
    public ResolvedTool { Objects.requireNonNull(descriptor); }
}
