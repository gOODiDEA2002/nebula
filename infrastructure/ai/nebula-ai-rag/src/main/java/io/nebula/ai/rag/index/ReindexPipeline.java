package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.pack.PackOptions;
import io.nebula.ai.rag.chunking.parse.StructureParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 版本化重灌与蓝绿切换管线（R3 §3.3、§4.3）
 * <p>
 * 先核对状态和实际别名，保存并回读在建代及物理目标，有未完成的代际时沿用该代。
 * 灌入 {@code <source>@g<代际>} 后先保存切换进度，再逐个切换和回读别名。
 * 切换失败时按实际指向逆序回退。确认活动代和所有别名均已提交后才清理旧代。
 * <b>跨后端不可原子（J9 的诚实结论）：</b>向量集合与 BM25 索引分属两个独立后端，只能各自原子 +
 * 顺序执行 + 失败回滚。两次切换之间存在毫秒级「跨代际混读」窗口，无法消除，只能缩短（§4.3）。
 * <p>
 * <b>非目标：</b>不做重灌期间的读写并发协调（停写窗口操作，R3-D2）。窗口内活动代际的增量不会
 * 自动补进新代际，切换后需再跑一次增量对齐；该约束固定写入 {@link ReindexReport} 摘要。
 *
 * @author Nebula Framework
 * @since 2.1.1
 */
public class ReindexPipeline {

    private static final Logger log = LoggerFactory.getLogger(ReindexPipeline.class);

    /** 代际状态的分区键后缀 */
    static final String GENERATION_PARTITION_SUFFIX = "#generation";
    /** 重灌灌入的分区键中缀 */
    static final String INGEST_PARTITION_INFIX = "@g";

    private final DocumentSource source;
    private final List<ReindexTarget> targets;
    private final IndexStateRepository stateRepository;
    private final IndexStateFormat stateFormat;
    private final IndexPlanner planner;
    private final List<StructureParser> parsers;
    private final PackOptions packOptions;
    private final int keepGenerations;

    /**
     * @param source          文档源（全量快照）
     * @param targets         按 {@code switch-order} 排好序的后端目标（切换器 + 写目标工厂 + 别名）
     * @param stateRepository 状态库（承载代际状态与灌入状态）
     * @param planner         差分计划器
     * @param parsers         结构解析器
     * @param packOptions     装箱选项（管线内部强制确定性块 ID）
     * @param keepGenerations 保留的历史代际数；0 = 切换后立即清理
     */
    public ReindexPipeline(DocumentSource source, List<ReindexTarget> targets,
                           IndexStateRepository stateRepository, IndexPlanner planner,
                           List<StructureParser> parsers, PackOptions packOptions,
                           int keepGenerations) {
        if (source == null) {
            throw new IllegalArgumentException("DocumentSource 不能为空");
        }
        if (targets == null || targets.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个 ReindexTarget");
        }
        if (stateRepository == null) {
            throw new IllegalArgumentException("IndexStateRepository 不能为空");
        }
        if (planner == null) {
            throw new IllegalArgumentException("IndexPlanner 不能为空");
        }
        if (parsers == null || parsers.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个 StructureParser");
        }
        this.source = source;
        this.targets = List.copyOf(targets);
        this.stateRepository = stateRepository;
        this.stateFormat = new IndexStateFormat(stateRepository);
        this.planner = planner;
        this.parsers = List.copyOf(parsers);
        this.packOptions = packOptions;
        this.keepGenerations = Math.max(0, keepGenerations);
    }

