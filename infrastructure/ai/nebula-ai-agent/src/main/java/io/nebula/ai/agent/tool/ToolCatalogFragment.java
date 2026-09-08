package io.nebula.ai.agent.tool;

import java.util.List;
import static io.nebula.ai.agent.internal.ProtocolValues.uniqueIds;

/** 来源发现仅描述能力；是否暴露给某次运行由目录与权限共同决定。 */
public record ToolCatalogFragment(List<ToolCatalogSnapshot.Descriptor> tools) {
    public ToolCatalogFragment {
        tools = List.copyOf(tools);
        uniqueIds(tools.stream().map(ToolCatalogSnapshot.Descriptor::toolId).toList(), 128);
        uniqueIds(tools.stream().map(ToolCatalogSnapshot.Descriptor::bindingId).toList(), 128);
        uniqueIds(tools.stream().map(ToolCatalogSnapshot.Descriptor::wireName).toList(), 128);
    }
}
