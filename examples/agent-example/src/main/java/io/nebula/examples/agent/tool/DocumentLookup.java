package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.tool.ToolCatalogSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 文档检索工具的固定标识与目录描述。
 *
 * <p>目录描述是应用向框架声明的「这个工具是什么」：工具号、绑定号、给模型看的 wire 名、目录版本、
 * 只读性、所需权限范围、数据分级、投影版本以及输入输出 Schema。框架据此做权限与结构校验，
 * 不理解业务语义。</p>
 */
public final class DocumentLookup {
    /** 应用内部工具标识，出现在结果与制品里。 */
    public static final String TOOL_ID = "doc_lookup";
    /** 绑定标识：同一个工具号可以有多个绑定（例如不同数据分区），收据必须与绑定一致。 */
    public static final String BINDING_ID = "doc_lookup_local";
    /** 暴露给模型的工具名；模型只能用这个名字发起调用。 */
    public static final String WIRE_NAME = "doc_lookup";
    /** 来源标识，写入来源追踪。 */
    public static final String SOURCE_ID = "document_library";
    /** 目录版本：与任务策略版本中的 catalogRevision 必须一致。 */
    public static final String CATALOG_REVISION = "2026-09-08";
    /** 投影版本：与投影器 version() 必须一致，换白名单必须换版本。 */
    public static final String PROJECTION_VERSION = "doc-view-1";
    /** 调用本工具所需的权限范围。 */
    public static final String SCOPE = "document.read";

    /** 模型可提交的参数结构；多余字段会被框架判为 INVALID_ARGUMENTS。 */
    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "description", "按 documentRef 查询已授权文档的标题与摘录，为当前问答提供可引用证据。",
            "required", List.of("documentRef"),
            "properties", Map.of("documentRef", Map.of("type", "string", "minLength", 1, "maxLength", 128)));

    /**
     * 投影后允许进入模型上下文的结构。这里刻意不包含 {@code fullText}：
     * 投影器一旦漏掉白名单裁剪，框架会在 validateOutput 阶段直接判失败。
     * 命中为空时只回 documentRef，因此 title 与 excerpt 不是必填。
     */
    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("documentRef"),
            "properties", Map.of(
                    "documentRef", Map.of("type", "string"),
                    "title", Map.of("type", "string"),
                    "excerpt", Map.of("type", "string")));

    private DocumentLookup() { }

    /**
     * 数据密级只能是 PUBLIC 或 DELEGATED。框架在 {@code ToolCatalogSnapshot.authorize} 里对
     * INTERNAL 与 SECRET 无条件拒绝（MODEL_DATA_CLASS_DENIED）：这两类数据不允许出现在模型可见路径上，
     * 无论身份带了多少 scope 都不放行。示例文档是「按用户授权可见」，因此登记为 DELEGATED。
     * <p>
     * readOnly 也只能是 true：本制品不支持写操作工具（WRITE_TOOL_NOT_SUPPORTED）。
     */
    public static ToolCatalogSnapshot.Descriptor descriptor() {
        return new ToolCatalogSnapshot.Descriptor(TOOL_ID, BINDING_ID, WIRE_NAME, CATALOG_REVISION, true,
                Set.of(SCOPE), ToolCatalogSnapshot.DataClass.DELEGATED, PROJECTION_VERSION,
                INPUT_SCHEMA, OUTPUT_SCHEMA, Map.of());
    }
}
