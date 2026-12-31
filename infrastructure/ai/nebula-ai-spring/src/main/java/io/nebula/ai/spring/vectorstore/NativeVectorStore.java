package io.nebula.ai.spring.vectorstore;

import io.nebula.ai.core.exception.VectorStoreException;

import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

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

    FilteredTarget select(Map<String, Object> filter);

    /** 在匹配集停写期间执行。计数、删除和核对必须指向同一个物理目标。 */
    record FilteredTarget(LongSupplier count, Runnable delete, Runnable checkTarget) {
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
