package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.DocumentChunk;
import io.nebula.ai.rag.chunking.pack.ChunkIdStrategy;
import io.nebula.ai.rag.chunking.pack.ChunkPacker;
import io.nebula.ai.rag.chunking.pack.PackOptions;
import io.nebula.ai.rag.chunking.parse.DocElement;
import io.nebula.ai.rag.chunking.parse.StructureParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 增量索引管线（P2-min，详细设计 §2.2）
 * <p>
 * 先记录每个后端可能存在的 ID，再覆盖写入目标块并清理旧块。只有所有后端完成后
 * 才提交文档版本。失败范围随状态库保留，后续同步可以重入或对齐删除。
 *
 * @author Nebula Framework
 * @since 2.1.1
 */
public class IndexingPipeline {

    private static final Logger log = LoggerFactory.getLogger(IndexingPipeline.class);

    private final Map<String, StructureParser> parsersByFormat;
    private final PackOptions effectiveOptions;
    private final PackSignature packSignature;
    private final List<IndexSink> sinks;
    private final IndexStateRepository stateRepository;
    private final IndexPlanner planner;
    private final IndexStateFormat stateFormat;
    private final IndexTargetPolicy policy;
    private final Set<String> sinkNames;
    private final List<ReindexTarget> targets;

    public IndexingPipeline(List<StructureParser> parsers, PackOptions packOptions,
                            List<IndexSink> sinks, IndexStateRepository stateRepository,
                            IndexPlanner planner) {
        this(parsers, packOptions, sinks, stateRepository, planner, List.of());
    }

    public IndexingPipeline(List<StructureParser> parsers, PackOptions packOptions,
                            List<IndexSink> sinks, IndexStateRepository stateRepository,
                            IndexPlanner planner, List<ReindexTarget> targets) {
        this(parsers, packOptions, sinks, stateRepository, planner, targets, IndexTargetPolicy.shared());
    }

    public IndexingPipeline(List<StructureParser> parsers, PackOptions packOptions,
                            List<IndexSink> sinks, IndexStateRepository stateRepository,
                            IndexPlanner planner, List<ReindexTarget> targets, IndexTargetPolicy policy) {
        this(packOptions, sinks, stateRepository, planner, targets, parserTable(parsers), policy);
    }

    static Map<String, StructureParser> parserTable(List<StructureParser> parsers) {
        if (parsers == null || parsers.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个 StructureParser");
        }
        var table = new LinkedHashMap<String, StructureParser>();
        for (StructureParser parser : parsers) {
            table.putIfAbsent(parser.format(), parser);
        }
        return table;
    }

    // 重建先按本轮解析器表预检快照，再将同一张表交给绑定物理目标的管线。
    IndexingPipeline(PackOptions packOptions, List<IndexSink> sinks, IndexStateRepository stateRepository,
                     IndexPlanner planner, List<ReindexTarget> targets, Map<String, StructureParser> parsersByFormat,
                     IndexTargetPolicy policy) {
        this.policy = java.util.Objects.requireNonNull(policy);
        if (sinks == null || sinks.isEmpty()) {
            throw new IllegalArgumentException("至少需要一个 IndexSink");
        }
        if (stateRepository == null) {
            throw new IllegalArgumentException("IndexStateRepository 不能为空");
        }
        if (planner == null) {
            throw new IllegalArgumentException("IndexPlanner 不能为空");
        }
        this.parsersByFormat = parsersByFormat;
        this.effectiveOptions = forceDeterministicId(
                packOptions != null ? packOptions : PackOptions.defaults());
        this.effectiveOptions.validate();
        this.packSignature = PackSignature.of(effectiveOptions);
        this.sinks = List.copyOf(sinks);
        this.stateRepository = stateRepository;
        this.stateFormat = new IndexStateFormat(stateRepository, policy);
        this.planner = planner;
        Map<String, Boolean> names = new LinkedHashMap<>();
        for (IndexSink sink : this.sinks) {
            if (sink.name() == null || sink.name().isBlank() || names.put(sink.name(), true) != null) {
                throw new IllegalArgumentException("索引后端名称为空或重复: " + sink.name());
            }
        }
        this.sinkNames = Set.copyOf(names.keySet());
        this.targets = List.copyOf(targets);
        if (!targets.isEmpty()) {
            GenerationRouting.requireNames(targets, sinkNames);
        }
    }

