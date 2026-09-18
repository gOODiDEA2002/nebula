package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.tool.ToolCatalogSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 三个模型工具的固定标识、Schema 和权限声明。 */
public final class DocumentMaintenanceToolCatalog {
    public static final String REVISION = "document-maintenance-2";
    public static final String SEARCH = "search_releases";
    public static final String READ = "read_document";
    public static final String REPLACE = "replace_text";
    public static final String READ_SCOPE = "document.read";
    public static final String WRITE_SCOPE = "document.write";
    public static final String PROJECTION = "document-maintenance-view-1";

    private DocumentMaintenanceToolCatalog() { }

    public static ToolCatalogSnapshot.Descriptor searchDescriptor() {
        return readOnly(SEARCH, "release_catalog", Set.of(READ_SCOPE), schema(
                List.of("product", "major", "channel"), Map.of(
                        "product", string(1, 64), "major", Map.of("type", "integer", "minimum", 0, "maximum", 99),
                        "channel", Map.of("type", "string", "enum", List.of("stable", "prerelease")))),
                objectOutput(Map.of("catalogRevision", Map.of("type", "string"), "releases", Map.of("type", "array"))));
    }

    public static ToolCatalogSnapshot.Descriptor readDescriptor() {
        return readOnly(READ, "document_workspace", Set.of(READ_SCOPE), schema(
                List.of("path"), Map.of("path", string(1, 128))), objectOutput(Map.of(
                "path", Map.of("type", "string"), "content", Map.of("type", "string"),
                "contentHash", Map.of("type", "string"), "byteLength", Map.of("type", "integer"))));
    }

    public static ToolCatalogSnapshot.Descriptor replaceDescriptor() {
        return ToolCatalogSnapshot.Descriptor.controlledWrite(REPLACE, "document_workspace_write", REPLACE, REVISION,
                Set.of(READ_SCOPE, WRITE_SCOPE), ToolCatalogSnapshot.DataClass.DELEGATED, PROJECTION,
                schema(List.of("path", "oldText", "newText", "expectedHash", "releaseRef"), Map.of(
                        "path", string(1, 128), "oldText", string(1, 512), "newText", string(1, 512),
                        "expectedHash", string(64, 64), "releaseRef", string(1, 128))),
                objectOutput(Map.of("operationId", Map.of("type", "string"), "beforeHash", Map.of("type", "string"),
                        "afterHash", Map.of("type", "string"), "replacementCount", Map.of("type", "integer"),
                        "diff", Map.of("type", "string"))), Map.of());
    }

    private static ToolCatalogSnapshot.Descriptor readOnly(String id, String source, Set<String> scopes,
                                                             Map<String, Object> input, Map<String, Object> output) {
        return new ToolCatalogSnapshot.Descriptor(id, source, id, REVISION, true, scopes,
                ToolCatalogSnapshot.DataClass.DELEGATED, PROJECTION, input, output, Map.of());
    }

    private static Map<String, Object> schema(List<String> required, Map<String, Object> properties) {
        return Map.of("type", "object", "additionalProperties", false, "required", required, "properties", properties);
    }

    private static Map<String, Object> objectOutput(Map<String, Object> properties) {
        return Map.of("type", "object", "additionalProperties", false, "properties", properties);
    }

    private static Map<String, Object> string(int min, int max) {
        return Map.of("type", "string", "minLength", min, "maxLength", max);
    }
}
