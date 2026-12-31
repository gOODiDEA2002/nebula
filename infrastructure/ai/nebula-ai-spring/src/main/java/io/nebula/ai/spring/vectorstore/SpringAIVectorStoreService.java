package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.embedding.EmbeddingService;
import io.nebula.ai.core.exception.VectorStoreException;
import io.nebula.ai.core.model.Document;
import io.nebula.ai.core.model.SearchRequest;
import io.nebula.ai.core.model.SearchResult;
import io.nebula.ai.core.vectorstore.CheckedBatchUpsert;
import io.nebula.ai.core.vectorstore.VectorStoreService;
import io.nebula.ai.spring.config.VectorStoreProperties;

import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 基于Spring AI的向量存储服务实现
 * 
 * 包含批处理和重试机制，提供开箱即用的可靠性保证
 * 
 * @author Nebula Framework
 * @since 2.0.0
 */
@ConditionalOnMissingBean(name = "vectorStoreService")
public class SpringAIVectorStoreService implements VectorStoreService, CheckedBatchUpsert {

    private static final Logger log = LoggerFactory.getLogger(SpringAIVectorStoreService.class);

    private static final int READ_BATCH_SIZE = 128;

    private final VectorStore vectorStore;
    private final EmbeddingService embeddingService;
    private final VectorStoreProperties properties;
    private final NativeVectorStore nativeStore;
    private final QdrantIdMappingVectorStore mapping;

    @Value("${nebula.ai.rag.indexing.reindex.vector-alias:}")
    private String reindexAlias = "";

    @Autowired
    public SpringAIVectorStoreService(
            VectorStore vectorStore, 
            EmbeddingService embeddingService,
            VectorStoreProperties properties) {
        this.vectorStore = vectorStore;
        this.embeddingService = embeddingService;
        this.properties = properties;
        this.mapping = vectorStore instanceof QdrantIdMappingVectorStore mapped ? mapped : null;
        VectorStore backend = mapping == null ? vectorStore : mapping.getDelegate();
        this.nativeStore = backend instanceof NativeVectorStore supported ? supported : null;
        
        log.info("初始化 SpringAIVectorStoreService - 批处理: {}, 批大小: {}, 重试: {}, 最大重试: {}",
                properties.isBatchingEnabled(), properties.getBatchSize(),
                properties.isRetryEnabled(), properties.getMaxRetryAttempts());
        log.debug("  - vectorStore类型: {}", vectorStore.getClass().getName());
        log.debug("  - embeddingService类型: {}", embeddingService.getClass().getName());
    }

