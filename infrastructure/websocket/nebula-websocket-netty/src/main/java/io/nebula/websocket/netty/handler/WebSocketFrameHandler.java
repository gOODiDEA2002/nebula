package io.nebula.websocket.netty.handler;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;
import io.nebula.websocket.core.handler.WebSocketEventHandler;
import io.nebula.websocket.core.handler.WebSocketMessageHandler;
import io.nebula.websocket.core.message.MessageType;
import io.nebula.websocket.core.message.WebSocketMessage;
import io.nebula.websocket.core.session.SessionRegistry;
import io.nebula.websocket.netty.session.NettyWebSocketSession;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.timeout.IdleStateEvent;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;

/**
 * WebSocket 帧处理器
 * <p>
 * 处理 WebSocket 消息帧，包括文本、二进制、Ping/Pong、关闭等。
 * </p>
 */
@Slf4j
public class WebSocketFrameHandler extends SimpleChannelInboundHandler<WebSocketFrame> {

    private final SessionRegistry sessionRegistry;
    private final ObjectMapper objectMapper;
    private final List<WebSocketEventHandler> eventHandlers;
    private final Map<String, WebSocketMessageHandler<?>> messageHandlers;

    public WebSocketFrameHandler(
            SessionRegistry sessionRegistry,
            ObjectMapper objectMapper,
            List<WebSocketEventHandler> eventHandlers,
            Map<String, WebSocketMessageHandler<?>> messageHandlers) {
        this.sessionRegistry = sessionRegistry;
        this.objectMapper = objectMapper;
        this.eventHandlers = eventHandlers != null ? eventHandlers : List.of();
        this.messageHandlers = messageHandlers != null ? messageHandlers : Map.of();
    }

    /**
     * Channel 属性键：会话对象
     */
    public static final String SESSION_ATTRIBUTE = "websocket.session";

    private static final JsonFactory FALLBACK_JSON_FACTORY = JsonFactory.builder().build();

