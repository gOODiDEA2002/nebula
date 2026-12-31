package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.embedding.EmbeddingService;
import io.nebula.ai.core.exception.VectorStoreException;
import io.nebula.ai.core.model.Document;
import io.nebula.ai.core.model.SearchRequest;
import io.nebula.ai.core.model.SearchResult;
import io.nebula.ai.core.vectorstore.VectorStoreService;
import io.nebula.ai.spring.config.VectorStoreProperties;

import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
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
public class SpringAIVectorStoreService implements VectorStoreService {

    private static final Logger log = LoggerFactory.getLogger(SpringAIVectorStoreService.class);

    private static final int READ_BATCH_SIZE = 128;

    private final VectorStore vectorStore;
    private final EmbeddingService embeddingService;
    private final VectorStoreProperties properties;
    private final NativeVectorStore nativeStore;
    private final QdrantIdMappingVectorStore mapping;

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
    public int addAll(List<Document> documents) {
        try {
            log.debug("批量添加文档到向量存储: {} 条", documents.size());

            List<org.springframework.ai.document.Document> springDocuments = documents.stream()
                    .map(this::convertToSpringDocument)
                    .collect(Collectors.toList());

            // 检查是否启用批处理
            if (!properties.isBatchingEnabled() || documents.size() <= properties.getBatchSize()) {
                // 不启用批处理或文档数量小于批大小，直接添加
                addWithRetry(springDocuments);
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
                addWithRetry(batch);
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
    private void addWithRetry(List<org.springframework.ai.document.Document> documents) throws VectorStoreException {
        if (!properties.isRetryEnabled()) {
            // 不启用重试，直接添加
            log.debug("重试未启用，直接添加 {} 个文档", documents.size());
            vectorStore.add(documents);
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
                vectorStore.add(documents);
                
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
        Map<String, String> requested = new LinkedHashMap<>();
        for (String id : ids) {
            requireId(id);
            String nativeId = mapping == null ? backend.nativeId(id) : mapping.toPointId(id);
            String previous = requested.putIfAbsent(nativeId, id);
            if (previous != null && !previous.equals(id)) {
                throw new VectorStoreException("多个业务 ID 指向同一向量主键: " + nativeId);
            }
        }

        List<String> keys = new ArrayList<>(requested.keySet());
        Map<String, Document> found = new HashMap<>();
        try {
            for (int i = 0; i < keys.size(); i += READ_BATCH_SIZE) {
                var batch = keys.subList(i, Math.min(i + READ_BATCH_SIZE, keys.size()));
                var pending = new HashSet<>(batch);
                for (var row : backend.read(batch)) {
                    String id = requested.get(row.id());
                    if (!pending.remove(row.id())) {
                        throw new VectorStoreException("向量库返回了未请求或重复的主键: " + row.id());
                    }
                    verifyId(row, "nebula_id", id);
                    if (mapping != null) {
                        verifyId(row, mapping.getOriginalDocIdField(), id);
                    }
                    found.put(id, Document.builder().id(id).content(row.content()).metadata(row.metadata()).build());
                }
            }
        } catch (VectorStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new VectorStoreException("按主键读取向量文档失败: " + getCollectionName(), e);
        }
        return ids.stream().map(found::get).filter(Objects::nonNull).collect(Collectors.toList());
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
        Map<String, Object> snapshot = filter == null ? Map.of() : new LinkedHashMap<>(filter);
        if (snapshot.isEmpty()) {
            throw new IllegalArgumentException("向量删除条件不能为空");
        }
        snapshot.forEach((key, value) -> {
            if (key == null || key.isBlank() || key.startsWith("$") || !isScalar(value)) {
                throw new IllegalArgumentException("不支持的向量删除条件: " + key);
            }
        });
        try {
            return requireNativeStore().select(snapshot).deleteAndVerify();
        } catch (IllegalArgumentException | VectorStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new VectorStoreException("无法确认向量删除目标或匹配数量: " + e.getMessage(), e);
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
        try {
            // 两个内置后端都按主键覆写，向量生成失败时旧文档保持不变。
            vectorStore.add(List.of(expected));
            return true;
        } catch (RuntimeException e) {
            if (getRootCause(e) instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                throw new VectorStoreException("向量文档更新被中断，结果未知: " + document.getId(), e);
            }
            if (!unknownWriteResult(e)) {
                throw new VectorStoreException("更新向量文档失败: " + document.getId(), e);
            }
            try {
                Document actual = get(document.getId());
                if (actual != null && document.getContent().equals(actual.getContent())
                        && expected.getMetadata().entrySet().stream().allMatch(entry ->
                                sameValue(entry.getValue(), actual.getMetadata().get(entry.getKey())))) {
                    return true;
                }
            } catch (RuntimeException readFailure) {
                if (readFailure != e) {
                    e.addSuppressed(readFailure);
                }
            }
            throw new VectorStoreException("向量文档更新结果未知: " + document.getId(), e);
        }
    }

    private static boolean sameValue(Object expected, Object actual) {
        // Qdrant 返回的整型为 Long，写入端 Integer 与其表达同一个数值。
        if (expected instanceof Integer number && actual instanceof Long stored) {
            return number.longValue() == stored;
        }
        return Objects.equals(expected, actual);
    }

    private static boolean unknownWriteResult(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException || cause instanceof TimeoutException
                    || cause instanceof org.springframework.web.client.HttpServerErrorException) {
                return true;
            }
            if (cause instanceof io.grpc.StatusRuntimeException rpc) {
                return switch (rpc.getStatus().getCode()) {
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

            // 添加过滤条件
            if (request.hasFilter()) {
                String filterExpression = buildFilterExpression(request.getFilter());
                springRequestBuilder.filterExpression(filterExpression);
            }

            org.springframework.ai.vectorstore.SearchRequest springRequest = springRequestBuilder.build();
            List<org.springframework.ai.document.Document> results = vectorStore.similaritySearch(springRequest);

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
        try {
            log.debug("执行向量搜索: dimension={}, topK={}", vector.size(), topK);

            // Spring AI VectorStore 主要支持文本搜索
            // 向量搜索需要使用更低级的API或者先将向量转换为查询
            throw new VectorStoreException("Spring AI VectorStore 暂不支持直接向量搜索");

        } catch (Exception e) {
            log.error("向量搜索失败: {}", e.getMessage(), e);
            throw new VectorStoreException("向量搜索失败: " + e.getMessage(), e);
        }
    }

    @Override
    public SearchResult searchByVector(List<Double> vector, int topK, Map<String, Object> filter) {
        return searchByVector(vector, topK);
    }

    @Override
    public boolean exists(String id) {
        return get(id) != null;
    }

    @Override
    public long count() {
        throw new UnsupportedOperationException("Spring AI VectorStore does not support count operation");
    }

    @Override
    public long count(Map<String, Object> filter) {
        throw new UnsupportedOperationException("Spring AI VectorStore does not support count with filter");
    }

    @Override
    public boolean clear() {
        try {
            log.warn("清空向量存储 - 这是一个危险操作");
            // Spring AI VectorStore 没有直接的清空方法
            // 需要根据具体实现来处理
            throw new VectorStoreException("Spring AI VectorStore 暂不支持清空操作");

        } catch (Exception e) {
            log.error("清空向量存储失败: {}", e.getMessage(), e);
            throw new VectorStoreException("清空向量存储失败: " + e.getMessage(), e);
        }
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
        // Spring AI VectorStore 通常在首次使用时自动创建
        log.info("Spring AI VectorStore 将在首次使用时自动创建集合");
        return true;
    }

    @Override
    public boolean deleteCollection() {
        log.warn("Spring AI VectorStore 暂不支持删除集合操作");
        return false;
    }

    @Override
    public boolean collectionExists() {
        return isAvailable(); // 简化实现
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
                .id(springDocument.getId())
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

    /**
     * 构建过滤表达式
     */
    private String buildFilterExpression(Map<String, Object> filter) {
        return filter.entrySet().stream()
                .map(entry -> {
                    String value = String.valueOf(entry.getValue()).replace("'", "\\'");
                    return entry.getKey() + " == '" + value + "'";
                })
                .collect(Collectors.joining(" AND "));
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