    @Override
    public boolean add(Document document) {
        try {
            log.debug("添加文档到向量存储: {}", document.getId());

            org.springframework.ai.document.Document springDocument = convertToSpringDocument(document);
            vectorStore.add(List.of(springDocument));
            return true;

        } catch (Exception e) {
            log.error("添加文档失败: {}", e.getMessage(), e);
            throw new VectorStoreException("添加文档失败: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean upsert(Document document) {
        return nativeStore instanceof NativeChromaVectorStore ? update(document) : add(document);
    }

    @Override
    public void upsertChecked(List<Document> documents, Consumer<String> onSuccess) {
        if (nativeStore instanceof NativeQdrantVectorStore qdrant) {
            var points = documents.stream().map(this::convertToSpringDocument).map(this::pointDocument).toList();
            var write = qdrant.prepareAdd(points, mapping);
            for (int i = 0; i < points.size(); i++) {
                write.accept(List.of(points.get(i)));
                onSuccess.accept(documents.get(i).getId());
            }
        } else {
            for (var document : documents) {
                if (!upsert(document)) throw new VectorStoreException("向量写入失败: " + document.getId());
                onSuccess.accept(document.getId());
            }
        }
    }

    private org.springframework.ai.document.Document pointDocument(org.springframework.ai.document.Document document) {
        return mapping == null ? document : mapping.toPointDocument(document);
    }

    @Override
    public int addAll(List<Document> documents) {
        try {
            log.debug("批量添加文档到向量存储: {} 条", documents.size());

            List<org.springframework.ai.document.Document> springDocuments = documents.stream()
                    .map(this::convertToSpringDocument)
                    .collect(Collectors.toList());

            Consumer<List<org.springframework.ai.document.Document>> write = vectorStore::add;
            if (nativeStore instanceof NativeQdrantVectorStore qdrant) {
                springDocuments = springDocuments.stream().map(this::pointDocument).toList();
                write = qdrant.prepareAdd(springDocuments, mapping);
            }
            // 检查是否启用批处理
            if (!properties.isBatchingEnabled() || documents.size() <= properties.getBatchSize()) {
                // 不启用批处理或文档数量小于批大小，直接添加
                addWithRetry(springDocuments, write);
                return documents.size();
            }

            // 分批处理
            int totalProcessed = 0;
            int batchSize = properties.getBatchSize();
            
            for (int i = 0; i < springDocuments.size(); i += batchSize) {
                int endIndex = Math.min(i + batchSize, springDocuments.size());
                List<org.springframework.ai.document.Document> batch = springDocuments.subList(i, endIndex);
                
                log.debug("处理批次 {}/{}: {} 个文档", 
                        (i / batchSize) + 1, 
                        (springDocuments.size() + batchSize - 1) / batchSize,
                        batch.size());
                
                // 带重试的添加操作
                addWithRetry(batch, write);
                totalProcessed += batch.size();
                
                // 批次间延迟
                if (endIndex < springDocuments.size() && properties.getBatchDelayMs() > 0) {
                    Thread.sleep(properties.getBatchDelayMs());
                }
            }
            
            log.info("成功批量添加 {} 个文档到向量存储", totalProcessed);
            return totalProcessed;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("批量添加文档被中断: {}", e.getMessage(), e);
            throw new VectorStoreException("批量添加文档被中断: " + e.getMessage(), e);
        } catch (Exception e) {
            log.error("批量添加文档失败: {}", e.getMessage(), e);
            throw new VectorStoreException("批量添加文档失败: " + e.getMessage(), e);
        }
    }
    
    /**
     * 带重试的添加文档（框架级可靠性保证）
     * 
     * @param documents Spring AI 文档列表
     * @throws VectorStoreException 所有重试失败后抛出
     */
    private void addWithRetry(List<org.springframework.ai.document.Document> documents,
                              Consumer<List<org.springframework.ai.document.Document>> write) throws VectorStoreException {
        if (!properties.isRetryEnabled()) {
            // 不启用重试，直接添加
            log.debug("重试未启用，直接添加 {} 个文档", documents.size());
            write.accept(documents);
            return;
        }
        
        Exception lastException = null;
        int maxAttempts = properties.getMaxRetryAttempts();
        long overallStartTime = System.currentTimeMillis();
        
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            long attemptStartTime = System.currentTimeMillis();
            try {
                log.debug("尝试添加文档 (第 {}/{} 次), 文档数量: {}", attempt, maxAttempts, documents.size());
                
                // 调用向量存储添加文档
                write.accept(documents);
                
                long attemptElapsedTime = System.currentTimeMillis() - attemptStartTime;
                if (attempt > 1) {
                    long overallElapsedTime = System.currentTimeMillis() - overallStartTime;
                    log.info("重试成功 (第 {} 次尝试)", attempt);
                    log.info("  本次尝试耗时: {} ms", attemptElapsedTime);
                    log.info("  总耗时（含重试）: {} ms", overallElapsedTime);
                } else {
                    log.debug("首次尝试成功，耗时: {} ms", attemptElapsedTime);
                }
                return; // 成功，直接返回
                
            } catch (NativeQdrantVectorStore.TargetChanged e) {
                throw e;
            } catch (Exception e) {
                lastException = e;
                long attemptElapsedTime = System.currentTimeMillis() - attemptStartTime;
                
                // 记录详细的错误信息
                log.error("⚠️ 添加文档失败 (尝试 {}/{})", attempt, maxAttempts);
                log.error("- 错误类型: {}", e.getClass().getName());
                log.error("- 错误信息: {}", e.getMessage());
                log.error("- 文档数量: {}", documents.size());
                log.error("- 本次尝试耗时: {} ms", attemptElapsedTime);
                
                // 记录根本原因
                Throwable rootCause = getRootCause(e);
                if (rootCause != e) {
                    log.error("- 根本原因: {} - {}", rootCause.getClass().getName(), rootCause.getMessage());
                }
                
                if (attempt < maxAttempts) {
                    // 指数退避策略
                    long delayMs = properties.getRetryDelayMs() * (long) Math.pow(2, attempt - 1);
                    log.warn("{}ms 后进行第 {} 次重试...", delayMs, attempt + 1);
                    
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        log.error("重试被中断", ie);
                        throw new VectorStoreException("重试被中断", ie);
                    }
                } else {
                    long overallElapsedTime = System.currentTimeMillis() - overallStartTime;
                    log.error("❌ 所有重试均失败 ({} 次尝试)", maxAttempts);
                    log.error("- 总耗时: {} ms", overallElapsedTime);
                    log.error("- 完整异常堆栈:", e);
                }
            }
        }
        
        // 所有重试都失败，抛出最后一个异常
        throw new VectorStoreException("批量添加文档失败（已重试 " + maxAttempts + " 次）: " + lastException.getMessage(), lastException);
    }