    /**
     * 跑一次版本化重灌
     */
    public ReindexReport reindex() {
        IndexGenerationState state = loadGenerationState(source.name());
        long to = state.getBuildingGeneration() == 0
                ? Math.incrementExact(state.getActiveGeneration()) : state.getBuildingGeneration();
        ReindexReport report = new ReindexReport(to);
        IndexGenerationBinding binding;
        List<SourceDocument> snapshot;
        try {
            snapshot = IndexPlanner.readSnapshot(source);
            binding = prepareGeneration(state, to);
        } catch (Exception e) {
            return fail(report, ReindexReport.STAGE_PREPARE, e);
        }

        try {
            List<IndexSink> sinks = GenerationRouting.bind(targets, binding, true);
            var pipeline = new IndexingPipeline(parsers, packOptions, sinks, stateRepository, planner);
            var indexRun = pipeline.runPartition(source, snapshot, GenerationRouting.partition(source.name(), to),
                    sinks, stateFormat);
            report.setIndexRun(indexRun);
            if (indexRun.getFailed() != 0) {
                report.setFailureStage(ReindexReport.STAGE_INDEX);
                return report;
            }
        } catch (Exception e) {
            return fail(report, ReindexReport.STAGE_INDEX, e);
        }

        try {
            GenerationRouting.inspect(state, targets, to);
            requireCreatedTargets(binding);
            state.setBinding(new IndexGenerationBinding(true, binding.targets(), binding.created()));
            saveCheckpoint(state);
        } catch (Exception e) {
            return fail(report, ReindexReport.STAGE_SWITCH, e);
        }

        List<ReindexTarget> attempted = new ArrayList<>();
        try {
            for (ReindexTarget target : targets) {
                var dest = binding.targets().get(target.name());
                attempted.add(target);
                target.getSwitcher().switchTo(dest.alias(), dest.building());
                requireCurrent(target, dest.building());
                report.addSwitched(target.name());
            }
        } catch (Exception e) {
            log.error("代际 g{} 切换失败，核对实际指向并逆序回退", to, e);
            report.setFailureStage(ReindexReport.STAGE_SWITCH);
            rollback(attempted, binding, report);
            return report;
        }

        state.setActiveGeneration(to);
        state.setBuildingGeneration(0);
        state.setBinding(binding.activate());
        try {
            saveGenerationState(state);
        } catch (Exception e) {
            // 响应丢失不代表持久化失败。以下回读同时覆盖保存前失败与保存后丢响应。
            log.warn("代际 g{} 保存结果未知，正在核对状态和别名", to, e);
        }
        try {
            IndexGenerationState actual = loadGenerationState(source.name());
            GenerationRouting.inspect(actual, targets, actual.getBuildingGeneration());
            if (actual.getSchemaVersion() != 3 || actual.getActiveGeneration() != to || actual.getBuildingGeneration() != 0
                    || !state.getBinding().equals(actual.getBinding())) {
                throw new IllegalStateException("代际提交未确认，实际活动代 " + actual.getActiveGeneration()
                        + "，预期 " + to + "，切换目标 " + binding.targets());
            }
        } catch (Exception e) {
            return fail(report, ReindexReport.STAGE_SWITCH, e);
        }
        cleanupOldGenerations(to, report);
        return report;
    }

    private IndexGenerationBinding prepareGeneration(IndexGenerationState state, long generation) {
        var binding = GenerationRouting.inspect(state, targets, generation);
        String partition = GenerationRouting.partition(source.name(), generation);
        requireUnambiguousPartition(partition);
        boolean hasProgress = !stateRepository.load(partition).isEmpty();
        // 所有后端都通过预检之后才登记意图。旧版的 building 字段不能证明创建归属。
        for (var target : targets) {
            String physical = binding.targets().get(target.name()).building();
            boolean confirmed = binding.created().containsKey(target.name());
            if (target.getSwitcher().exists(physical) != confirmed || (!confirmed && hasProgress)) {
                throw new IllegalStateException("后端 " + target.name() + " 物理目标 " + physical
                        + " 与创建记录不一致，请核对 " + source.name() + GENERATION_PARTITION_SUFFIX
                        + " 和 " + partition);
            }
        }

        stateFormat.verifyGeneration();
        state.setSchemaVersion(3);
        state.setBuildingGeneration(generation);
        state.setBinding(binding);
        saveCheckpoint(state);
        for (var target : targets) {
            if (binding.created().containsKey(target.name())) continue;
            String physical = binding.targets().get(target.name()).building();
            try {
                target.getSwitcher().createExclusive(physical);
                binding = binding.confirm(target.name());
                state.setBinding(binding);
                saveCheckpoint(state);
            } catch (RuntimeException e) {
                throw new IllegalStateException("后端 " + target.name() + " 未确认创建或持久化 " + physical
                        + "，请核对 " + source.name() + GENERATION_PARTITION_SUFFIX + ": " + e.getMessage(), e);
            }
        }
        // 创建期间若有运维调整别名，重新核验后才允许写入。
        GenerationRouting.inspect(state, targets, generation);
        requireCreatedTargets(binding);
        return binding;
    }

    private void requireCreatedTargets(IndexGenerationBinding binding) {
        for (var target : targets) {
            String physical = binding.created().get(target.name());
            if (physical == null || !target.getSwitcher().exists(physical)) {
                throw new IllegalStateException("后端 " + target.name() + " 在建目标已丢失: " + physical);
            }
        }
    }

