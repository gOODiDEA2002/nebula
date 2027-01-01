package io.nebula.websocket.netty.handler;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.nebula.websocket.core.handler.WebSocketEventHandler;
import io.nebula.websocket.core.handler.WebSocketMessageHandler;
import io.nebula.websocket.core.message.MessageType;
import io.nebula.websocket.core.message.WebSocketMessage;
import io.nebula.websocket.core.session.DefaultSessionRegistry;
import io.nebula.websocket.core.session.SessionRegistry;
import io.nebula.websocket.core.session.WebSocketSession;
import io.nebula.websocket.netty.config.NettyWebSocketProperties;
import io.nebula.websocket.netty.server.NettyWebSocketServer;
import io.nebula.websocket.netty.session.NettyWebSocketSession;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocket13FrameDecoder;
import io.netty.handler.codec.http.websocketx.WebSocket13FrameEncoder;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ResourceLeakDetector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Netty WebSocket 握手、分片帧聚合、空消息处理器反序列化跳过与写水位背压测试
 */
class WebSocketFrameHandlerTest {

    private static ResourceLeakDetector.Level previousLeakLevel;

    private SessionRegistry sessionRegistry;
    private ObjectMapper objectMapper;
    private EmbeddedChannel channel;

    @BeforeAll
    static void enableParanoidLeakDetection() {
        previousLeakLevel = ResourceLeakDetector.getLevel();
        ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
    }

    @AfterAll
    static void restoreLeakDetection() {
        if (previousLeakLevel != null) {
            ResourceLeakDetector.setLevel(previousLeakLevel);
        }
    }

    @BeforeEach
    void setUp() {
        sessionRegistry = mock(SessionRegistry.class);
        objectMapper = JsonMapper.builder().build();
        channel = buildServerEmbeddedChannel(new NettyWebSocketProperties(), sessionRegistry, objectMapper, List.of(), Map.of());
    }

    @AfterEach
    void tearDown() {
        if (channel != null) {
            drainOutbound(channel);
            channel.finishAndReleaseAll();
        }
    }

    @Test
    @DisplayName("Pong 原样回送 Ping 可读载荷，发送完成后释放缓冲区")
    void pongEchoesPingPayload() {
        channel.finishAndReleaseAll();
        var listener = mock(WebSocketEventHandler.class);
        channel = new EmbeddedChannel(new WebSocketFrameHandler(
                sessionRegistry, objectMapper, List.of(listener), Map.of()));
        channel.pipeline().fireUserEventTriggered(new WebSocketHandshakeCompletedEvent("/ws"));
        drainOutbound(channel);

        for (int length : new int[]{0, 4, 125}) {
            byte[] bytes = new byte[length];
            for (int i = 0; i < length; i++) {
                bytes[i] = (byte) (0xff - i * 85);
            }
            ByteBuf payload = Unpooled.buffer(length + 1).writeByte(1).writeBytes(bytes);
            payload.skipBytes(1);
            channel.writeInbound(new PingWebSocketFrame(payload));
            PongWebSocketFrame pong = channel.readOutbound();
            try {
                byte[] received = new byte[pong.content().readableBytes()];
                pong.content().readBytes(received);
                assertThat(received).containsExactly(bytes);
            } finally {
                pong.release();
            }
            assertThat(payload.refCnt()).isZero();
        }
        verify(listener, times(3)).onPing(any(WebSocketSession.class));
    }

    @Test
    @DisplayName("TCP 建连本身不再注册会话(修复幽灵会话)")
    void tcpConnectDoesNotRegisterSession() {
        assertThat(channel.isActive()).isTrue();
        verify(sessionRegistry, never()).register(any());
    }

    @Test
    @DisplayName("普通 HTTP 请求(健康检查)不注册会话")
    void plainHttpRequestDoesNotRegisterSession() {
        channel.writeInbound(httpBytes(
                "GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n"));

        verify(sessionRegistry, never()).register(any());
        Object response = channel.readOutbound();
        assertThat(response).isNotNull();
        ReferenceCountUtil.release(response);
    }

