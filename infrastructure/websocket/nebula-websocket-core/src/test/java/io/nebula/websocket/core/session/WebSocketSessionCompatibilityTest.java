package io.nebula.websocket.core.session;

import io.nebula.websocket.core.handler.WebSocketEventHandler;
import io.nebula.websocket.core.message.WebSocketMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * WebSocket 核心接口向后兼容默认方法测试
 */
class WebSocketSessionCompatibilityTest {

    @Test
    @DisplayName("WebSocketSession.isWritable 默认实现跟随 isOpen 状态")
    void defaultIsWritableFollowsIsOpenState() {
        AtomicBoolean open = new AtomicBoolean(true);
        WebSocketSession legacySession = new LegacySessionStub(open);

        assertThat(legacySession.isWritable()).isTrue();

        open.set(false);
        assertThat(legacySession.isWritable()).isFalse();
    }

    @Test
    @DisplayName("WebSocketEventHandler.onWritabilityChanged 默认空实现可安全调用")
    void defaultOnWritabilityChangedIsSafeNoop() {
        WebSocketEventHandler handler = new WebSocketEventHandler() {};
        WebSocketSession session = new LegacySessionStub(new AtomicBoolean(true));

        assertThatCode(() -> handler.onWritabilityChanged(session)).doesNotThrowAnyException();
    }

    private record LegacySessionStub(AtomicBoolean open) implements WebSocketSession {
        @Override
        public String getId() {
            return "legacy-1";
        }

        @Override
        public String getUserId() {
            return null;
        }

        @Override
        public void setUserId(String userId) {
        }

        @Override
        public <T> T getAttribute(String key) {
            return null;
        }

        @Override
        public void setAttribute(String key, Object value) {
        }

        @Override
        public void removeAttribute(String key) {
        }

        @Override
        public Map<String, Object> getAttributes() {
            return Map.of();
        }

        @Override
        public boolean isOpen() {
            return open.get();
        }

        @Override
        public void sendText(String text) {
        }

        @Override
        public void sendBinary(byte[] data) {
        }

        @Override
        public <T> void send(WebSocketMessage<T> message) {
        }

        @Override
        public <T> CompletableFuture<Void> sendAsync(WebSocketMessage<T> message) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void close() {
            open.set(false);
        }

        @Override
        public void close(int code, String reason) {
            open.set(false);
        }

        @Override
        public String getRemoteAddress() {
            return "127.0.0.1:12345";
        }

        @Override
        public LocalDateTime getConnectTime() {
            return LocalDateTime.now();
        }

        @Override
        public LocalDateTime getLastActiveTime() {
            return LocalDateTime.now();
        }

        @Override
        public void updateLastActiveTime() {
        }

        @Override
        public <T> T getNativeSession() {
            return null;
        }
    }
}