    private void requireUnambiguousPartition(String partition) {
        if (!stateRepository.load(partition + GENERATION_PARTITION_SUFFIX).isEmpty()) {
            throw new IllegalStateException("代际分区与其他数据源重名: " + partition);
        }
    }

    private void saveCheckpoint(IndexGenerationState expected) {
        saveGenerationState(expected);
        IndexGenerationState stored = loadGenerationState(expected.getSourceName());
        if (stored.getSchemaVersion() != 3 || stored.getActiveGeneration() != expected.getActiveGeneration()
                || stored.getBuildingGeneration() != expected.getBuildingGeneration()
                || !expected.getBinding().equals(stored.getBinding())) {
            throw new IllegalStateException("重建进度未完整保存，停止修改索引: " + expected.getSourceName());
        }
    }

    private ReindexReport fail(ReindexReport report, String stage, Exception e) {
        report.setFailureStage(stage);
        report.appendManualInterventionHint(stage + ": " + e.getMessage());
        log.error("重建 g{} 在 {} 阶段失败", report.getGeneration(), stage, e);
        return report;
    }

    private void requireCurrent(ReindexTarget target, String expected) {
        String actual = target.getSwitcher().resolveCurrent(target.getLogicalName());
        if (!expected.equals(actual)) {
            throw new IllegalStateException("别名 " + target.getLogicalName() + " 实际=" + actual + "，预期=" + expected);
        }
    }

    private void rollback(List<ReindexTarget> attempted, IndexGenerationBinding binding, ReindexReport report) {
        for (ReindexTarget target : attempted.reversed()) {
            var dest = binding.targets().get(target.name());
            try {
                String actual = target.getSwitcher().resolveCurrent(dest.alias());
                if (java.util.Objects.equals(actual, dest.active())) {
                    continue;
                }
                if (dest.active() == null || !dest.building().equals(actual)) {
                    throw new IllegalStateException("无法安全回退，实际指向 " + actual);
                }
                target.getSwitcher().switchTo(dest.alias(), dest.active());
                requireCurrent(target, dest.active());
                report.addRolledBack(target.name());
            } catch (Exception e) {
                report.setFailureStage(ReindexReport.STAGE_ROLLBACK);
                report.appendManualInterventionHint("后端 " + target.name() + " 别名 " + dest.alias()
                        + " 应指回 " + dest.active() + "，候选目标 " + dest.building() + "。回滚失败: " + e.getMessage());
            }
        }
    }

    private void cleanupOldGenerations(long to, ReindexReport report) {
        long dropUpTo = to - keepGenerations - 1;
        for (long gen = 1; gen <= dropUpTo; gen++) {
            String partition = GenerationRouting.partition(source.name(), gen);
            try {
                requireUnambiguousPartition(partition);
                for (ReindexTarget target : targets) {
                    dropAndVerify(target, gen, to);
                }
                stateRepository.removePartition(partition);
                if (!stateRepository.load(partition).isEmpty()) {
                    throw new IllegalStateException("文档状态未完全清理");
                }
            } catch (Exception e) {
                report.appendManualInterventionHint("清理旧代际 " + partition + " 失败: " + e.getMessage());
                log.warn("清理旧代际 {} 失败", partition, e);
            }
        }
    }

    private void dropAndVerify(ReindexTarget target, long generation, long active) {
        var switcher = target.getSwitcher();
        String alias = target.getLogicalName();
        String physical = switcher.physicalName(alias, generation);
        try {
            for (long retained = active; retained > active - keepGenerations - 1; retained--) {
                if (physical.equals(switcher.physicalName(alias, retained))) {
                    throw new IllegalStateException("物理名与保留代冲突");
                }
            }
            if (switcher.exists(physical)) {
                switcher.drop(physical);
                if (switcher.exists(physical)) {
                    throw new IllegalStateException("删除后仍然存在");
                }
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("后端 " + target.name() + " 物理目标 " + physical
                    + ": " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // 代际状态编解码（复用 IndexStateRepository，不改接口，守 Y1）
    // ------------------------------------------------------------------

    IndexGenerationState loadGenerationState(String sourceName) {
        return GenerationRouting.load(stateRepository, sourceName);
    }

    void saveGenerationState(IndexGenerationState state) {
        GenerationRouting.save(stateRepository, state);
    }
}
