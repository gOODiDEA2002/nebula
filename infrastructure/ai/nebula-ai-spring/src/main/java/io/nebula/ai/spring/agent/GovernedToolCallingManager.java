package io.nebula.ai.spring.agent;

import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import java.util.List;

/** SDK 只负责轮次协调；真实调用全部交给框架 ToolExecutor。 */
final class GovernedToolCallingManager implements ToolCallingManager {
    private final AgentRunSession run;
    GovernedToolCallingManager(AgentRunSession run) { this.run = run; }
    @Override public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return options.getToolCallbacks().stream().map(ToolCallback::getToolDefinition).toList();
    }
    @Override public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
        return ToolExecutionResult.builder().conversationHistory(run.tools(prompt, response)).returnDirect(false).build();
    }
}
