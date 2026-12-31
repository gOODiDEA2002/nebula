package io.nebula.ai.rag.index;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档 × sink 的索引状态
 * <p>
 * 全部必需 sink 为 {@link SinkStatus#DONE} 才算该文档完成（上位 §4 决策 4）。
 * {@code schemaVersion} 首版为 1。
 *
 * @author Nebula Framework
 * @since 2.1.1
 */
public class DocIndexState {

    private String docId;

    private String contentHash;

    /** 上次所有后端完成写入时采用的解析格式。旧文档和代际记录没有此字段。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String indexedFormat;

    /** 与已完成块清单同时提交，历史记录缺失时重新分块。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String indexedPackSignature;

    private List<String> chunkIds;

    /** sinkName → DONE / PENDING */
    private Map<String, SinkStatus> sinkStatus = new LinkedHashMap<>();

    private long generation;

    private int schemaVersion = 1;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String chunkIdFormat;

    public String getChunkIdFormat() {
        return chunkIdFormat;
    }

    public void setChunkIdFormat(String chunkIdFormat) {
        this.chunkIdFormat = chunkIdFormat;
    }

    private IndexGenerationBinding binding;

    /** 仅用于源级代际记录，普通文档不额外写入空的清单字段。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private IndexGenerationHistory generationHistory;

    public IndexGenerationHistory getGenerationHistory() {
        return generationHistory;
    }

    public void setGenerationHistory(IndexGenerationHistory generationHistory) {
        this.generationHistory = generationHistory;
    }

    public IndexGenerationBinding getBinding() {
        return binding;
    }

    public void setBinding(IndexGenerationBinding binding) {
        this.binding = binding;
    }

    /** 第 2 版仅在写入或删除未完成时记录，完成后仍共用 chunkIds。 */
    private IndexProgress progress;

    public IndexProgress getProgress() {
        return progress;
    }

    public void setProgress(IndexProgress progress) {
        this.progress = progress;
    }

    public DocIndexState() {
    }

    public DocIndexState(String docId) {
        this.docId = docId;
    }

    /**
     * 深拷贝：状态库每次 save 应存快照，避免调用方后续 mutate 回写已存的进度
     */
    public DocIndexState copy() {
        DocIndexState copy = new DocIndexState(docId);
        copy.contentHash = contentHash;
        copy.indexedFormat = indexedFormat;
        copy.indexedPackSignature = indexedPackSignature;
        copy.chunkIds = chunkIds != null ? List.copyOf(chunkIds) : null;
        copy.sinkStatus = new LinkedHashMap<>(sinkStatus);
        copy.generation = generation;
        copy.schemaVersion = schemaVersion;
        copy.binding = binding;
        copy.chunkIdFormat = chunkIdFormat;
        copy.generationHistory = generationHistory;
        copy.progress = progress; // 不可变快照
        return copy;
    }

    public String getDocId() {
        return docId;
    }

    public void setDocId(String docId) {
        this.docId = docId;
    }

    public String getIndexedFormat() {
        return indexedFormat;
    }

    public void setIndexedFormat(String indexedFormat) {
        this.indexedFormat = indexedFormat;
    }

    public String getIndexedPackSignature() {
        return indexedPackSignature;
    }

    public void setIndexedPackSignature(String indexedPackSignature) {
        this.indexedPackSignature = indexedPackSignature;
    }

    public String getContentHash() {
        return contentHash;
    }

    public void setContentHash(String contentHash) {
        this.contentHash = contentHash;
    }

    public List<String> getChunkIds() {
        return chunkIds;
    }

    public void setChunkIds(List<String> chunkIds) {
        this.chunkIds = chunkIds;
    }

    public Map<String, SinkStatus> getSinkStatus() {
        return sinkStatus;
    }

    public void setSinkStatus(Map<String, SinkStatus> sinkStatus) {
        this.sinkStatus = sinkStatus != null ? sinkStatus : new LinkedHashMap<>();
    }

    public long getGeneration() {
        return generation;
    }

    public void setGeneration(long generation) {
        this.generation = generation;
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public void setSchemaVersion(int schemaVersion) {
        this.schemaVersion = schemaVersion;
    }
}