    /**
     * 跑一次增量索引
     */
    public IndexRunReport run(DocumentSource source) {
        String sourceName = GenerationRouting.sourceName(source);
        policy.requireSource(sourceName, false);
        var snapshot = IndexPlanner.readSnapshot(source, sourceName);
        var preflight = validateFormats(sourceName, snapshot, parsersByFormat);
        if (preflight.getFailed() != 0) {
            return preflight;
        }
        IndexGenerationState state = GenerationRouting.load(stateRepository, sourceName);
        if (state.recorded) policy.requireFormat(sourceName, state.getChunkIdFormat());
        if (state.getActiveGeneration() == 0 && state.getBuildingGeneration() == 0) {
            return runPartition(sourceName, snapshot, sourceName, sinks, stateFormat);
        }
        policy.requireSource(sourceName, true);
        String partition = GenerationRouting.partition(sourceName, state.getActiveGeneration());
        if (state.getActiveGeneration() > 0) {
            GenerationRouting.requireUnambiguousPartition(stateRepository, partition);
        }
        List<ReindexTarget> bound = targets.isEmpty()
                ? GenerationRouting.infer(sinks, state.getBinding()) : targets;
        GenerationRouting.requireNames(bound, sinkNames);
        var verified = GenerationRouting.inspect(state, bound, state.getBuildingGeneration());
        if (!verified.equals(state.getBinding())) {
            if (state.getSchemaVersion() >= 3) stateFormat.verifyGeneration();
            else stateFormat.verify();
            state.setChunkIdFormat(policy.chunkIdFormat());
            state.setBinding(verified);
            state.setSchemaVersion(Math.max(2, state.getSchemaVersion()));
            GenerationRouting.checkpoint(stateRepository, state);
        }
        List<IndexSink> active = state.getActiveGeneration() == 0 ? sinks
                : GenerationRouting.bind(bound, verified, false);
        return runPartition(sourceName, snapshot, partition, active, stateFormat);
    }

    static IndexRunReport validateFormats(String sourceName, List<SourceDocument> snapshot,
                                          Map<String, StructureParser> parsers) {
        var report = new IndexRunReport(sourceName);
        int position = 0;
        for (var doc : snapshot) {
            position++;
            String format = doc.getFormat();
            if (format == null || format.isBlank() || !parsers.containsKey(format)) {
                String reason = format == null || format.isBlank() ? "格式为空" : "没有注册对应的解析器";
                report.recordFailure(doc.getId(), "format", "位置 " + position + "，格式 [" + format + "]，" + reason);
            }
        }
        return report;
    }

