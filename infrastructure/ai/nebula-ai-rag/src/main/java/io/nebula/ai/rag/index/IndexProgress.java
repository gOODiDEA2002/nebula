package io.nebula.ai.rag.index;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 未完成的单文档变更。targetVersion 为 null 表示删除，非空表示待写入版本。
 * 一个后端完成后即可收窄块清单，其他后端仍持有自己的重试范围。
 */
public record IndexProgress(String targetVersion, Map<String, Blocks> backends) {

    public IndexProgress {
        backends = Map.copyOf(backends);
    }

    public record Blocks(List<String> confirmed, List<String> possible) {
        public Blocks {
            confirmed = List.copyOf(confirmed);
            possible = List.copyOf(possible);
            if (!confirmed.equals(possible) && !new LinkedHashSet<>(possible).containsAll(confirmed)) {
                throw new IllegalArgumentException("可能存在的块清单遗漏了已确认块");
            }
        }

        static Blocks complete(List<String> ids) {
            return new Blocks(ids, ids);
        }

        Blocks include(List<String> ids) {
            var candidates = new LinkedHashSet<>(possible);
            candidates.addAll(ids);
            return new Blocks(confirmed, List.copyOf(candidates));
        }

        Blocks acknowledge(List<String> ids, boolean deleting) {
            var known = new LinkedHashSet<>(confirmed);
            var candidates = new LinkedHashSet<>(possible);
            if (deleting) {
                known.removeAll(ids);
                candidates.removeAll(ids);
            } else {
                known.addAll(ids);
            }
            return new Blocks(List.copyOf(known), List.copyOf(candidates));
        }
    }

    static void begin(DocIndexState state, Set<String> names, String version, List<String> ids) {
        IndexProgress previous = state.getProgress();
        if (state.getSchemaVersion() < 1 || state.getSchemaVersion() > 2
                || (previous != null && !previous.backends.keySet().equals(state.getSinkStatus().keySet()))
                || (state.getSchemaVersion() == 2 && previous == null
                && (state.getChunkIds() == null || state.getSinkStatus().containsValue(SinkStatus.PENDING)))) {
            throw new IllegalStateException("索引状态版本未知或缺少未完成的块清单");
        }
        if (state.getSchemaVersion() == 1 && previous == null) {
            requireLegacyManifest(state);
        }
        Set<String> missing = new LinkedHashSet<>(state.getSinkStatus().keySet());
        if (previous != null) {
            missing.addAll(previous.backends.keySet());
        }
        missing.removeAll(names);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("缺少仍有索引状态的后端 " + missing);
        }
        Map<String, Blocks> next = new LinkedHashMap<>();
        List<String> committed = state.getChunkIds() == null ? List.of() : state.getChunkIds();
        for (String name : names) {
            Blocks prior = previous == null ? null : previous.backends.get(name);
            boolean done = prior != null && Objects.equals(previous.targetVersion, version)
                    && state.getSinkStatus().get(name) == SinkStatus.DONE && prior.confirmed.equals(ids);
            Blocks current = prior != null ? prior : Blocks.complete(committed);
            next.put(name, done ? current : current.include(ids));
            state.getSinkStatus().put(name, done ? SinkStatus.DONE : SinkStatus.PENDING);
        }
        state.setSchemaVersion(2);
        state.setProgress(new IndexProgress(version, next));
    }

    private static void requireLegacyManifest(DocIndexState state) {
        var status = state.getSinkStatus();
        if (status.isEmpty() && state.getGeneration() == 0 && state.getContentHash() == null) return;
        var ids = state.getChunkIds();
        if (ids != null && !ids.isEmpty()) return;
        // 明确保存的空清单和已提交版本一起，才可以证明上次确实是零块。
        if (ids != null && state.getContentHash() != null && !state.getContentHash().isBlank()
                && !status.isEmpty() && status.values().stream().allMatch(value -> value == SinkStatus.DONE)) {
            return;
        }
        throw new IllegalStateException("旧版后端 " + status.keySet()
                + " 缺少可确认的原块 ID 清单，请核对后端或重建索引");
    }

    IndexProgress with(String name, Blocks blocks) {
        Map<String, Blocks> next = new LinkedHashMap<>(backends);
        next.put(name, blocks);
        return new IndexProgress(targetVersion, next);
    }
}
