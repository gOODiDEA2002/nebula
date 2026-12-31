package io.nebula.ai.rag.index;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 第 4 版源级代际清单。只登记有完整创建回执的代，旧版未确认的历史仅记录上界。
 * 分区删除并确认后即移出清单。不可变，便于状态保存及回读比对。
 */
public record IndexGenerationHistory(long legacyThrough, Map<Long, Entry> managed) {
    public IndexGenerationHistory {
        managed = Map.copyOf(managed);
        if (legacyThrough < 0 || managed.keySet().stream().anyMatch(g -> g <= legacyThrough)) {
            throw new IllegalArgumentException("受管代际与旧版历史范围冲突");
        }
    }

    public record Target(String alias, String physical) {
        public Target {
            if (alias == null || alias.isBlank() || physical == null || physical.isBlank()) {
                throw new IllegalArgumentException("受管目标名称不能为空");
            }
        }
    }

    public enum Phase { RETAINED, DELETING, PARTITION_PENDING }

    public record Entry(Map<String, Target> targets, Set<String> removed, Phase phase) {
        public Entry {
            targets = Map.copyOf(targets);
            removed = Set.copyOf(removed);
            if (targets.isEmpty() || !targets.keySet().containsAll(removed) || phase == null
                    || (phase == Phase.RETAINED && !removed.isEmpty())
                    || (phase == Phase.PARTITION_PENDING) != (removed.size() == targets.size())) {
                throw new IllegalArgumentException("代际清理进度与后端不一致");
            }
        }

        Entry confirmRemoval(String backend) {
            var confirmed = new HashSet<>(removed);
            confirmed.add(backend);
            return new Entry(targets, confirmed, confirmed.size() == targets.size()
                    ? Phase.PARTITION_PENDING : Phase.DELETING);
        }
    }

    IndexGenerationHistory activate(long generation, IndexGenerationBinding binding) {
        if (!binding.created().keySet().equals(binding.targets().keySet()) || managed.containsKey(generation)) {
            throw new IllegalStateException("未完整确认新代际创建记录: g" + generation);
        }
        var targets = new HashMap<String, Target>();
        binding.created().forEach((name, physical) ->
                targets.put(name, new Target(binding.targets().get(name).alias(), physical)));
        return update(generation, new Entry(targets, Set.of(), Phase.RETAINED));
    }

    IndexGenerationHistory update(long generation, Entry entry) {
        var next = new HashMap<>(managed);
        if (entry == null) next.remove(generation);
        else next.put(generation, entry);
        return new IndexGenerationHistory(legacyThrough, next);
    }

    /** 校验受管目标与活动、在建绑定，禁止复用尚未完成清理的物理名。 */
    void validate(long active, long building, IndexGenerationBinding binding) {
        if (active <= legacyThrough && (building == 0 || building - 1 != legacyThrough)) {
            throw new IllegalStateException("旧版历史范围与在建代不一致");
        }
        if (active > legacyThrough && !managed.containsKey(active)) {
            throw new IllegalStateException("受管清单缺少活动代 g" + active);
        }
        var seen = new HashMap<String, Set<String>>();
        for (var item : managed.entrySet()) {
            long gen = item.getKey();
            Entry entry = item.getValue();
            if (gen > active || (gen == active && entry.phase() != Phase.RETAINED)
                    || !entry.targets().keySet().equals(binding.targets().keySet())) {
                throw new IllegalStateException("受管代际与活动绑定不一致: g" + gen);
            }
            entry.targets().forEach((name, target) -> {
                var dest = binding.targets().get(name);
                String physical = target.physical();
                if (!target.alias().equals(dest.alias())
                        || physical.equals(dest.active()) != (gen == active)
                        || physical.equals(dest.building())
                        || !seen.computeIfAbsent(name, key -> new HashSet<>()).add(physical)) {
                    throw new IllegalStateException("受管目标绑定冲突: " + name + " " + physical);
                }
            });
        }
    }
}