    // 重建显式固定在建代，不再解析活动代，避免在续跑中覆盖线上内容。
    IndexRunReport runPartition(String sourceName, List<SourceDocument> snapshot, String partition,
                                List<IndexSink> bound, IndexStateFormat format) {
        IndexRunReport report = new IndexRunReport(sourceName);
        // hash 优先取源提供的；缺失时现算
        for (SourceDocument doc : snapshot) {
            if (doc.getContentHash() == null || doc.getContentHash().isBlank()) {
                doc.setContentHash(Sha256ContentHash.of(doc.getContent()));
            }
        }

        Map<String, DocIndexState> states = stateRepository.load(partition);
        try {
            policy.verifyPartition(sourceName, states);
        } catch (IllegalStateException e) {
            report.recordFailure(sourceName, "state", e.getMessage());
            return report;
        }
        IndexPlan plan = planner.plan(snapshot, states, sinkNames);
        var recheck = packingChanges(snapshot, states, plan);
        if (!recheck.isEmpty() || !plan.getToAdd().isEmpty() || !plan.getToUpdate().isEmpty() || !plan.getToDelete().isEmpty()) {
            format.verify();
        }

        for (DocIndexState toDelete : plan.getToDelete()) {
            change(partition, bound, null, toDelete, report, false);
        }
        for (SourceDocument doc : plan.getToAdd()) {
            change(partition, bound, doc, states.get(doc.getId()), report, false);
        }
        for (SourceDocument doc : plan.getToUpdate()) {
            change(partition, bound, doc, states.get(doc.getId()), report, false);
        }

        for (SourceDocument doc : recheck) {
            change(partition, bound, doc, states.get(doc.getId()), report, true);
        }

        log.info("索引运行完成: {}", report.toComparableSummary());
        return report;
    }

    // 不改变自定义规划器已作出的增删改决定，只补充跳过的旧配置和需要重新度量的文档。
    private List<SourceDocument> packingChanges(List<SourceDocument> snapshot, Map<String, DocIndexState> states,
                                                 IndexPlan plan) {
        if (states.isEmpty()) return List.of();
        var planned = new HashSet<String>();
        plan.getToAdd().forEach(doc -> planned.add(doc.getId()));
        plan.getToUpdate().forEach(doc -> planned.add(doc.getId()));
        plan.getToDelete().forEach(state -> planned.add(state.getDocId()));
        var changes = new ArrayList<SourceDocument>();
        for (var doc : snapshot) {
            var previous = states.get(doc.getId());
            if (previous != null && !planned.contains(doc.getId())
                    && (packSignature.compareOutput() || !packSignature.settings().equals(previous.getIndexedPackSignature()))) {
                changes.add(doc);
            }
        }
        return changes;
    }

    private void change(String partition, List<IndexSink> bound, SourceDocument doc,
                        DocIndexState existing, IndexRunReport report, boolean recheck) {
        boolean removing = doc == null;
        DocIndexState state = existing == null ? new DocIndexState(doc.getId()) : existing.copy();
        String stage = "parse";
        try {
            List<DocumentChunk> chunks = removing ? List.of() : parseAndPack(doc);
            if (!removing) policy.assign(report.getSourceName(), doc.getId(), chunks);
            List<String> ids = chunks.stream().map(DocumentChunk::getId).toList();
            var version = removing ? null : packSignature.version(doc, chunks);
            if (recheck && state.getProgress() == null && version.signature().equals(state.getIndexedPackSignature())
                    && ids.equals(state.getChunkIds())) {
                return;
            }
            stage = "state";
            state.setChunkIdFormat(policy.chunkIdFormat());
            IndexProgress.begin(state, sinkNames, removing ? null : version.target(), ids);
            // 任何一次远端调用都可能已经部分生效，必须先把待处理范围安全落库。
            stateRepository.save(partition, state);
            Set<String> desired = Set.copyOf(ids);
            for (IndexSink sink : bound) {
                if (state.getSinkStatus().get(sink.name()) == SinkStatus.DONE) {
                    continue;
                }
                stage = sink.name();
                writeBackend(partition, state, sink, chunks, desired);
                state.setProgress(state.getProgress().with(stage, IndexProgress.Blocks.complete(ids)));
                state.getSinkStatus().put(stage, SinkStatus.DONE);
                stage = "state";
                if (state.getSinkStatus().containsValue(SinkStatus.PENDING)) {
                    stateRepository.save(partition, state);
                }
            }
            if (removing) {
                stateRepository.remove(partition, state.getDocId());
                report.recordDeleted();
            } else {
                state.setContentHash(doc.getContentHash());
                state.setIndexedFormat(doc.getFormat());
                state.setIndexedPackSignature(version.signature());
                state.setChunkIds(ids);
                state.setGeneration(state.getGeneration() + 1);
                state.setProgress(null);
                stateRepository.save(partition, state);
                if (existing == null) {
                    report.recordAdded();
                } else {
                    report.recordUpdated();
                }
            }
        } catch (Exception e) {
            log.warn("同步文档 {} 失败(阶段={}): {}", state.getDocId(), stage, e.getMessage());
            report.recordFailure(state.getDocId(), stage, e.getMessage());
        }
    }

