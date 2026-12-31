package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.exception.VectorStoreException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 只有同时掌握写入客户端、目标集合和文档格式的适配器才能提供精确操作。
 * Spring AI 的通用 VectorStore 接口不暴露这些信息。
 */
interface NativeVectorStore {

    String collection();

    default String nativeId(String id) {
        return id;
    }

    record Row(String id, String content, Map<String, Object> metadata) {
    }

    List<Row> read(List<String> ids);

    record Hit(Row row, double score) {
    }

    List<Hit> search(float[] vector, int topK, Map<String, Object> filter);

    FilteredTarget select(Map<String, Object> filter);

    boolean collectionExists();

    void createCollection(int dimension, String reservedAlias);

    ClearTarget<?> clearTarget(String reservedAlias);

    int PAGE_SIZE = 512;

    /** 仅操作已停写的专用集合。始终从剩余记录的第一页读取原生主键。 */
    record ClearTarget<T>(Runnable checkTarget, LongSupplier count, Supplier<List<T>> firstPage,
                          Consumer<List<T>> delete) {
        void clearAndVerify() {
            long confirmed = 0;
            int pending = 0;
            try {
                checkTarget.run();
                long remaining = count.getAsLong();
                checkTarget.run();
                if (remaining < 0) {
                    throw new IllegalStateException("集合数量超出范围");
                }
                while (remaining > 0) {
                    var ids = firstPage.get();
                    if (ids.isEmpty() || ids.size() > Math.min(PAGE_SIZE, remaining)
                            || new HashSet<>(ids).size() != ids.size()) {
                        throw new IllegalStateException("清空分页返回的主键异常");
                    }
                    checkTarget.run();
                    pending = ids.size();
                    delete.accept(ids);
                    long after = count.getAsLong();
                    checkTarget.run();
                    if (after != remaining - pending) {
                        throw new IllegalStateException("清空数量不符，批次前 " + remaining + "，批次后 " + after);
                    }
                    confirmed += pending;
                    pending = 0;
                    remaining = after;
                }
            } catch (RuntimeException e) {
                throw new VectorStoreException("清空中止，已确认删除 " + confirmed + "，未确认批次 "
                        + pending + " 条: " + e.getMessage(), e);
            }
        }
    }

    /** 在匹配集停写期间执行。计数、删除和核对必须指向同一个物理目标。 */
    record FilteredTarget(LongSupplier count, Runnable delete, Runnable checkTarget) {
        long countAndVerify() {
            long result = count.getAsLong();
            checkTarget.run();
            if (result < 0) {
                throw new VectorStoreException("计数超出范围: " + result);
            }
            return result;
        }

        int deleteAndVerify() {
            long before = count.getAsLong();
            if (before < 0 || before > Integer.MAX_VALUE) {
                throw new VectorStoreException("条件删除数量超出范围，未执行删除: " + before);
            }
            checkTarget.run();
            if (before == 0) {
                return 0;
            }
            try {
                delete.run();
                long remaining = count.getAsLong();
                checkTarget.run();
                if (remaining != 0) {
                    throw new VectorStoreException("条件删除未完成，删除前匹配 " + before + "，剩余 " + remaining);
                }
            } catch (VectorStoreException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new VectorStoreException("条件删除未确认，删除前匹配 " + before + ": " + e.getMessage(), e);
            }
            return (int) before;
        }
    }
}
