package io.nebula.examples.agent.tool;

import io.nebula.ai.agent.model.AgentExecutionContext;
import io.nebula.ai.agent.tool.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 查询冻结版本目录；不联网，不修改工作区。 */
public final class SearchReleasesSource implements AgentToolSource {
    private final ReleaseCatalog catalog;
    public SearchReleasesSource(ReleaseCatalog catalog) { this.catalog = catalog; }
    @Override public ToolCatalogFragment discover() { return new ToolCatalogFragment(List.of(DocumentMaintenanceToolCatalog.searchDescriptor())); }

    @Override public AgentToolResult invoke(ToolInvocation invocation, AgentExecutionContext context) {
        Map<String, Object> args = invocation.arguments();
        String product = String.valueOf(args.get("product"));
        int major = ((Number) args.get("major")).intValue();
        String channel = String.valueOf(args.get("channel"));
        List<Map<String, Object>> releases = catalog.search(product, major, channel).stream().map(release -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("releaseRef", release.releaseRef()); value.put("product", release.product());
            value.put("version", release.version()); value.put("channel", release.channel());
            return value;
        }).toList();
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("catalogRevision", ReleaseCatalog.REVISION); output.put("releases", releases);
        return ToolResultFactory.ok(invocation, DocumentMaintenanceToolCatalog.SEARCH, "release_catalog",
                "release_fixture", "atlas-release-catalog", output, context, true);
    }
}
