package io.nebula.examples.agent.tool;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 示例用的内存文档库，代表应用自己的业务数据源。
 *
 * <p>刻意不连接任何外部服务：本示例的目标是演示 Agent 端口契约，而不是演示检索质量。
 * 真实应用把这里换成数据库、检索服务或 MCP 服务器时，只需要保持 {@link #find(String)} 的语义不变。</p>
 */
public final class DocumentLibrary {
    /** 一篇文档：{@code excerpt} 是可以给模型看的摘录，{@code fullText} 只允许进入应用侧制品。 */
    public record Document(String ref, String collection, String title, String excerpt, String fullText) { }

    private final Map<String, Document> documents = new LinkedHashMap<>();

    /** 默认样例库：两个集合，用于演示「授权集合内可读、集合外被范围拒绝」。 */
    public static DocumentLibrary sample() {
        var library = new DocumentLibrary();
        library.add(new Document("handbook/leave-policy", "handbook", "请假规定",
                "年假需提前三个工作日在系统中提交申请。",
                "年假需提前三个工作日在系统中提交申请。审批人为直属主管，主管缺席时由部门负责人代批。"));
        library.add(new Document("handbook/expense", "handbook", "报销规定",
                "差旅报销需在行程结束后十个工作日内提交。",
                "差旅报销需在行程结束后十个工作日内提交，超期需附书面说明。"));
        library.add(new Document("finance/salary-table", "finance", "薪酬表",
                "本文档不在演示任务的授权集合内。",
                "本文档不在演示任务的授权集合内，示例用它触发范围拒绝。"));
        return library;
    }

    public void add(Document document) { documents.put(document.ref(), document); }

    public Optional<Document> find(String ref) { return Optional.ofNullable(documents.get(ref)); }

    /** 库版本：写入来源追踪的 {@code sourceVersion}，让证据可以对齐到具体数据版本。 */
    public String version() { return "sample-1"; }
}