    @Test
    @DisplayName("WebSocket 握手完成后才注册会话并发送 CONNECTED 帧")
    void handshakeRegistersSessionAndSendsConnected() {
        performHandshake(channel);

        verify(sessionRegistry).register(any(WebSocketSession.class));

        ByteBuf first = channel.readOutbound();
        String response = first.toString(StandardCharsets.US_ASCII);
        first.release();
        assertThat(response).contains("101 Switching Protocols");

        Object connectedFrame = channel.readOutbound();
        assertThat(connectedFrame).as("CONNECTED 帧应在握手响应之后发出").isNotNull();
        ReferenceCountUtil.release(connectedFrame);
    }

    @Test
    @DisplayName("空闲事件触发连接关闭(半死连接清理)")
    void idleStateEventClosesConnection() {
        assertThat(channel.isOpen()).isTrue();

        channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);

        assertThat(channel.isOpen()).isFalse();
    }

    @Test
    @DisplayName("多片 TextWebSocketFrame + ContinuationWebSocketFrame 聚合为单条完整 UTF-8 文本消息")
    void fragmentedTextFramesAreAggregatedIntoSingleMessage() {
        channel.finishAndReleaseAll();

        List<String> receivedMessages = new ArrayList<>();
        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onTextMessage(WebSocketSession session, String text) {
                receivedMessages.add(text);
            }
        };

        NettyWebSocketProperties properties = new NettyWebSocketProperties();
        properties.setMaxFramePayloadLength(65536);
        channel = buildServerEmbeddedChannel(properties, new DefaultSessionRegistry(), objectMapper, List.of(eventHandler), Map.of());
        completeHandshakeAndDrain(channel);

        // 构造约 18 KB 的满盘 JSON 文本，并故意把多字节中文 UTF-8 字符拆在两个分片边界上
        String boardFiller = "0,".repeat(9000);
        String fullJson = "{\"type\":\"Snapshot\",\"payload\":{\"note\":\"五子棋满盘分片测试\",\"board\":["
                + boardFiller + "1]}}";
        byte[] utf8Bytes = fullJson.getBytes(StandardCharsets.UTF_8);
        assertThat(utf8Bytes.length).isGreaterThan(18_000);

        // 找到多字节中文字符中间位置作为第一切分点，验证跨片 UTF-8 聚合不乱码
        int chineseOffset = fullJson.indexOf("五子棋");
        int split1 = fullJson.substring(0, chineseOffset).getBytes(StandardCharsets.UTF_8).length + 1;
        int split2 = split1 + 8192;

        ByteBuf part1 = Unpooled.wrappedBuffer(Arrays.copyOfRange(utf8Bytes, 0, split1));
        ByteBuf part2 = Unpooled.wrappedBuffer(Arrays.copyOfRange(utf8Bytes, split1, split2));
        ByteBuf part3 = Unpooled.wrappedBuffer(Arrays.copyOfRange(utf8Bytes, split2, utf8Bytes.length));

        ByteBuf wire1 = encodeClientFrame(new TextWebSocketFrame(false, 0, part1));
        ByteBuf wire2 = encodeClientFrame(new ContinuationWebSocketFrame(false, 0, part2));
        ByteBuf wire3 = encodeClientFrame(new ContinuationWebSocketFrame(true, 0, part3));

        channel.writeInbound(wire1);
        assertThat(receivedMessages).isEmpty();
        channel.writeInbound(wire2);
        assertThat(receivedMessages).isEmpty();
        channel.writeInbound(wire3);

        assertThat(receivedMessages).hasSize(1);
        assertThat(receivedMessages.get(0)).isEqualTo(fullJson);
        assertThat(part1.refCnt()).isZero();
        assertThat(part2.refCnt()).isZero();
        assertThat(part3.refCnt()).isZero();
        assertThat(wire1.refCnt()).isZero();
        assertThat(wire2.refCnt()).isZero();
        assertThat(wire3.refCnt()).isZero();
    }

    @Test
    @DisplayName("多片聚合总长度超过 maxFramePayloadLength 时触发异常并安全关闭连接且不泄漏 ByteBuf")
    void oversizedFragmentedFramesCloseChannelWithoutByteBufLeak() {
        channel.finishAndReleaseAll();

        List<String> receivedMessages = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        AtomicReference<WebSocketSession> closedSession = new AtomicReference<>();

        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onTextMessage(WebSocketSession session, String text) {
                receivedMessages.add(text);
            }

            @Override
            public void onError(WebSocketSession session, Throwable throwable) {
                errors.add(throwable);
            }

            @Override
            public void onClose(WebSocketSession session, int code, String reason) {
                closedSession.set(session);
            }
        };

        NettyWebSocketProperties properties = new NettyWebSocketProperties();
        properties.setMaxFramePayloadLength(256);
        DefaultSessionRegistry registry = new DefaultSessionRegistry();
        channel = buildServerEmbeddedChannel(properties, registry, objectMapper, List.of(eventHandler), Map.of());
        completeHandshakeAndDrain(channel);
        assertThat(registry.getSessionCount()).isEqualTo(1);

        ByteBuf part1 = Unpooled.copiedBuffer("a".repeat(180), StandardCharsets.UTF_8);
        ByteBuf part2 = Unpooled.copiedBuffer("b".repeat(180), StandardCharsets.UTF_8);
        ByteBuf wire1 = encodeClientFrame(new TextWebSocketFrame(false, 0, part1));
        ByteBuf wire2 = encodeClientFrame(new ContinuationWebSocketFrame(true, 0, part2));

        channel.writeInbound(wire1);
        assertThat(channel.isOpen()).isTrue();

        channel.writeInbound(wire2);

        assertThat(receivedMessages).isEmpty();
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).isInstanceOf(TooLongFrameException.class);
        assertThat(channel.isOpen()).isFalse();
        assertThat(closedSession.get()).isNotNull();
        assertThat(registry.getSessionCount()).isZero();
        assertThat(part1.refCnt()).isZero();
        assertThat(part2.refCnt()).isZero();
        assertThat(wire1.refCnt()).isZero();
        assertThat(wire2.refCnt()).isZero();
    }

    @Test
    @DisplayName("单帧超过握手器配置的 maxFramePayloadLength 时触发解码异常并安全关闭连接")
    void oversizedSingleFrameAlignedWithHandshakerClosesChannelWithoutLeak() {
        channel.finishAndReleaseAll();

        List<String> receivedMessages = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();

        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onTextMessage(WebSocketSession session, String text) {
                receivedMessages.add(text);
            }

            @Override
            public void onError(WebSocketSession session, Throwable throwable) {
                errors.add(throwable);
            }
        };

        NettyWebSocketProperties properties = new NettyWebSocketProperties();
        properties.setMaxFramePayloadLength(128);
        DefaultSessionRegistry registry = new DefaultSessionRegistry();
        channel = buildServerEmbeddedChannel(properties, registry, objectMapper, List.of(eventHandler), Map.of());
        completeHandshakeAndDrain(channel);

        ByteBuf oversizedPayload = Unpooled.copiedBuffer("x".repeat(200), StandardCharsets.UTF_8);
        ByteBuf wire = encodeClientFrame(new TextWebSocketFrame(true, 0, oversizedPayload));

        channel.writeInbound(wire);

        assertThat(receivedMessages).isEmpty();
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).isInstanceOfAny(CorruptedFrameException.class, TooLongFrameException.class);
        assertThat(channel.isOpen()).isFalse();
        assertThat(registry.getSessionCount()).isZero();
        assertThat(oversizedPayload.refCnt()).isZero();
        assertThat(wire.refCnt()).isZero();
    }

    @Test
    @DisplayName("空 messageHandlers 时标准、Unicode 转义及后置字段顺序的顶层 heartbeat 帧均自动回复 pong")
    void heartbeatVariantsReplyPongWhenMessageHandlersEmpty() throws Exception {
        channel.finishAndReleaseAll();

        List<String> receivedTexts = new ArrayList<>();
        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onTextMessage(WebSocketSession session, String text) {
                receivedTexts.add(text);
            }
        };

        channel = buildServerEmbeddedChannel(
                new NettyWebSocketProperties(),
                new DefaultSessionRegistry(),
                objectMapper,
                List.of(eventHandler),
                Map.of());
        completeHandshakeAndDrain(channel);

        List<String> heartbeatFrames = List.of(
                "{\"type\":\"heartbeat\",\"payload\":\"ping\"}",
                "{\"type\":\"heart\\u0062eat\",\"payload\":\"ping\"}",
                "{\"\\u0074ype\":\"heart\\u0062eat\",\"payload\":\"ping\"}",
                "{\"id\":\"hb-ordered\",\"payload\":{\"nested\":{\"type\":\"GameEvent\"},\"items\":[1,2,3]},\"type\":\"heartbeat\"}"
        );

        for (String heartbeatJson : heartbeatFrames) {
            channel.writeInbound(encodeClientFrame(new TextWebSocketFrame(heartbeatJson)));
            String replyText = decodeSingleServerTextFrame(channel);
            WebSocketMessage<?> reply = objectMapper.readValue(replyText, WebSocketMessage.class);
            assertThat(reply.getType()).isEqualTo(MessageType.HEARTBEAT);
            assertThat(reply.getPayload()).isEqualTo("pong");
        }

        assertThat(receivedTexts).containsExactlyElementsOf(heartbeatFrames);
    }

    @Test
    @DisplayName("空 messageHandlers 时业务帧（含 payload 字面量/嵌套 heartbeat、前置复杂负载、普通及带转义大帧）均不触发二次 readValue")
    void emptyMessageHandlersSkipsSecondaryJsonDeserializationForBusinessAndNestedFrames() {
        channel.finishAndReleaseAll();

        ObjectMapper spyMapper = spy(JsonMapper.builder().build());
        List<String> receivedTexts = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();

        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onTextMessage(WebSocketSession session, String text) {
                receivedTexts.add(text);
            }

            @Override
            public void onError(WebSocketSession session, Throwable throwable) {
                errors.add(throwable);
            }
        };

        channel = buildServerEmbeddedChannel(
                new NettyWebSocketProperties(),
                new DefaultSessionRegistry(),
                spyMapper,
                List.of(eventHandler),
                Map.of());
        completeHandshakeAndDrain(channel);

        // 1. 普通 18 KB 满盘业务大帧（无反斜杠转义，应直接快速跳过，连流式 createParser 也不触发）
        String largeSnapshotJson = "{\"type\":\"Snapshot\",\"payload\":{\"revision\":9,\"board\":["
                + "0,".repeat(9000) + "1]}}";
        channel.writeInbound(encodeClientFrame(new TextWebSocketFrame(largeSnapshotJson)));
        verify(spyMapper, never()).createParser(anyString());
        verify(spyMapper, never()).readValue(anyString(), eq(WebSocketMessage.class));

        // 2. 标准游戏业务信封 JSON
        String placeJson = "{\"type\":\"Place\",\"payload\":{\"requestId\":\"p1\",\"roomId\":\"r1\","
                + "\"instanceId\":\"i1\",\"expectedRevision\":1,\"turnId\":\"1\",\"x\":3,\"y\":7}}";
        // 3. payload 为字符串 "heartbeat" 的业务事件（F6 审计复现用例）
        String payloadHeartbeatStringJson = "{\"type\":\"GameEvent\",\"payload\":\"heartbeat\"}";
        // 4. payload 先于顶层 type 出现、内部嵌套 {"type":"heartbeat"}，且顶层含与 LocalDateTime 不兼容的毫秒时间戳
        String nestedBeforeTopLevelTypeJson = "{\"payload\":{\"type\":\"heartbeat\",\"items\":[{\"type\":\"heartbeat\"}]},"
                + "\"type\":\"GameEvent\",\"createTime\":1798779900000}";
        // 5. 带转义字符的 18 KB 业务大帧（顶层 type 非 heartbeat）
        String escapedLargeSnapshotJson = "{\"type\":\"Snapshot\",\"payload\":{\"note\":\"line1\\n\\\"heartbeat\\\"\",\"board\":["
                + "0,".repeat(9000) + "2]}}";
        // 6. 顶层重复键最终被覆盖为非 heartbeat
        String overwrittenDuplicateTypeJson = "{\"type\":\"heartbeat\",\"payload\":\"ping\",\"type\":\"GameEvent\"}";
        // 7. 非 JSON 对象的普通文本
        String plainText = "heartbeat-raw-text";

        List<String> moreFrames = List.of(
                placeJson,
                payloadHeartbeatStringJson,
                nestedBeforeTopLevelTypeJson,
                escapedLargeSnapshotJson,
                overwrittenDuplicateTypeJson,
                plainText
        );
        for (String frame : moreFrames) {
            channel.writeInbound(encodeClientFrame(new TextWebSocketFrame(frame)));
        }

        List<String> expectedAll = new ArrayList<>();
        expectedAll.add(largeSnapshotJson);
        expectedAll.addAll(moreFrames);

        assertThat(receivedTexts).containsExactlyElementsOf(expectedAll);
        assertThat(errors).isEmpty();
        verify(spyMapper, never()).readValue(anyString(), eq(WebSocketMessage.class));
        assertThat((Object) channel.readOutbound()).isNull();
    }

    @Test
    @DisplayName("注册了 WebSocketMessageHandler 时保持原有消息路由向后兼容")
    void nonEmptyMessageHandlersContinuesRoutingNormally() {
        channel.finishAndReleaseAll();

        List<WebSocketMessage<Map>> handledMessages = new ArrayList<>();
        WebSocketMessageHandler<Map> placeHandler = new WebSocketMessageHandler<>() {
            @Override
            public void handle(WebSocketSession session, WebSocketMessage<Map> message) {
                handledMessages.add(message);
            }

            @Override
            public String getType() {
                return "Place";
            }

            @Override
            public Class<Map> getPayloadType() {
                return Map.class;
            }
        };

        channel = buildServerEmbeddedChannel(
                new NettyWebSocketProperties(),
                new DefaultSessionRegistry(),
                objectMapper,
                List.of(),
                Map.of("Place", placeHandler));
        completeHandshakeAndDrain(channel);

        String placeJson = "{\"type\":\"Place\",\"payload\":{\"requestId\":\"p1\",\"x\":3,\"y\":7}}";
        channel.writeInbound(encodeClientFrame(new TextWebSocketFrame(placeJson)));

        assertThat(handledMessages).hasSize(1);
        assertThat(handledMessages.get(0).getType()).isEqualTo("Place");
    }

    @Test
    @DisplayName("直接注入分片帧对象时正常聚合与超限关闭均完整释放底层 ByteBuf")
    void directFragmentFramesReleaseAllByteBufsOnAggregationAndOversize() {
        channel.finishAndReleaseAll();

        List<String> receivedMessages = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onTextMessage(WebSocketSession session, String text) {
                receivedMessages.add(text);
            }

            @Override
            public void onError(WebSocketSession session, Throwable throwable) {
                errors.add(throwable);
            }
        };

        NettyWebSocketProperties properties = new NettyWebSocketProperties();
        properties.setMaxFramePayloadLength(64);
        channel = buildServerEmbeddedChannel(properties, new DefaultSessionRegistry(), objectMapper, List.of(eventHandler), Map.of());
        completeHandshakeAndDrain(channel);

        // 1. 正常分片聚合：直接验证聚合器与处理器释放原始分片 ByteBuf
        ByteBuf okPart1 = Unpooled.copiedBuffer("hello-", StandardCharsets.UTF_8);
        ByteBuf okPart2 = Unpooled.copiedBuffer("world", StandardCharsets.UTF_8);
        channel.writeInbound(new TextWebSocketFrame(false, 0, okPart1));
        channel.writeInbound(new ContinuationWebSocketFrame(true, 0, okPart2));

        assertThat(receivedMessages).containsExactly("hello-world");
        assertThat(okPart1.refCnt()).isZero();
        assertThat(okPart2.refCnt()).isZero();

        // 2. 超限分片（40 + 40 > 64）：验证累积缓冲与当前超限分片均被释放且连接关闭
        ByteBuf overPart1 = Unpooled.copiedBuffer("1".repeat(40), StandardCharsets.UTF_8);
        ByteBuf overPart2 = Unpooled.copiedBuffer("2".repeat(40), StandardCharsets.UTF_8);
        channel.writeInbound(new TextWebSocketFrame(false, 0, overPart1));
        channel.writeInbound(new ContinuationWebSocketFrame(true, 0, overPart2));

        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).isInstanceOf(TooLongFrameException.class);
        assertThat(channel.isOpen()).isFalse();
        assertThat(overPart1.refCnt()).isZero();
        assertThat(overPart2.refCnt()).isZero();
    }

    @Test
    @DisplayName("高低写水位跨越时同步更新 session.isWritable() 并触发 onWritabilityChanged")
    void writeBufferWaterMarkTriggersIsWritableAndOnWritabilityChanged() {
        channel.finishAndReleaseAll();

        AtomicReference<WebSocketSession> openedSession = new AtomicReference<>();
        List<Boolean> writabilityTransitions = new ArrayList<>();

        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onOpen(WebSocketSession session) {
                openedSession.set(session);
            }

            @Override
            public void onWritabilityChanged(WebSocketSession session) {
                writabilityTransitions.add(session.isWritable());
            }
        };

        NettyWebSocketProperties properties = new NettyWebSocketProperties();
        properties.setWriteBufferLowWaterMark(512);
        properties.setWriteBufferHighWaterMark(1024);

        channel = buildServerEmbeddedChannel(
                properties,
                new DefaultSessionRegistry(),
                objectMapper,
                List.of(eventHandler),
                Map.of());
        completeHandshakeAndDrain(channel);

        WebSocketSession session = openedSession.get();
        assertThat(session).isInstanceOf(NettyWebSocketSession.class);
        assertThat(session.isWritable()).isTrue();
        assertThat(writabilityTransitions).isEmpty();

        // 写入超过高水位(1024B)的待刷出帧，模拟慢客户端导致发送缓冲区积压
        channel.write(new TextWebSocketFrame("w".repeat(2048)));

        assertThat(session.isWritable()).isFalse();
        assertThat(writabilityTransitions).containsExactly(false);

        // flush 排空发送缓冲区至低水位(512B)以下，验证恢复可写事件
        channel.flush();
        drainOutbound(channel);

        assertThat(session.isWritable()).isTrue();
        assertThat(writabilityTransitions).containsExactly(false, true);

        // 连接关闭后 isWritable 应为 false
        channel.close();
        assertThat(session.isWritable()).isFalse();
    }

    @Test
    @DisplayName("NettyWebSocketProperties 默认配置与 NettyWebSocketServer 子通道 WRITE_BUFFER_WATER_MARK 生效")
    void serverAppliesWriteBufferWaterMarkToChildChannel() throws Exception {
        NettyWebSocketProperties defaults = new NettyWebSocketProperties();
        assertThat(defaults.getMaxFramePayloadLength()).isEqualTo(65536);
        assertThat(defaults.getWriteBufferLowWaterMark()).isEqualTo(32768);
        assertThat(defaults.getWriteBufferHighWaterMark()).isEqualTo(65536);

        int freePort;
        try (ServerSocket socket = new ServerSocket(0)) {
            freePort = socket.getLocalPort();
        }

        NettyWebSocketProperties properties = new NettyWebSocketProperties();
        properties.setPort(freePort);
        properties.setBossThreads(1);
        properties.setWorkerThreads(1);
        properties.setMaxFramePayloadLength(32768);
        properties.setWriteBufferLowWaterMark(16384);
        properties.setWriteBufferHighWaterMark(32768);

        CompletableFuture<NettyWebSocketSession> serverSessionFuture = new CompletableFuture<>();
        WebSocketEventHandler eventHandler = new WebSocketEventHandler() {
            @Override
            public void onOpen(WebSocketSession session) {
                serverSessionFuture.complete((NettyWebSocketSession) session);
            }
        };

        NettyWebSocketServer server = new NettyWebSocketServer(
                properties,
                new DefaultSessionRegistry(),
                objectMapper,
                List.of(eventHandler),
                Map.of());

        EventLoopGroup clientGroup = new NioEventLoopGroup(1);
        Channel clientChannel = null;
        try {
            server.start();
            assertThat(server.isRunning()).isTrue();

            URI uri = URI.create("ws://127.0.0.1:" + freePort + "/ws");
            WebSocketClientHandshaker handshaker = WebSocketClientHandshakerFactory.newHandshaker(
                    uri, WebSocketVersion.V13, null, false, new DefaultHttpHeaders());
            CompletableFuture<Void> clientHandshakeFuture = new CompletableFuture<>();

            Bootstrap bootstrap = new Bootstrap()
                    .group(clientGroup)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(
                                    new HttpClientCodec(),
                                    new HttpObjectAggregator(65536),
                                    new SimpleChannelInboundHandler<Object>() {
                                        @Override
                                        public void channelActive(ChannelHandlerContext ctx) {
                                            handshaker.handshake(ctx.channel());
                                        }

                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                                            if (!handshaker.isHandshakeComplete() && msg instanceof FullHttpResponse response) {
                                                handshaker.finishHandshake(ctx.channel(), response);
                                                clientHandshakeFuture.complete(null);
                                            }
                                        }

                                        @Override
                                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                            clientHandshakeFuture.completeExceptionally(cause);
                                            ctx.close();
                                        }
                                    });
                        }
                    });

            clientChannel = bootstrap.connect("127.0.0.1", freePort).sync().channel();
            clientHandshakeFuture.get(5, TimeUnit.SECONDS);

            NettyWebSocketSession serverSession = serverSessionFuture.get(5, TimeUnit.SECONDS);
            WriteBufferWaterMark appliedWaterMark = serverSession.getChannel().config().getWriteBufferWaterMark();
            assertThat(appliedWaterMark.low()).isEqualTo(16384);
            assertThat(appliedWaterMark.high()).isEqualTo(32768);
            assertThat(serverSession.isWritable()).isTrue();
        } finally {
            if (clientChannel != null) {
                clientChannel.close().syncUninterruptibly();
            }
            clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            server.stop();
        }
    }

    private EmbeddedChannel buildServerEmbeddedChannel(
            NettyWebSocketProperties properties,
            SessionRegistry registry,
            ObjectMapper mapper,
            List<WebSocketEventHandler> eventHandlers,
            Map<String, WebSocketMessageHandler<?>> messageHandlers) {
        NettyWebSocketServer server = new NettyWebSocketServer(
                properties, registry, mapper, eventHandlers, messageHandlers);
        EmbeddedChannel embedded = new EmbeddedChannel();
        embedded.config().setWriteBufferWaterMark(server.buildWriteBufferWaterMark());
        server.configurePipeline(embedded.pipeline());
        return embedded;
    }

    private void performHandshake(EmbeddedChannel target) {
        target.writeInbound(httpBytes(
                "GET /ws HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"));
    }

    private void completeHandshakeAndDrain(EmbeddedChannel target) {
        performHandshake(target);
        drainOutbound(target);
    }

    private void drainOutbound(EmbeddedChannel target) {
        Object msg;
        while ((msg = target.readOutbound()) != null) {
            ReferenceCountUtil.release(msg);
        }
    }

    private ByteBuf encodeClientFrame(WebSocketFrame frame) {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new WebSocket13FrameEncoder(true));
        try {
            encoderChannel.writeOutbound(frame);
            ByteBuf merged = Unpooled.buffer();
            ByteBuf chunk;
            while ((chunk = encoderChannel.readOutbound()) != null) {
                merged.writeBytes(chunk);
                chunk.release();
            }
            return merged;
        } finally {
            encoderChannel.finishAndReleaseAll();
        }
    }

    private String decodeSingleServerTextFrame(EmbeddedChannel target) {
        ByteBuf wire = Unpooled.buffer();
        Object chunk;
        while ((chunk = target.readOutbound()) != null) {
            if (chunk instanceof ByteBuf buf) {
                wire.writeBytes(buf);
            }
            ReferenceCountUtil.release(chunk);
        }
        EmbeddedChannel decoderChannel = new EmbeddedChannel(new WebSocket13FrameDecoder(false, false, 65536));
        try {
            decoderChannel.writeInbound(wire);
            WebSocketFrame decoded = decoderChannel.readInbound();
            assertThat(decoded).isInstanceOf(TextWebSocketFrame.class);
            try {
                return ((TextWebSocketFrame) decoded).text();
            } finally {
                decoded.release();
            }
        } finally {
            decoderChannel.finishAndReleaseAll();
        }
    }

    private ByteBuf httpBytes(String raw) {
        return Unpooled.copiedBuffer(raw, StandardCharsets.US_ASCII);
    }
}
