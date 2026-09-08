package io.nebula.ai.spring.mcp;

import java.util.List;
import java.util.Map;

/**
 * 远端工具的原始返回（NB-07）。
 * <p>
 * 纯文本内容只能交给已登记的 {@link McpResultMapper} 解释，不得直接成为事实进入模型视图。
 */
public record McpRemoteResult(List<String> textContents, Map<String, Object> structuredContent) {

    public McpRemoteResult {
        textContents = List.copyOf(textContents);
        structuredContent = structuredContent == null ? Map.of() : Map.copyOf(structuredContent);
    }
}
