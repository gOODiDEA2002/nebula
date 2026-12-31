package io.nebula.ai.rag.index;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 索引差分计划器
 * <p>
 * 对齐规则（详细设计 §2.2）：
 * <ul>
 *   <li>状态库没有 → toAdd；</li>
 *   <li>hash 或格式变了、旧状态缺少格式，或任一必需 sink 未 DONE → toUpdate；</li>
 *   <li>hash 和已记录格式均未变且全 sink DONE → 跳过；</li>
 *   <li>状态库有、快照没有 → toDelete（快照完整语义）。</li>
 * </ul>
 *
 * @author Nebula Framework
 * @since 2.1.1
 */
public class IndexPlanner {

    static List<SourceDocument> readSnapshot(DocumentSource source, String sourceName) {
        // 数据源可能跨轮复用文档，管线计算的摘要只属于本轮快照。
        var documents = new ArrayList<>(source.snapshot());
        documents.replaceAll(doc -> {
            if (doc == null) {
                return null; // 由 uniqueIds 统一给出位置和来源
            }
            var copy = new SourceDocument(doc.getId(), doc.getContent(), doc.getFormat());
            copy.setContentHash(doc.getContentHash());
            var metadata = doc.getMetadata();
            if (metadata != null) {
                copy.setMetadata(new LinkedHashMap<>(metadata));
            }
            return copy;
        });
        uniqueIds(sourceName, documents);
        return Collections.unmodifiableList(documents);
    }

    private static Set<String> uniqueIds(String source, List<SourceDocument> documents) {
        Map<String, Integer> firstPosition = new HashMap<>();
        int position = 0;
        for (SourceDocument doc : documents) {
            position++;
            if (doc == null || doc.getId() == null || doc.getId().isBlank()) {
                throw new IllegalArgumentException("数据源 " + source + " 文档或 ID 为空，位置 " + position);
            }
            Integer first = firstPosition.putIfAbsent(doc.getId(), position);
            if (first != null) {
                throw new IllegalArgumentException("数据源 " + source + " 文档 ID 重复: " + doc.getId()
                        + "，位置 " + first + " 和 " + position);
            }
        }
        return firstPosition.keySet();
    }

    /**
     * 计算差分计划
     *
     * @param snapshot          当前快照
     * @param states            状态库中该源的现有状态（docId → 状态）
     * @param requiredSinkNames 必需 sink 名集合；判断「全 sink DONE」用
     */
    public IndexPlan plan(List<SourceDocument> snapshot, Map<String, DocIndexState> states,
                          Set<String> requiredSinkNames) {
        List<SourceDocument> toAdd = new ArrayList<>();
        List<SourceDocument> toUpdate = new ArrayList<>();
        List<DocIndexState> toDelete = new ArrayList<>();

        Set<String> snapshotIds = uniqueIds("快照", snapshot);
        int position = 0;
        for (SourceDocument doc : snapshot) {
            position++;
            if (doc.getFormat() == null || doc.getFormat().isBlank()) {
                throw new IllegalArgumentException("快照文档 " + doc.getId() + " 格式为空，位置 " + position);
            }
            DocIndexState state = states.get(doc.getId());
            if (state == null) {
                toAdd.add(doc);
            } else if (state.getProgress() != null
                    || !Objects.equals(doc.getContentHash(), state.getContentHash())
                    || state.getIndexedFormat() == null
                    || !state.getIndexedFormat().equals(doc.getFormat())
                    || !allSinksDone(state, requiredSinkNames)) {
                toUpdate.add(doc);
            }
        }

        for (Map.Entry<String, DocIndexState> entry : states.entrySet()) {
            if (!snapshotIds.contains(entry.getKey())) {
                toDelete.add(entry.getValue());
            }
        }

        return new IndexPlan(toAdd, toUpdate, toDelete);
    }

    private boolean allSinksDone(DocIndexState state, Set<String> requiredSinkNames) {
        if (!requiredSinkNames.containsAll(state.getSinkStatus().keySet())) {
            return false;
        }
        for (String sinkName : requiredSinkNames) {
            if (state.getSinkStatus().get(sinkName) != SinkStatus.DONE) {
                return false;
            }
        }
        return true;
    }
}
