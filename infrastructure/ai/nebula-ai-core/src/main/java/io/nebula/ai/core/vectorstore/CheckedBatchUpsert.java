package io.nebula.ai.core.vectorstore;

import io.nebula.ai.core.model.Document;

import java.util.List;
import java.util.function.Consumer;

/** 支持整批预检的可选写入入口。仅对确认成功的业务 ID 逐个回调，失败时抛出异常。 */
public interface CheckedBatchUpsert {
    void upsertChecked(List<Document> documents, Consumer<String> onSuccess);
}
