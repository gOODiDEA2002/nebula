package io.nebula.rpc.grpc.client;

import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.nebula.rpc.core.client.RpcNotDispatchedException;
import io.nebula.rpc.core.context.RpcContextHolder;
import io.nebula.rpc.grpc.config.GrpcRpcProperties;
import io.nebula.rpc.grpc.proto.GenericRpcServiceGrpc;
import io.nebula.rpc.grpc.proto.RpcRequest;
import io.nebula.rpc.grpc.proto.RpcResponse;
import io.nebula.rpc.grpc.server.GrpcAuthTokenInterceptor;
import io.nebula.rpc.grpc.test.TestRpcService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GrpcRpcClientLifecycleTest {

    @Test
    void closeRejectsAllEntrypointsIncludingPreviouslyCreatedProxy() throws Exception {
        Server server = echoServer("late", "");
        String address = address(server);
        var config = new GrpcRpcProperties.ClientConfig();
        config.setTarget(address);
        var client = new GrpcRpcClient(JsonMapper.builder().build(), config);
        var proxy = client.createProxy(TestRpcService.class);
        try {
            assertThat(proxy.sayHello("x")).isEqualTo("late");
            client.close();
            client.close();
            assertThatThrownBy(() -> client.callWithTarget(address, TestRpcService.class, "sayHello", "x"))
                    .isInstanceOf(IllegalStateException.class);
            var method = TestRpcService.class.getMethod("sayHello", String.class);
            assertThatThrownBy(() -> client.callWithTargetAndMethod(address, TestRpcService.class, method, "x"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client.callWithMethod(TestRpcService.class, method, "x"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client.createProxy(TestRpcService.class)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client.call(TestRpcService.class, "sayHello", "x"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> proxy.sayHello("x")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client.callAsync(TestRpcService.class, "sayHello", "x").join())
                    .isInstanceOf(CompletionException.class).hasCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client.setTarget(address)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> client.setTargetAddress("localhost:9")).isInstanceOf(IllegalStateException.class);
        } finally {
            client.close();
            server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void rotatingServersReuseNormalizedTargetsAndCloseOnlySurplusIdleChannels() throws Exception {
        var config = new GrpcRpcProperties.ClientConfig();
        config.setMaxIdleTargets(2);
        config.setTargetIdleTimeout(Duration.ofSeconds(1));
        config.setAuthToken("trusted");
        var opened = new ArrayList<GrpcChannelPool.Entry>();
        var servers = new ArrayList<Server>();
        var clock = new AtomicLong();
        try (var pool = new GrpcChannelPool(config, clock::get, address -> {
            var entry = GrpcRpcClient.connect(address, config);
            opened.add(entry);
            return entry;
        })) {
            var client = new GrpcRpcClient(JsonMapper.builder().build(), config, pool);
            // 先同时占用端口，避免操作系统复用刚释放的端口而使两个测试实例同址。
            for (int i = 1; i <= 6; i++) {
                servers.add(echoServer("node-" + i, "trusted"));
            }
            for (int i = 1; i <= 6; i++) {
                Server server = servers.get(i - 1);
                String address = address(server);
                String first = client.callWithTarget(address, TestRpcService.class, "sayHello", "x");
                String again = client.callWithTarget("http://" + address, TestRpcService.class, "sayHello", "x");
                assertThat(first).isEqualTo("node-" + i);
                assertThat(again).isEqualTo(first);
                assertThat(opened).hasSize(i + 1);
                assertThat(opened.stream().filter(e -> !e.channel.isShutdown())).hasSize(1 + Math.min(i, 2));
                server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
            }
            clock.set(Duration.ofSeconds(1).toNanos());
            pool.cleanIdle();
            assertThat(opened.getFirst().channel.isShutdown()).isFalse();
            assertThat(opened.subList(1, 7)).allMatch(entry -> entry.channel.isShutdown());
        } finally {
            servers.forEach(Server::shutdownNow);
        }
        assertThat(opened).allMatch(entry -> entry.channel.isShutdown());
    }

    @Test
    void credentialsDoNotCrossClientsAndFailedCallsReleaseTarget() throws Exception {
        Server server = echoServer("secure", "trusted");
        var authenticated = new GrpcRpcProperties.ClientConfig();
        authenticated.setAuthToken("trusted");
        var anonymous = new GrpcRpcProperties.ClientConfig();
        anonymous.setMaxIdleTargets(0);
        var last = new AtomicReference<GrpcChannelPool.Entry>();
        var client = new GrpcRpcClient(JsonMapper.builder().build(), authenticated);
        try (var pool = new GrpcChannelPool(anonymous, System::nanoTime, address -> {
            var entry = GrpcRpcClient.connect(address, anonymous);
            last.set(entry);
            return entry;
        })) {
            var denied = new GrpcRpcClient(JsonMapper.builder().build(), anonymous, pool);
            String address = address(server);
            String result = client.callWithTarget(address, TestRpcService.class, "sayHello", "x");
            assertThat(result).isEqualTo("secure");
            authenticated.setAuthToken("");
            assertThatThrownBy(() -> client.callWithTarget(address, TestRpcService.class, "sayHello", "x"))
                    .hasRootCauseMessage("UNAUTHENTICATED: gRPC RPC 鉴权失败");
            assertThatThrownBy(() -> denied.callWithTarget(address, TestRpcService.class, "sayHello", "x"))
                    .hasRootCauseMessage("UNAUTHENTICATED: gRPC RPC 鉴权失败");
            assertThat(last.get().channel.isShutdown()).isTrue();
        } finally {
            client.close();
            server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void oldProxyAndDynamicCallCanRetryDuringSwitchSweepAndGracefulClose() throws Exception {
        var attempts = new AtomicInteger();
        var entered = new CountDownLatch(2);
        var respond = new CountDownLatch(1);
        var oldService = new GenericRpcServiceGrpc.GenericRpcServiceImplBase() {
            @Override
            public void call(RpcRequest request, StreamObserver<RpcResponse> observer) {
                if (attempts.incrementAndGet() <= 2) {
                    entered.countDown();
                    try {
                        respond.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    observer.onError(Status.UNAVAILABLE.asRuntimeException());
                } else {
                    complete(request, observer, "old");
                }
            }
        };
        Server oldServer = start(oldService, "");
        Server newServer = echoServer("new", "");
        var config = new GrpcRpcProperties.ClientConfig();
        config.setTarget(address(oldServer));
        config.setRetryCount(1);
        config.setRetryInterval(5);
        config.setRequestTimeout(5000);
        var clock = new AtomicLong();
        var opened = new ArrayList<GrpcChannelPool.Entry>();
        try (var pool = new GrpcChannelPool(config, clock::get, address -> {
            var entry = GrpcRpcClient.connect(address, config);
            opened.add(entry);
            return entry;
        }); var calls = Executors.newVirtualThreadPerTaskExecutor()) {
            var client = new GrpcRpcClient(JsonMapper.builder().build(), config, pool);
            var proxy = client.createProxy(TestRpcService.class);
            var old = calls.submit(() -> proxy.sayHello("x"));
            var dynamic = calls.submit(() -> client.callWithTarget(address(oldServer), TestRpcService.class,
                    "sayHello", "x"));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                client.setTargetAddress("http://" + address(newServer));
                assertThat(proxy.sayHello("y")).isEqualTo("new");
                assertThat(client.callAsync(TestRpcService.class, "sayHello", "z").get(2, TimeUnit.SECONDS))
                        .isEqualTo("new");
                clock.set(Duration.ofHours(1).toNanos());
                pool.cleanIdle();
                assertThat(opened).hasSize(3).noneMatch(entry -> entry.channel.isShutdown());
                var closing = calls.submit(client::close);
                assertThat(opened.getLast().channel.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> client.setTarget(address(oldServer))).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> proxy.sayHello("x")).isInstanceOf(IllegalStateException.class);
                respond.countDown();
                assertThat(old.get(3, TimeUnit.SECONDS)).isEqualTo("old");
                assertThat(dynamic.get(3, TimeUnit.SECONDS)).isEqualTo("old");
                closing.get(3, TimeUnit.SECONDS);
                assertThat(opened).allMatch(entry -> entry.channel.isTerminated());
                assertThat(attempts.get()).isEqualTo(4);
            } finally {
                respond.countDown();
            }
        } finally {
            oldServer.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
            newServer.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void asyncCallKeepsTheTargetSelectedAtSubmission() throws Exception {
        Server first = echoServer("first", "");
        Server second = echoServer("second", "");
        var config = new GrpcRpcProperties.ClientConfig();
        config.setTarget(address(first));
        var client = new GrpcRpcClient(JsonMapper.builder().build(), config);
        try {
            var call = client.callAsync(TestRpcService.class, "sayHello", "x");
            client.setTarget(address(second));
            assertThat(call.get(3, TimeUnit.SECONDS)).isEqualTo("first");
            assertThat(client.callAsync(TestRpcService.class, "sayHello", "x").get(3, TimeUnit.SECONDS))
                    .isEqualTo("second");
        } finally {
            client.close();
            first.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
            second.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void managedCallUsesOneAttemptAndRemainingDeadlineThenRestoresSynchronousPolicy() throws Exception {
        var attempts = new AtomicInteger();
        var remaining = new AtomicLong();
        Server server = start(new GenericRpcServiceGrpc.GenericRpcServiceImplBase() {
            @Override
            public void call(RpcRequest request, StreamObserver<RpcResponse> observer) {
                attempts.incrementAndGet();
                remaining.set(io.grpc.Context.current().getDeadline().timeRemaining(TimeUnit.MILLISECONDS));
                observer.onError(Status.UNAVAILABLE.withDescription("Connection refused").asRuntimeException());
            }
        }, "");
        var config = new GrpcRpcProperties.ClientConfig();
        config.setTarget(address(server));
        config.setRetryCount(2);
        config.setRetryInterval(5);
        var client = new GrpcRpcClient(JsonMapper.builder().build(), config);
        try {
            assertThatThrownBy(() -> RpcContextHolder.singleAttempt(() -> TimeUnit.SECONDS.toNanos(3),
                    () -> client.call(TestRpcService.class, "sayHello", "x")))
                    .isInstanceOf(RuntimeException.class).isNotInstanceOf(RpcNotDispatchedException.class);
            assertThat(attempts).hasValue(1);
            assertThat(remaining.get()).isBetween(1L, 3100L);
            assertThatThrownBy(() -> client.call(TestRpcService.class, "sayHello", "x"))
                    .isInstanceOf(RuntimeException.class);
            assertThat(attempts).hasValue(4);
            assertThat(remaining.get()).isGreaterThan(3100);
        } finally {
            client.close();
            server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void transportConnectionRefusalKeepsLocalCause() throws Exception {
        Server server = echoServer("unused", "");
        var config = new GrpcRpcProperties.ClientConfig();
        config.setTarget(address(server));
        server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        var client = new GrpcRpcClient(JsonMapper.builder().build(), config);
        try {
            assertThatThrownBy(() -> RpcContextHolder.singleAttempt(() -> TimeUnit.SECONDS.toNanos(3),
                    () -> client.call(TestRpcService.class, "sayHello", "x")))
                    .isInstanceOf(RpcNotDispatchedException.class)
                    .hasRootCauseInstanceOf(java.net.ConnectException.class);
        } finally {
            client.close();
        }
    }

    @Test
    void forcedCloseInterruptsTheRetryWait() throws Exception {
        var entered = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        Server server = start(new GenericRpcServiceGrpc.GenericRpcServiceImplBase() {
            @Override
            public void call(RpcRequest request, StreamObserver<RpcResponse> observer) {
                attempts.incrementAndGet();
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
                entered.countDown();
            }
        }, "");
        var config = new GrpcRpcProperties.ClientConfig();
        config.setTarget(address(server));
        config.setRetryCount(2);
        config.setRetryInterval(60_000);
        config.setShutdownTimeout(Duration.ofMillis(100));
        var client = new GrpcRpcClient(JsonMapper.builder().build(), config);
        try {
            var pending = client.callAsync(TestRpcService.class, "sayHello", "x");
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            client.close();
            assertThatThrownBy(() -> pending.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class);
            assertThat(attempts.get()).isOne();
        } finally {
            client.close();
            server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    private static String address(Server server) {
        return "127.0.0.1:" + server.getPort();
    }

    private static Server echoServer(String id, String token) throws IOException {
        return start(new GenericRpcServiceGrpc.GenericRpcServiceImplBase() {
            @Override
            public void call(RpcRequest request, StreamObserver<RpcResponse> observer) {
                complete(request, observer, id);
            }
        }, token);
    }

    private static void complete(RpcRequest request, StreamObserver<RpcResponse> observer, String id) {
        observer.onNext(RpcResponse.newBuilder().setRequestId(request.getRequestId())
                .setSuccess(true).setResult("\"" + id + "\"").build());
        observer.onCompleted();
    }

    private static Server start(GenericRpcServiceGrpc.GenericRpcServiceImplBase service, String token) throws IOException {
        return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .intercept(new GrpcAuthTokenInterceptor(token))
                .addService(service).build().start();
    }
}