    /**
     * MW-5: 会话注册从 channelActive(TCP 建连)移到 WebSocket 握手完成之后。
     * 此前任何 HTTP 请求(健康检查/端口扫描/404)都会注册幽灵会话且发出协议违规的
     * CONNECTED 帧; 空闲连接(IdleStateEvent)此前无人消费, 半死连接永不清理。
     */
    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof WebSocketHandshakeCompletedEvent) {
            registerSession(ctx);
        } else if (evt instanceof IdleStateEvent idleEvent) {
            NettyWebSocketSession session = getSession(ctx);
            log.info("连接空闲超时, 主动关闭: sessionId={}, state={}, remoteAddress={}",
                    session != null ? session.getId() : "N/A(未完成握手)",
                    idleEvent.state(), ctx.channel().remoteAddress());
            ctx.close();
        } else {
            super.userEventTriggered(ctx, evt);
        }
    }

    /**
     * 握手完成后注册会话并通知事件处理器
     */
    private void registerSession(ChannelHandlerContext ctx) {
        NettyWebSocketSession session = new NettyWebSocketSession(ctx.channel(), objectMapper);
        ctx.channel().attr(io.netty.util.AttributeKey.<NettyWebSocketSession>valueOf(SESSION_ATTRIBUTE)).set(session);
        sessionRegistry.register(session);

        log.info("WebSocket 连接建立: sessionId={}, remoteAddress={}", 
                session.getId(), session.getRemoteAddress());

        // 触发连接事件
        for (WebSocketEventHandler handler : eventHandlers) {
            try {
                handler.onOpen(session);
            } catch (Exception e) {
                log.error("连接事件处理失败: {}", e.getMessage(), e);
            }
        }

        // 发送连接成功消息
        session.send(WebSocketMessage.of(MessageType.CONNECTED, Map.of(
                "sessionId", session.getId(),
                "message", "连接成功"
        )));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        NettyWebSocketSession session = getSession(ctx);
        if (session != null) {
            sessionRegistry.unregister(session.getId());

            log.info("WebSocket 连接关闭: sessionId={}", session.getId());

            // 触发关闭事件
            for (WebSocketEventHandler handler : eventHandlers) {
                try {
                    handler.onClose(session, 1000, "Connection closed");
                } catch (Exception e) {
                    log.error("关闭事件处理失败: {}", e.getMessage(), e);
                }
            }
        }

        super.channelInactive(ctx);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) throws Exception {
        NettyWebSocketSession session = getSession(ctx);
        if (session == null) {
            log.warn("收到未知会话的消息");
            return;
        }

        session.updateLastActiveTime();

        if (frame instanceof TextWebSocketFrame) {
            handleTextFrame(session, (TextWebSocketFrame) frame);
        } else if (frame instanceof BinaryWebSocketFrame) {
            handleBinaryFrame(session, (BinaryWebSocketFrame) frame);
        } else if (frame instanceof PingWebSocketFrame ping) {
            handlePingFrame(ctx, session, ping);
        } else if (frame instanceof PongWebSocketFrame) {
            handlePongFrame(session);
        } else if (frame instanceof CloseWebSocketFrame) {
            handleCloseFrame(ctx, session, (CloseWebSocketFrame) frame);
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        NettyWebSocketSession session = getSession(ctx);
        if (session != null) {
            log.debug("WebSocket 可写状态变化: sessionId={}, writable={}",
                    session.getId(), session.isWritable());

            for (WebSocketEventHandler handler : eventHandlers) {
                try {
                    handler.onWritabilityChanged(session);
                } catch (Exception e) {
                    log.error("可写状态变化事件处理失败: {}", e.getMessage(), e);
                }
            }
        }

        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        NettyWebSocketSession session = getSession(ctx);
        if (session != null) {
            log.error("WebSocket 异常: sessionId={}, error={}", 
                    session.getId(), cause.getMessage(), cause);

            // 触发错误事件
            for (WebSocketEventHandler handler : eventHandlers) {
                try {
                    handler.onError(session, cause);
                } catch (Exception e) {
                    log.error("错误事件处理失败: {}", e.getMessage(), e);
                }
            }
        }
        ctx.close();
    }

    /**
     * 处理文本帧
     */
    private void handleTextFrame(NettyWebSocketSession session, TextWebSocketFrame frame) {
        String text = frame.text();
        log.debug("收到文本消息: sessionId={}, length={}", session.getId(), text.length());

        // 触发文本消息事件
        for (WebSocketEventHandler handler : eventHandlers) {
            try {
                handler.onTextMessage(session, text);
            } catch (Exception e) {
                log.error("文本消息事件处理失败: {}", e.getMessage(), e);
            }
        }

        // 当未注册任何 WebSocketMessageHandler 时，仅在可能是 heartbeat 消息时才执行 JSON 反序列化，
        // 避免仅使用 WebSocketEventHandler.onTextMessage 的应用在 Netty I/O 线程二次反序列化业务大帧。
        if (!shouldDeserializeForRouting(text)) {
            return;
        }

        // 尝试解析为 WebSocketMessage 并路由
        try {
            WebSocketMessage<?> message = objectMapper.readValue(text, WebSocketMessage.class);
            routeMessage(session, message);
        } catch (Exception e) {
            log.debug("消息不是标准 WebSocketMessage 格式，跳过路由");
        }
    }

    private boolean shouldDeserializeForRouting(String text) {
        if (!messageHandlers.isEmpty()) {
            return true;
        }
        return hasTopLevelHeartbeatType(text);
    }

    /**
     * 未注册 WebSocketMessageHandler 时，按 JSON 顶层 "type" 语义识别是否为 heartbeat 消息：
     * 无转义且不含字面量 "type"/"heartbeat" 的普通帧直接快速跳过；
     * 含转义或命中字面量子串时使用流式 JsonParser 检查顶层 "type" 并对嵌套结构 skipChildren，
     * 处理转义、嵌套同名字段与任意字段顺序，避免对非心跳帧执行整帧对象绑定。
     */
    private boolean hasTopLevelHeartbeatType(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        int start = 0;
        int length = text.length();
        while (start < length && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        if (start >= length || text.charAt(start) != '{') {
            return false;
        }
        if (text.indexOf('\\', start) < 0
                && (!text.contains("\"" + MessageType.HEARTBEAT + "\"") || !text.contains("\"type\""))) {
            return false;
        }

        try (JsonParser parser = openJsonParser(text)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return false;
            }
            boolean matchedHeartbeat = false;
            JsonToken token;
            while ((token = parser.nextToken()) != null && token != JsonToken.END_OBJECT) {
                if (token != JsonToken.PROPERTY_NAME) {
                    return false;
                }
                String fieldName = parser.currentName();
                JsonToken valueToken = parser.nextToken();
                if (valueToken == null) {
                    return false;
                }
                if ("type".equals(fieldName)) {
                    if (valueToken == JsonToken.VALUE_STRING) {
                        matchedHeartbeat = MessageType.HEARTBEAT.equals(parser.getString());
                    } else {
                        if (valueToken.isStructStart()) {
                            parser.skipChildren();
                        }
                        matchedHeartbeat = false;
                    }
                } else if (valueToken.isStructStart()) {
                    parser.skipChildren();
                }
            }
            return token == JsonToken.END_OBJECT && matchedHeartbeat;
        } catch (Exception e) {
            log.debug("流式识别顶层消息类型失败，跳过路由: {}", e.getMessage());
            return false;
        }
    }

    private JsonParser openJsonParser(String text) {
        if (objectMapper != null) {
            JsonParser parser = objectMapper.createParser(text);
            if (parser != null) {
                return parser;
            }
        }
        return FALLBACK_JSON_FACTORY.createParser(ObjectReadContext.empty(), text);
    }

    /**
     * 处理二进制帧
     */
    private void handleBinaryFrame(NettyWebSocketSession session, BinaryWebSocketFrame frame) {
        byte[] data = new byte[frame.content().readableBytes()];
        frame.content().readBytes(data);

        log.debug("收到二进制消息: sessionId={}, length={}", session.getId(), data.length);

        // 触发二进制消息事件
        for (WebSocketEventHandler handler : eventHandlers) {
            try {
                handler.onBinaryMessage(session, data);
            } catch (Exception e) {
                log.error("二进制消息事件处理失败: {}", e.getMessage(), e);
            }
        }
    }

    /**
     * 处理 Ping 帧
     */
    private void handlePingFrame(ChannelHandlerContext ctx, NettyWebSocketSession session, PingWebSocketFrame ping) {
        // 入站帧在回调结束时自动释放，Pong 持有载荷直到异步写出完成。
        ctx.writeAndFlush(new PongWebSocketFrame(ping.content().retain()));
        for (WebSocketEventHandler handler : eventHandlers) {
            try {
                handler.onPing(session);
            } catch (Exception e) {
                log.error("Ping 事件处理失败: {}", e.getMessage(), e);
            }
        }
    }

    /**
     * 处理 Pong 帧
     */
    private void handlePongFrame(NettyWebSocketSession session) {
        for (WebSocketEventHandler handler : eventHandlers) {
            try {
                handler.onPong(session);
            } catch (Exception e) {
                log.error("Pong 事件处理失败: {}", e.getMessage(), e);
            }
        }
    }

    /**
     * 处理关闭帧
     */
    private void handleCloseFrame(ChannelHandlerContext ctx, NettyWebSocketSession session, 
                                   CloseWebSocketFrame frame) {
        int code = frame.statusCode();
        String reason = frame.reasonText();
        log.info("收到关闭帧: sessionId={}, code={}, reason={}", session.getId(), code, reason);
        ctx.close();
    }

    /**
     * 路由消息到对应的处理器
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void routeMessage(NettyWebSocketSession session, WebSocketMessage<?> message) {
        String type = message.getType();
        if (type == null) {
            log.debug("消息类型为空，跳过路由");
            return;
        }

        // 处理心跳消息
        if (MessageType.HEARTBEAT.equals(type)) {
            session.send(WebSocketMessage.heartbeat());
            return;
        }

        // 查找消息处理器
        WebSocketMessageHandler handler = messageHandlers.get(type);
        if (handler != null) {
            try {
                handler.handle(session, message);
            } catch (Exception e) {
                log.error("消息处理失败: type={}, error={}", type, e.getMessage(), e);
                session.send(WebSocketMessage.error("HANDLER_ERROR", e.getMessage()));
            }
        } else {
            log.debug("未找到消息处理器: type={}", type);
        }
    }

    /**
     * 获取会话对象
     */
    private NettyWebSocketSession getSession(ChannelHandlerContext ctx) {
        return ctx.channel().attr(
                io.netty.util.AttributeKey.<NettyWebSocketSession>valueOf(SESSION_ATTRIBUTE)
        ).get();
    }
}

