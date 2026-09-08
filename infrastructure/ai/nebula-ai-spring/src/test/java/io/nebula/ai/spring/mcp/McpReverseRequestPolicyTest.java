package io.nebula.ai.spring.mcp;

import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 反向请求拒绝与能力声明直接对照 SDK 常量，不依赖网络传输。 */
class McpReverseRequestPolicyTest {

    @Test void clientDeclaresNoReverseCapabilities() {
        McpSchema.ClientCapabilities capabilities = McpReverseRequestPolicy.clientCapabilities();
        assertThat(capabilities.roots()).isNull();
        assertThat(capabilities.sampling()).isNull();
        assertThat(capabilities.elicitation()).isNull();
        assertThat(capabilities.experimental()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sampling/createMessage", "elicitation/create", "roots/list"})
    void everyReverseRequestIsRejectedWithoutEchoingParameters(String method) {
        assertThat(McpReverseRequestPolicy.isReverseRequest(method)).isTrue();
        var request = new McpSchema.JSONRPCRequest(McpSchema.JSONRPC_VERSION, method, 7,
                Map.of("messages", "secret-prompt", "token", "secret-token"));
        McpSchema.JSONRPCResponse response = McpReverseRequestPolicy.reject(request);
        assertThat(response.jsonrpc()).isEqualTo(McpSchema.JSONRPC_VERSION);
        assertThat(response.id()).isEqualTo(7);
        assertThat(response.result()).isNull();
        assertThat(response.error().code()).isEqualTo(McpSchema.ErrorCodes.METHOD_NOT_FOUND);
        assertThat(response.error().message()).isEqualTo(McpReverseRequestPolicy.REJECTION_CODE);
        assertThat(response.error().data()).isNull();
        assertThat(response.toString()).doesNotContain("secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ping", "tools/call", "tools/list", "resources/read", "notifications/message"})
    void forwardAndKeepAliveMethodsAreNotReverseRequests(String method) {
        assertThat(McpReverseRequestPolicy.isReverseRequest(method)).isFalse();
        assertThat(McpReverseRequestPolicy.isReverseRequest(null)).isFalse();
    }

    @Test void reverseMethodSetMatchesTheSdkConstants() {
        assertThat(McpReverseRequestPolicy.REVERSE_REQUEST_METHODS).containsExactlyInAnyOrder(
                McpSchema.METHOD_SAMPLING_CREATE_MESSAGE, McpSchema.METHOD_ELICITATION_CREATE, McpSchema.METHOD_ROOTS_LIST);
    }
}