    private void writeBackend(String partition, DocIndexState state, IndexSink sink,
                              List<DocumentChunk> chunks, Set<String> desired) {
        IndexProgress progress = state.getProgress();
        IndexProgress.Blocks blocks = progress.backends().get(sink.name());
        List<String> obsolete = blocks.possible().stream().filter(id -> !desired.contains(id)).toList();
        boolean deleting = false;
        try {
            if (!chunks.isEmpty()) {
                sink.upsert(state.getDocId(), chunks);
            }
            if (!obsolete.isEmpty()) {
                deleting = true;
                sink.delete(state.getDocId(), obsolete);
            }
        } catch (IndexSinkException failure) {
            // 仅采信本次请求范围内的逐项确认，超时和只有汇总数的情况沿用写入前的并集。
            Set<String> attempted = deleting ? Set.copyOf(obsolete) : desired;
            List<String> confirmed = failure.getSucceededIds().stream().filter(attempted::contains).toList();
            if (!confirmed.isEmpty()) {
                state.setProgress(progress.with(sink.name(), blocks.acknowledge(confirmed, deleting)));
                stateRepository.save(partition, state);
            }
            throw failure;
        }
    }

    private List<DocumentChunk> parseAndPack(SourceDocument doc) {
        StructureParser parser = parsersByFormat.get(doc.getFormat());
        if (parser == null) {
            throw new IllegalStateException("没有匹配格式 " + doc.getFormat()
                    + " 的 StructureParser; 已注册: " + parsersByFormat.keySet());
        }
        List<DocElement> elements = parser.parse(doc.getContent(), null);
        return new ChunkPacker(effectiveOptions).pack(doc.getId(), elements);
    }

    /**
     * 强制确定性块 ID：复制传入选项、把 idStrategy 换成 {@link ChunkIdStrategy#deterministic()}；
     * 若传入的是非确定性策略则 warn（评测与增量对齐都要求「同文档重复切分产出同一套 ID」）。
     */
    private PackOptions forceDeterministicId(PackOptions source) {
        PackOptions options = new PackOptions();
        options.setMaxChunkSize(source.getMaxChunkSize());
        options.setOverlap(source.getOverlap());
        options.setPreserveTypes(source.getPreserveTypes());
        options.setSeparators(source.getSeparators());
        options.setLengthMeasure(source.getLengthMeasure());
        options.setLengthMeasureVersion(source.getLengthMeasureVersion());
        options.setBreadcrumbToContent(source.isBreadcrumbToContent());
        options.setCodeSummaryToContent(source.isCodeSummaryToContent());
        options.setIdStrategy(ChunkIdStrategy.deterministic());
        if (!isDeterministic(source.getIdStrategy())) {
            log.warn("索引管线强制使用确定性块 ID: 传入的 idStrategy 非确定性, 已忽略。"
                    + "增量差分靠 ID 对齐, 随机 ID 会让每次重跑都全量重写");
        }
        return options;
    }

    /**
     * 双探针判定策略是否确定性：同一输入两次产出相同即视为确定性
     */
    private boolean isDeterministic(ChunkIdStrategy strategy) {
        if (strategy == null) {
            return false;
        }
        DocumentChunk probe = new DocumentChunk();
        probe.setContent("__probe__");
        String first = strategy.chunkId("__probe_doc__", 0, probe);
        String second = strategy.chunkId("__probe_doc__", 0, probe);
        return first != null && first.equals(second);
    }
}
