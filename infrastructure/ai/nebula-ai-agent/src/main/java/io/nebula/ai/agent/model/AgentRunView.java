package io.nebula.ai.agent.model;

import java.util.Map;
import java.util.Objects;

/** 策略和工具许可看到的已接受快照，不暴露运行时的可变状态。 */
public record AgentRunView(AgentRunSnapshot snapshot) {
    public AgentRunView { Objects.requireNonNull(snapshot); }
    public String runId() { return snapshot.runId(); }
    public String phase() { return snapshot.phase(); }
    public Map<String, Object> input() { return snapshot.request().input(); }
    public Map<String, Object> state() { return snapshot.state(); }
}
