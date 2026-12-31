package io.nebula.ai.rag.index;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** 增量和重建使用同一个源级代际记录。文档分区中的 generation 仍是该文档的更新次数。 */
final class GenerationRouting {
    private static final Pattern GENERATION_PARTITION =
            Pattern.compile(Pattern.quote(ReindexPipeline.INGEST_PARTITION_INFIX) + "[0-9]+\\z");

    private GenerationRouting() {}

    /** 业务源名也是第零代的分区键，不能占用代际状态或其他源的文档分区。 */
    static String sourceName(DocumentSource source) {
        String name = source.name();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("索引数据源名称不能为空");
        }
        if (name.endsWith(ReindexPipeline.GENERATION_PARTITION_SUFFIX) || GENERATION_PARTITION.matcher(name).find()) {
            throw new IllegalArgumentException("数据源名称与内部代际分区重名: " + name);
        }
        return name;
    }

    static void requireUnambiguousPartition(IndexStateRepository repository, String partition) {
        if (!repository.load(partition + ReindexPipeline.GENERATION_PARTITION_SUFFIX).isEmpty()) {
            throw new IllegalStateException("代际分区与其他数据源重名: " + partition);
        }
    }

    static String partition(String source, long generation) {
        return generation == 0 ? source : source + ReindexPipeline.INGEST_PARTITION_INFIX + generation;
    }

    static IndexGenerationState load(IndexStateRepository repo, String source) {
        var partition = repo.load(source + ReindexPipeline.GENERATION_PARTITION_SUFFIX);
        DocIndexState encoded = partition.get(source);
        IndexGenerationState state = new IndexGenerationState(source);
        if (partition.isEmpty()) {
            return state;
        }
        if (partition.size() != 1 || encoded == null || !source.equals(encoded.getDocId())) {
            throw new IllegalStateException("代际记录与数据源不匹配: " + source);
        }
        long active = encoded.getGeneration();
        String buildingValue = encoded.getContentHash();
        long building;
        try {
            building = buildingValue == null && encoded.getSchemaVersion() == 1
                    ? 0 : Long.parseLong(buildingValue);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("在建代际无效: " + source, e);
        }
        if (active < 0 || building < 0 || (building != 0 && building <= active)
                || encoded.getSchemaVersion() < 1 || encoded.getSchemaVersion() > 4
                || (encoded.getSchemaVersion() >= 2 && (encoded.getBinding() == null
                || encoded.getBinding().targets().isEmpty() || (building == 0 && encoded.getBinding().switching())))) {
            throw new IllegalStateException("代际记录不完整或版本无效: " + source);
        }
        var binding = encoded.getBinding();
        if (binding != null && ((!binding.created().isEmpty() && (encoded.getSchemaVersion() < 3 || building == 0))
                || (encoded.getSchemaVersion() >= 3 && binding.switching()
                && !binding.created().keySet().equals(binding.targets().keySet())))) {
            throw new IllegalStateException("创建记录与代际状态不一致: " + source);
        }
        var history = encoded.getGenerationHistory();
        if ((encoded.getSchemaVersion() == 4) != (history != null)) {
            throw new IllegalStateException("受管清单与代际版本不一致: " + source);
        }
        if (history != null) history.validate(active, building, binding);
        state.recorded = true;
        state.setChunkIdFormat(encoded.getChunkIdFormat());
        state.setGenerationHistory(history);
        state.setActiveGeneration(active);
        state.setBuildingGeneration(building);
        state.setSchemaVersion(encoded.getSchemaVersion());
        state.setBinding(encoded.getBinding());
        return state;
    }

    static void save(IndexStateRepository repo, IndexGenerationState state) {
        DocIndexState encoded = new DocIndexState(state.getSourceName());
        encoded.setChunkIdFormat(state.getChunkIdFormat());
        encoded.setGeneration(state.getActiveGeneration());
        encoded.setContentHash(Long.toString(state.getBuildingGeneration()));
        encoded.setBinding(state.getBinding());
        encoded.setGenerationHistory(state.getGenerationHistory());
        encoded.setSchemaVersion(state.getBinding() == null ? 1 : Math.max(2, state.getSchemaVersion()));
        repo.save(state.getSourceName() + ReindexPipeline.GENERATION_PARTITION_SUFFIX, encoded);
    }

    static void checkpoint(IndexStateRepository repo, IndexGenerationState expected) {
        save(repo, expected);
        IndexGenerationState stored = load(repo, expected.getSourceName());
        if (stored.getSchemaVersion() != expected.getSchemaVersion()
                || !Objects.equals(expected.getChunkIdFormat(), stored.getChunkIdFormat())
                || stored.getActiveGeneration() != expected.getActiveGeneration()
                || stored.getBuildingGeneration() != expected.getBuildingGeneration()
                || !expected.getBinding().equals(stored.getBinding())
                || !Objects.equals(expected.getGenerationHistory(), stored.getGenerationHistory())) {
            throw new IllegalStateException("代际进度未完整保存，停止修改索引: " + expected.getSourceName());
        }
    }

    static void requireNames(List<ReindexTarget> targets, Set<String> names) {
        Set<String> configured = new java.util.LinkedHashSet<>();
        for (ReindexTarget target : targets) {
            if (!configured.add(target.name())) {
                throw new IllegalArgumentException("重建后端名称重复: " + target.name());
            }
        }
        if (configured.isEmpty() || !configured.equals(names)) {
            throw new IllegalStateException("增量和重建后端不一致，请绑定相同的 ReindexTarget: "
                    + names + " / " + configured);
        }
    }

    // 兼容同时担任切换器和工厂的手工写入端。普通手工管线必须显式提供重建目标。
    static List<ReindexTarget> infer(List<IndexSink> sinks, IndexGenerationBinding binding) {
        List<ReindexTarget> result = new ArrayList<>();
        for (IndexSink sink : sinks) {
            if (binding != null && binding.targets().containsKey(sink.name())
                    && sink instanceof CollectionSwitcher switcher && sink instanceof IndexTargetFactory factory) {
                result.add(new ReindexTarget(switcher, factory, binding.targets().get(sink.name()).alias()));
            }
        }
        return result;
    }

    /** 仅当所有后端仍指向已提交的活动代，才允许补录旧状态、续跑或继续增量。 */
    static IndexGenerationBinding inspect(IndexGenerationState state, List<ReindexTarget> targets, long next) {
        IndexGenerationBinding recorded = state.getBinding();
        if (recorded != null) {
            requireNames(targets, recorded.targets().keySet());
        }
        List<String> mismatches = new ArrayList<>();
        Map<String, IndexGenerationBinding.Destination> verified = new LinkedHashMap<>();
        for (ReindexTarget target : targets) {
            String alias = target.getLogicalName();
            CollectionSwitcher switcher = target.getSwitcher();
            String actual;
            try {
                actual = switcher.resolveCurrent(alias);
            } catch (RuntimeException e) {
                mismatches.add("后端 " + target.name() + " 无法核对别名 " + alias + ": " + e.getMessage());
                continue;
            }
            var old = recorded == null ? null : recorded.targets().get(target.name());
            String expected = state.getActiveGeneration() > 0
                    ? switcher.physicalName(alias, state.getActiveGeneration())
                    : old == null ? actual : old.active();
            String building = next == 0 ? null : switcher.physicalName(alias, next);
            if (!Objects.equals(expected, actual) || (building != null && building.equals(actual))
                    || (old != null && (!alias.equals(old.alias()) || !Objects.equals(expected, old.active())
                    || !Objects.equals(old.building(), state.getBuildingGeneration() == 0 ? null : building)))) {
                mismatches.add("后端 " + target.name() + " 别名 " + alias
                        + " 实际=" + actual + "，预期=" + expected + "，在建=" + building + "，记录=" + old);
            }
            if (verified.put(target.name(), new IndexGenerationBinding.Destination(alias, actual, building)) != null) {
                throw new IllegalArgumentException("重建后端名称重复: " + target.name());
            }
        }
        if (!mismatches.isEmpty()) {
            throw new IllegalStateException(String.join(" | ", mismatches));
        }
        return new IndexGenerationBinding(false, verified, recorded == null ? Map.of() : recorded.created());
    }

    static List<IndexSink> bind(List<ReindexTarget> targets, IndexGenerationBinding binding, boolean building) {
        List<IndexSink> sinks = new ArrayList<>();
        for (ReindexTarget target : targets) {
            var dest = binding.targets().get(target.name());
            IndexSink sink = target.getFactory().sinkFor(building ? dest.building() : dest.active());
            if (!target.name().equals(sink.name())) {
                throw new IllegalStateException("写入端与后端名称不一致: " + target.name() + " / " + sink.name());
            }
            sinks.add(sink);
        }
        return sinks;
    }
}
