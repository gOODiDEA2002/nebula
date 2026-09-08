package io.nebula.ai.agent.tool;

import static io.nebula.ai.agent.internal.ProtocolValues.id;

public record ToolDecision(boolean allowed, String reasonCode) {
    public ToolDecision { id(reasonCode); }
    public static ToolDecision allow() { return new ToolDecision(true, "ALLOWED"); }
    public static ToolDecision deny(String code) { return new ToolDecision(false, code); }
}
