package io.nebula.examples.agent.tool;

/** 故障注入只供确定性测试；生产入口使用 NONE。 */
public interface DocumentFaults {
    DocumentFaults NONE = new DocumentFaults() { };
    default void beforeTempWrite() { }
    default void afterRenameBeforeAppliedSave() { }
    default void beforeReadVerification() { }
    default void beforeProjection() { }
}
