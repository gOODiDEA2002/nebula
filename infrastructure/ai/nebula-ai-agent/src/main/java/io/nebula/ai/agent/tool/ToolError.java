package io.nebula.ai.agent.tool;



import static io.nebula.ai.agent.internal.ProtocolValues.*;
import static io.nebula.ai.agent.internal.ExecutionValues.*;

public record ToolError(String code, boolean retryable) { public ToolError { id(code); } }
