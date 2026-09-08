package io.nebula.ai.spring.agent;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

/** 治理位于 SDK 的同一个循环内，不另外包装 while/retry。 */
final class GovernedToolCallingAdvisor extends ToolCallingAdvisor {
    private final AgentRunSession run;

    private GovernedToolCallingAdvisor(AgentRunSession run) {
        super(new GovernedToolCallingManager(run), response -> run.again(), DEFAULT_ORDER, true);
        this.run = run;
    }

    @Override protected ChatClientRequest doBeforeCall(ChatClientRequest request, CallAdvisorChain chain) {
        return request.mutate().prompt(run.before()).build();
    }

    @Override protected ChatClientResponse doAfterCall(ChatClientResponse response, CallAdvisorChain chain) {
        run.after(response.chatResponse());
        return response;
    }

    @Override protected ChatClientResponse doFinalizeLoop(ChatClientResponse response, CallAdvisorChain chain) {
        if (!SpringAiAgentRuntime.terminal(run.confirmed())) throw new IllegalStateException("UNCOMMITTED_TERMINAL");
        return response;
    }

    static final class Builder extends ToolCallingAdvisor.Builder<Builder> {
        private final AgentRunSession run;
        Builder(AgentRunSession run) { this.run = run; }
        @Override protected ToolCallingAdvisor.Builder<?> newCopy() { return new Builder(run); }
        @Override public ToolCallingAdvisor build() { return new GovernedToolCallingAdvisor(run); }
    }
}
