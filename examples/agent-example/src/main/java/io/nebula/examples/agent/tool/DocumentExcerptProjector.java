package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.AgentToolResult;
import io.nebula.ai.agent.tool.ToolProjection;
import io.nebula.ai.agent.tool.ToolResultProjector;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 版本化的深层白名单投影：决定「模型能看到什么」与「应用留存什么」的分界。
 *
 * <p>框架没有原始结果直通的默认实现，应用必须显式写出白名单。本示例把来源返回的
 * {@code fullText} 从 modelView 中裁掉，只把标题与摘录交给模型；完整正文保留在 artifacts 里，
 * 供应用侧引用与审计。工具目录里登记的 outputSchema 不含 {@code fullText}，
 * 因此一旦白名单漏裁，框架会在结果出栈时直接判失败，而不是把敏感字段送进模型上下文。</p>
 *
 * <p>{@link #version()} 必须与目录描述里的 projectionVersion 一致；改白名单必须同时改版本号，
 * 否则旧快照会按新规则被重新解释。</p>
 */
public final class DocumentExcerptProjector implements ToolResultProjector {
    @Override
    public String version() { return DocumentLookup.PROJECTION_VERSION; }

    @Override
    public ToolProjection project(AgentToolResult result, AgentExecutionContext context) {
        Map<String, Object> modelView = new LinkedHashMap<>();
        copy(result.modelView(), modelView, "documentRef");
        copy(result.modelView(), modelView, "title");
        copy(result.modelView(), modelView, "excerpt");
        // 覆盖摘要原样传递：投影不得放大覆盖范围，框架会复核。
        return new ToolProjection(modelView, result.artifacts(), result.coverage());
    }

    private static void copy(Map<String, Object> source, Map<String, Object> target, String key) {
        Object value = source.get(key);
        if (value != null) target.put(key, value);
    }
}
