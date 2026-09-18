package io.nebula.examples.agent.tool;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** 示例冻结的 Atlas SDK 版本目录。 */
public final class ReleaseCatalog {
    public static final String REVISION = "atlas-demo-20260918";
    public static final String LATEST_STABLE_1_REF = "atlas-1.4.2";
    private static final List<Release> RELEASES = List.of(
            new Release("atlas-1.4.0", "Atlas SDK", "1.4.0", "stable"),
            new Release(LATEST_STABLE_1_REF, "Atlas SDK", "1.4.2", "stable"),
            new Release("atlas-1.5.0-beta.1", "Atlas SDK", "1.5.0-beta.1", "prerelease"),
            new Release("atlas-2.0.0", "Atlas SDK", "2.0.0", "stable"));

    public List<Release> search(String product, int major, String channel) {
        return RELEASES.stream()
                .filter(r -> r.product().equals(product) && r.channel().equals(channel))
                .filter(r -> Integer.parseInt(r.version().substring(0, r.version().indexOf('.'))) == major)
                .sorted(Comparator.comparing(Release::version).reversed()).toList();
    }

    public Optional<Release> find(String releaseRef) {
        return RELEASES.stream().filter(r -> r.releaseRef().equals(releaseRef)).findFirst();
    }

    public record Release(String releaseRef, String product, String version, String channel) { }
}
