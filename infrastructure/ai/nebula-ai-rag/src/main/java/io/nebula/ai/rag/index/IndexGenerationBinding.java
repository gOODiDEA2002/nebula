package io.nebula.ai.rag.index;

import java.util.LinkedHashMap;
import java.util.Map;

/** 与代际一起持久化的后端指向。切换中断时 active、building 分别是预期的旧、新物理目标。 */
public record IndexGenerationBinding(boolean switching, Map<String, Destination> targets,
                                     Map<String, String> created) {
    public record Destination(String alias, String active, String building) {}

    public IndexGenerationBinding(boolean switching, Map<String, Destination> targets) {
        this(switching, targets, Map.of());
    }

    public IndexGenerationBinding {
        targets = Map.copyOf(targets);
        // 旧版记录只有创建意图，不能推导出实际创建结果。
        created = created == null ? Map.of() : Map.copyOf(created);
        for (var entry : created.entrySet()) {
            var dest = targets.get(entry.getKey());
            if (dest == null || !entry.getValue().equals(dest.building())) {
                throw new IllegalArgumentException("创建记录与在建目标不一致: " + entry);
            }
        }
    }

    IndexGenerationBinding confirm(String backend) {
        var confirmed = new LinkedHashMap<>(created);
        confirmed.put(backend, targets.get(backend).building());
        return new IndexGenerationBinding(false, targets, confirmed);
    }

    IndexGenerationBinding activate() {
        Map<String, Destination> active = new LinkedHashMap<>();
        targets.forEach((name, dest) -> active.put(name, new Destination(dest.alias(), dest.building(), null)));
        return new IndexGenerationBinding(false, active);
    }
}