    @Override
    public CompletableFuture<Boolean> addAsync(Document document) {
        return CompletableFuture.supplyAsync(() -> add(document));
    }

    @Override
    public CompletableFuture<Integer> addAllAsync(List<Document> documents) {
        return CompletableFuture.supplyAsync(() -> addAll(documents));
    }

    @Override
    public Document get(String id) {
        requireId(id);
        List<Document> found = getAll(List.of(id));
        return found.isEmpty() ? null : found.getFirst();
    }

    @Override
    public List<Document> getAll(List<String> ids) {
        if (ids == null) {
            throw new IllegalArgumentException("向量文档 ID 列表不能为空");
        }
        if (ids.isEmpty()) {
            return List.of();
        }
        NativeVectorStore backend = requireNativeStore();
        boolean nativeUuid = nativeUuidMode();
        Map<String, String> requested = new LinkedHashMap<>();
        List<String> lookup = new ArrayList<>(ids.size());
        for (String id : ids) {
            requireId(id);
            String nativeId = mapping == null ? backend.nativeId(id) : mapping.toPointId(id);
            lookup.add(nativeId);
            String previous = requested.putIfAbsent(nativeId, id);
            if (!nativeUuid && previous != null && !previous.equals(id)) {
                throw new VectorStoreException("多个业务 ID 指向同一向量主键: " + nativeId);
            }
        }

        List<String> keys = new ArrayList<>(requested.keySet());
        Map<String, NativeVectorStore.Row> found = new HashMap<>();
        try {
            for (int i = 0; i < keys.size(); i += READ_BATCH_SIZE) {
                var batch = keys.subList(i, Math.min(i + READ_BATCH_SIZE, keys.size()));
                var pending = new HashSet<>(batch);
                for (var row : backend.read(batch)) {
                    String key = nativeUuid ? backend.nativeId(row.id()) : row.id();
                    String id = requested.get(key);
                    if (!pending.remove(key)) {
                        throw new VectorStoreException("向量库返回了未请求或重复的主键: " + row.id());
                    }
                    if (nativeUuid) nativeSearchId(key, row.metadata());
                    else if (mapping == null) verifyId(row, "nebula_id", id);
                    else if (!id.equals(mapping.verifiedId(key, row.metadata()))) {
                        throw new VectorStoreException("文档身份冲突: " + key);
                    }
                    found.put(key, row);
                }
            }
        } catch (VectorStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new VectorStoreException("按主键读取向量文档失败: " + getCollectionName(), e);
        }
        List<Document> result = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            var row = found.get(lookup.get(i));
            if (row != null) {
                result.add(Document.builder().id(ids.get(i)).content(row.content()).metadata(row.metadata()).build());
            }
        }
        return result;
    }

    private boolean nativeUuidMode() {
        return mapping == null && nativeStore instanceof NativeQdrantVectorStore;
    }

    // 物理 UUID 按规范形式核对。搜索保留写入时的拼写，数值点仍按原值校验。
    private String nativeSearchId(String pointId, Map<String, Object> metadata) {
        return ((NativeQdrantVectorStore) nativeStore).verifiedId(pointId, metadata);
    }

    private static void verifyId(NativeVectorStore.Row row, String field, String id) {
        Object original = row.metadata().get(field);
        if (original != null && !id.equals(original)) {
            throw new VectorStoreException("文档身份冲突: " + row.id() + ", " + field);
        }
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("向量文档 ID 不能为空");
        }
    }

    private NativeVectorStore requireNativeStore() {
        if (nativeStore == null) {
            throw new VectorStoreException("当前向量存储未提供精确操作能力: " + vectorStore.getClass().getName());
        }
        return nativeStore;
    }

    @Override
    public boolean delete(String id) {
        try {
            log.debug("删除文档: {}", id);

            // Spring AI VectorStore 支持按ID删除
            vectorStore.delete(List.of(id));
            return true;

        } catch (Exception e) {
            log.error("删除文档失败: {}", e.getMessage(), e);
            throw new VectorStoreException("删除文档失败: " + e.getMessage(), e);
        }
    }

    @Override
    public int deleteAll(List<String> ids) {
        try {
            log.debug("批量删除文档: {} 条", ids.size());

            vectorStore.delete(ids);
            return ids.size();

        } catch (Exception e) {
            log.error("批量删除文档失败: {}", e.getMessage(), e);
            throw new VectorStoreException("批量删除文档失败: " + e.getMessage(), e);
        }
    }

    @Override
    public int deleteByFilter(Map<String, Object> filter) {
        var snapshot = validatedFilter(filter);
        if (snapshot.isEmpty()) {
            throw new IllegalArgumentException("向量删除条件不能为空");
        }
        return execute("无法确认向量删除目标或匹配数量",
                () -> requireNativeStore().select(snapshot).deleteAndVerify());
    }

    private static Map<String, Object> validatedFilter(Map<String, Object> filter) {
        Map<String, Object> snapshot = filter == null ? Map.of() : new LinkedHashMap<>(filter);
        snapshot.forEach((key, value) -> {
            if (key == null || key.isBlank() || key.startsWith("$") || !isScalar(value)) {
                throw new IllegalArgumentException("不支持的向量过滤条件: " + key);
            }
        });
        return snapshot;
    }

    private static <T> T execute(String message, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (IllegalArgumentException | VectorStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new VectorStoreException(message + ": " + e.getMessage(), e);
        }
    }

    private static boolean isScalar(Object value) {
        return value instanceof String || value instanceof Boolean
                || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                || value instanceof Double d && Double.isFinite(d) || value instanceof Float f && Float.isFinite(f);
    }

    @Override
    public boolean update(Document document) {
        if (document == null) {
            throw new IllegalArgumentException("向量文档不能为空");
        }
        requireId(document.getId());
        NativeVectorStore backend = requireNativeStore();
        if (mapping == null) {
            backend.nativeId(document.getId());
        }
        var expected = convertToSpringDocument(document);
        if (backend instanceof NativeChromaVectorStore chroma) {
            var replacement = prepare("Chroma", document.getId(), () -> chroma.prepareReplacement(expected));
            return updateOnce(document.getId(), replacement::write, replacement::matches, true);
        }
        if (backend instanceof NativeQdrantVectorStore qdrant) {
            var replacement = prepare("Qdrant", document.getId(), () ->
                    qdrant.prepareReplacement(pointDocument(expected), mapping));
            return updateOnce(document.getId(), replacement::write, ignored -> replacement.matches(), false);
        }
        throw new VectorStoreException("向量后端不支持单文档更新");
    }

    // 模型调用本身也可能超时。只有真正发起了向量写入，才允许按点回读核验。
    private <T> T prepare(String backend, String id, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (RuntimeException e) {
            if (getRootCause(e) instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new VectorStoreException("准备更新 " + backend + " 文档失败: " + id, e);
        }
    }

    @FunctionalInterface
    private interface WriteVerification {
        boolean matches(boolean acknowledged);
    }

    private boolean updateOnce(String id, Runnable write, WriteVerification verification, boolean verifySuccess) {
        RuntimeException unknown = null;
        try {
            write.run();
            if (!verifySuccess) {
                return true;
            }
        } catch (RuntimeException e) {
            if (getRootCause(e) instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw new VectorStoreException("向量文档更新被中断，结果未知: " + id, e);
            }
            if (!unknownWriteResult(e)) {
                throw new VectorStoreException("更新向量文档失败: " + id, e);
            }
            unknown = e;
        }
        try {
            if (verification.matches(unknown == null)) {
                return true;
            }
        } catch (RuntimeException readFailure) {
            if (getRootCause(readFailure) instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (unknown == null) {
                unknown = readFailure;
            } else if (readFailure != unknown) {
                unknown.addSuppressed(readFailure);
            }
        }
        if (unknown != null) {
            throw new VectorStoreException("向量文档更新结果未知: " + id, unknown);
        }
        throw new VectorStoreException("向量文档更新后向量、内容或元数据不符: " + id);
    }

    private static boolean unknownWriteResult(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NativeQdrantVectorStore.UnconfirmedWrite
                    || cause instanceof IOException || cause instanceof TimeoutException
                    || cause instanceof org.springframework.web.client.HttpServerErrorException) {
                return true;
            }
            if (cause instanceof io.grpc.StatusRuntimeException || cause instanceof io.grpc.StatusException) {
                return switch (io.grpc.Status.fromThrowable(cause).getCode()) {
                    case UNKNOWN, CANCELLED, DEADLINE_EXCEEDED, UNAVAILABLE -> true;
                    default -> false;
                };
            }
        }
        return false;
    }

    @Override
    public SearchResult search(String query, int topK) {
        return search(SearchRequest.query(query, topK));
    }

    @Override
    public SearchResult search(String query, int topK, double similarityThreshold) {
        return search(SearchRequest.builder()
                .query(query)
                .topK(topK)
                .similarityThreshold(similarityThreshold)
                .build());
    }

    @Override
    public SearchResult search(String query, int topK, Map<String, Object> filter) {
        return search(SearchRequest.builder()
                .query(query)
                .topK(topK)
                .filter(filter)
                .build());
    }

    @Override
    public SearchResult search(SearchRequest request) {
        try {
            log.debug("执行相似性搜索: query={}, topK={}", request.getQuery(), request.getTopK());

            org.springframework.ai.vectorstore.SearchRequest.Builder springRequestBuilder =
                org.springframework.ai.vectorstore.SearchRequest.builder()
                    .query(request.getQuery())
                    .topK(request.getTopK())
                    .similarityThreshold(request.getSimilarityThreshold());

            var filter = validatedFilter(request.getFilter());
            var results = filter.isEmpty() ? vectorStore.similaritySearch(springRequestBuilder.build())
                    : searchFiltered(springRequestBuilder, filter);

            return convertToNebulaSearchResult(results, request.getQuery());

        } catch (Exception e) {
            log.error("相似性搜索失败: {}", e.getMessage(), e);
            throw new VectorStoreException("相似性搜索失败: " + e.getMessage(), e);
        }
    }

    @Override
    public CompletableFuture<SearchResult> searchAsync(String query, int topK) {
        return CompletableFuture.supplyAsync(() -> search(query, topK));
    }

    @Override
    public CompletableFuture<SearchResult> searchAsync(SearchRequest request) {
        return CompletableFuture.supplyAsync(() -> search(request));
    }

    @Override
    public SearchResult searchByVector(List<Double> vector, int topK) {
        return searchByVector(vector, topK, Map.of());
    }

    @Override
    public SearchResult searchByVector(List<Double> vector, int topK, Map<String, Object> filter) {
        if (vector == null || vector.isEmpty() || topK <= 0) {
            throw new IllegalArgumentException("查询向量不能为空且 topK 必须为正数");
        }
        float[] query = new float[vector.size()];
        int index = 0;
        for (Double value : vector) {
            if (value == null || !Float.isFinite(value.floatValue())) {
                throw new IllegalArgumentException("向量分量超出单精度有限数值范围: " + index);
            }
            query[index++] = value.floatValue();
        }
        var snapshot = validatedFilter(filter);
        return execute("向量搜索失败", () -> {
            var results = requireNativeStore().search(query, topK, snapshot).stream()
                    .map(this::convertHit).toList();
            return SearchResult.builder().documents(results).totalFound(results.size())
                    .timestamp(LocalDateTime.now()).build();
        });
    }

    private SearchResult.DocumentResult convertHit(NativeVectorStore.Hit hit) {
        var row = hit.row();
        String id = row.id();
        if (mapping != null) id = mapping.verifiedId(id, row.metadata());
        else if (nativeUuidMode()) id = nativeSearchId(id, row.metadata());
        else verifyId(row, "nebula_id", id);
        var document = Document.builder().id(id).content(row.content()).metadata(row.metadata()).build();
        return SearchResult.DocumentResult.fromDocument(document, hit.score());
    }

    @Override
    public boolean exists(String id) {
        return get(id) != null;
    }

    @Override
    public long count() {
        return count(Map.of());
    }

    @Override
    public long count(Map<String, Object> filter) {
        var snapshot = validatedFilter(filter);
        return execute("向量计数失败", () -> requireNativeStore().select(snapshot).countAndVerify());
    }

    @Override
    public boolean clear() {
        var backend = requireNativeStore();
        String allowed = properties.getClearCollection();
        if (allowed == null || allowed.isBlank() || !allowed.equals(backend.collection())
                || allowed.chars().anyMatch(c -> "*?[]{}".indexOf(c) >= 0)) {
            throw new VectorStoreException("clear-collection 未明确授权当前物理集合: " + backend.collection());
        }
        backend.clearTarget(reindexAlias).clearAndVerify();
        return true;
    }

    @Override
    public boolean isAvailable() {
        try {
            // 尝试执行一个简单的搜索来检查服务可用性
            search("test", 1);
            return true;
        } catch (Exception e) {
            log.warn("向量存储服务不可用: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public String getCollectionName() {
        return nativeStore == null ? "nebula-documents" : nativeStore.collection();
    }

    @Override
    public boolean createCollection(int dimension) {
        if (dimension <= 0) {
            throw new IllegalArgumentException("集合维度必须为正数");
        }
        return execute("创建集合失败", () -> {
            requireNativeStore().createCollection(dimension, reindexAlias);
            return true;
        });
    }

    @Override
    public boolean deleteCollection() {
        log.warn("Spring AI VectorStore 暂不支持删除集合操作");
        return false;
    }

    @Override
    public boolean collectionExists() {
        return execute("查询集合失败", () -> requireNativeStore().collectionExists());
    }

    /**
     * 将Nebula Document转换为Spring AI Document
     */
    private org.springframework.ai.document.Document convertToSpringDocument(Document document) {
        // 创建可变的 HashMap 以便添加额外的元数据
        Map<String, Object> metadata = document.getMetadata() != null ? 
                new java.util.HashMap<>(document.getMetadata()) : new java.util.HashMap<>();
        
        // 将文档ID添加到元数据中，以便后续查询
        metadata.put("nebula_id", document.getId());
        metadata.put("nebula_created_at", document.getCreatedAt().toString());
        metadata.put("nebula_updated_at", document.getUpdatedAt().toString());

        return new org.springframework.ai.document.Document(
                document.getId(),
                document.getContent(),
                metadata
        );
    }

    /**
     * 将Spring AI Document转换为Nebula Document
     */
    private Document convertToNebulaDocument(org.springframework.ai.document.Document springDocument) {
        return Document.builder()
                .id(nativeUuidMode() ? nativeSearchId(springDocument.getId(), springDocument.getMetadata())
                        : springDocument.getId())
                .content(springDocument.getText())
                .metadata(springDocument.getMetadata())
                .build();
    }

    /**
     * 将Spring AI搜索结果转换为Nebula搜索结果
     * 相似度分数经 {@link #extractScore} 按官方契约(Document 本体 score)提取，并兼容旧契约与距离字段回退
     */
    private SearchResult convertToNebulaSearchResult(
            List<org.springframework.ai.document.Document> springResults, String query) {
        
        List<SearchResult.DocumentResult> nebulaResults = springResults.stream()
                .map(doc -> {
                    double score = extractScore(doc);
                    return SearchResult.DocumentResult.fromDocument(
                            convertToNebulaDocument(doc), score);
                })
                .collect(Collectors.toList());

        return SearchResult.builder()
                .documents(nebulaResults)
                .query(query)
                .totalFound(nebulaResults.size())
                .timestamp(LocalDateTime.now())
                .build();
    }

    /**
     * 从 Spring AI Document 提取相似度分数（分数越大越相似，0-1）
     *
     * <p>按四级回退读取，兼容官方实现与旧自研实现两种契约：
     * <ol>
     *   <li>官方 Spring AI 2.0 契约：分数写在 {@link org.springframework.ai.document.Document#getScore() Document 本体}（语义 1 - distance），优先取用；</li>
     *   <li>旧 CustomChromaVectorStore 契约：分数写在 metadata["score"]（Number），向后兼容；</li>
     *   <li>官方距离字段兜底：metadata 中 {@link org.springframework.ai.document.DocumentMetadata#DISTANCE} 存的是距离，换算相似度 score = 1.0 - distance；</li>
     *   <li>均取不到时返回 0.0。</li>
     * </ol>
     */
    private double extractScore(org.springframework.ai.document.Document doc) {
        // 1. 官方 SA 2.0 契约: 分数在 Document 本体
        if (doc.getScore() != null) {
            return doc.getScore();
        }
        Map<String, Object> md = doc.getMetadata();
        if (md != null) {
            // 2. 兼容旧 CustomChromaVectorStore 契约(metadata["score"])
            Object s = md.get("score");
            if (s instanceof Number n) {
                return n.doubleValue();
            }
            // 3. 兜底: 官方 metadata 距离字段(DocumentMetadata.DISTANCE, 语义 score = 1 - distance)
            Object d = md.get(org.springframework.ai.document.DocumentMetadata.DISTANCE.value());
            if (d instanceof Number n) {
                return 1.0 - n.doubleValue();
            }
        }
        // 4. 无法获取
        return 0.0;
    }

    private List<org.springframework.ai.document.Document> searchFiltered(
            org.springframework.ai.vectorstore.SearchRequest.Builder builder, Map<String, Object> filter) {
        // 内置后端与计数、删除共用原生条件。Spring AI 2.0 的 Qdrant 等值转换不支持布尔值和小数。
        if (nativeStore instanceof NativeQdrantVectorStore qdrant) {
            var documents = qdrant.searchText(builder.build(), filter);
            return mapping == null ? documents : documents.stream().map(mapping::restoreDocId).toList();
        }
        if (nativeStore instanceof NativeChromaVectorStore chroma) {
            return chroma.searchText(builder.build(), filter);
        }
        var expression = filter.entrySet().stream()
                .map(entry -> new Filter.Expression(Filter.ExpressionType.EQ,
                        new Filter.Key(entry.getKey()), new Filter.Value(entry.getValue())))
                .reduce((left, right) -> new Filter.Expression(Filter.ExpressionType.AND, left, right))
                .orElseThrow();
        return vectorStore.similaritySearch(builder.filterExpression(expression).build());
    }
    
    /**
     * 获取异常的根本原因
     */
    private Throwable getRootCause(Throwable throwable) {
        Throwable cause = throwable;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }
}
