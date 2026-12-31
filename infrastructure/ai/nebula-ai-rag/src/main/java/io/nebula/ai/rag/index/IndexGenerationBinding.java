package io.nebula.ai.rag.index;

import java.util.LinkedHashMap;
import java.util.Map;

/** 与代际一起持久化的后端指向。切换中断时 active、building 分别是预期的旧、新物理目标。 */
public record IndexGenerationBinding(boolean switching, Map<String, Destination> targets) {
    public record Destination(String alias, String active, String building) {}

    public IndexGenerationBinding {
        targets = Map.copyOf(targets);
    }

    IndexGenerationBinding activate() {
        Map<String, Destination> active = new LinkedHashMap<>();
        targets.forEach((name, dest) -> active.put(name, new Destination(dest.alias(), dest.building(), null)));
        return new IndexGenerationBinding(false, active);
    }
}
