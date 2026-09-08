package io.nebula.verification;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** B 的首道二进制兼容门禁；失败后不把后续语义门禁记为通过。 */
class AlibabaCompatibilityProbeTest {
    @Test
    void publishedAgentCanRunAgainstLockedSpringAi2() throws Exception {
        ChatModel model = prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("accepted"))));
        ReactAgent agent = ReactAgent.builder().name("compatibility_probe").model(model).build();
        assertThat(agent.call("question").getText()).isEqualTo("accepted");
    }
}
