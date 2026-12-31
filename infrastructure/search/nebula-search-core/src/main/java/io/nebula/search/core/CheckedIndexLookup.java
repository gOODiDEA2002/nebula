package io.nebula.search.core;

import java.util.List;

/**
 * 索引同步使用的元数据查询。仅明确不存在时返回 false 或空列表，访问失败必须抛出异常。
 * 普通查询保留原有容错行为。
 */
public interface CheckedIndexLookup {
    boolean indexExistsChecked(String indexName);

    List<String> resolveAliasChecked(String aliasName);

    static boolean exists(SearchService service, String name) {
        return service instanceof CheckedIndexLookup checked
                ? checked.indexExistsChecked(name) : service.indexExists(name);
    }

    static List<String> aliases(SearchService service, String name) {
        return service instanceof CheckedIndexLookup checked
                ? checked.resolveAliasChecked(name) : service.resolveAlias(name);
    }
}
