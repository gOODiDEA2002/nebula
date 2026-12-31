package io.nebula.rpc.grpc.client;

import tools.jackson.databind.ObjectMapper;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.nebula.rpc.core.client.RpcNotDispatchedException;
import io.nebula.rpc.core.context.RpcContextHolder;
import io.nebula.rpc.core.discovery.ServiceDiscoveryRpcClient;
import io.nebula.rpc.grpc.config.GrpcRpcProperties;
import io.nebula.rpc.core.context.RpcContext;
import io.nebula.rpc.grpc.proto.GenericRpcServiceGrpc;
import io.nebula.rpc.grpc.proto.RpcRequest;
import io.nebula.rpc.grpc.proto.RpcResponse;
import io.nebula.rpc.grpc.server.GrpcAuthTokenInterceptor;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * gRPC RPC 客户端
 * 支持服务发现集成，实现 ConfigurableRpcClient 接口以支持动态地址变更
 *
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
public class GrpcRpcClient implements ServiceDiscoveryRpcClient.ConfigurableRpcClient {

    private final ObjectMapper objectMapper;
    private final GrpcRpcProperties.ClientConfig clientConfig;
    private final GrpcChannelPool channels;

    public GrpcRpcClient(ObjectMapper objectMapper, GrpcRpcProperties.ClientConfig clientConfig) {
        this(objectMapper, clientConfig, new GrpcChannelPool(clientConfig, System::nanoTime,
                address -> connect(address, clientConfig)));
    }

    GrpcRpcClient(ObjectMapper objectMapper, GrpcRpcProperties.ClientConfig clientConfig, GrpcChannelPool channels) {
        this.objectMapper = objectMapper;
        this.clientConfig = clientConfig;
        this.channels = channels;
    }

    static GrpcChannelPool.Entry connect(String targetAddress, GrpcRpcProperties.ClientConfig clientConfig) {
        NettyChannelBuilder channelBuilder = NettyChannelBuilder
                .forTarget(targetAddress)
                .maxInboundMessageSize(clientConfig.getMaxInboundMessageSize())
                .proxyDetector(addr -> null);

        if ("plaintext".equals(clientConfig.getNegotiationType())) {
            channelBuilder.usePlaintext();
        }

        if (clientConfig.getLoadBalancingPolicy() != null) {
            channelBuilder.defaultLoadBalancingPolicy(clientConfig.getLoadBalancingPolicy());
        }

        ManagedChannel channel = channelBuilder.build();
        try {
            return new GrpcChannelPool.Entry(targetAddress, channel, GenericRpcServiceGrpc.newBlockingStub(channel));
        } catch (RuntimeException | Error failure) {
            channel.shutdownNow();
            throw failure;
        }
    }

    @Override
    public <T> T call(Class<?> serviceClass, String methodName, Object... args) {
        return invoke(channels.acquireDefault(), serviceClass, methodName, args);
    }

    @Override
    public <T> T callWithTarget(String targetAddress, Class<?> serviceClass, String methodName, Object... args) {
        return invoke(channels.acquireTarget(normalizeTarget(targetAddress)), serviceClass, methodName, args);
    }

    private <T> T invoke(GrpcChannelPool.Entry entry, Class<?> serviceClass, String methodName, Object[] args) {
        try {
            return doCall(entry.stub, serviceClass, methodName, args);
        } finally {
            channels.release(entry);
        }
    }

    /**
     * 使用给定的 blocking stub 执行一次调用（构建请求 + 重试 + 反序列化）。
     * 与共享单通道解耦，供 {@link #call} 与 {@link #callWithTarget} 共用。
     */
    private <T> T doCall(GenericRpcServiceGrpc.GenericRpcServiceBlockingStub baseStub,
                         Class<?> serviceClass, String methodName, Object... args) {
        String requestId = UUID.randomUUID().toString();

        log.debug("执行 gRPC RPC 调用: requestId={}, service={}, method={}",
                requestId, serviceClass.getName(), methodName);

        try {
            // 通过反射找到方法，获取实际返回类型
            Method method = findMethod(serviceClass, methodName, args);
            if (method == null) {
                throw new NoSuchMethodException(
                        String.format("方法未找到: %s.%s", serviceClass.getName(), methodName));
            }

            // 构建请求
            RpcRequest.Builder requestBuilder = RpcRequest.newBuilder()
                    .setRequestId(requestId)
                    .setServiceName(serviceClass.getName())
                    .setMethodName(methodName)
                    .setTimestamp(System.currentTimeMillis());

            // 添加参数类型和参数值
            if (args != null && args.length > 0) {
                for (Object arg : args) {
                    if (arg != null) {
                        requestBuilder.addParameterTypes(arg.getClass().getName());
                        requestBuilder.addParameters(objectMapper.writeValueAsString(arg));
                    } else {
                        requestBuilder.addParameterTypes("java.lang.Object");
                        requestBuilder.addParameters("null");
                    }
                }
            }

            // 执行调用
            RpcResponse response = executeWithRetry(baseStub, requestBuilder.build());

            // 处理响应
            if (!response.getSuccess()) {
                throw new RuntimeException(
                        String.format("gRPC RPC调用失败: %s - %s",
                                response.getErrorCode(), response.getErrorMessage()));
            }

            // 反序列化结果
            String resultJson = response.getResult();
            if (resultJson == null || resultJson.isEmpty() || "null".equals(resultJson)) {
                return null;
            }

            // 使用方法的实际返回类型进行反序列化（支持泛型）
            @SuppressWarnings("unchecked")
            T result = (T) objectMapper.readValue(resultJson,
                    objectMapper.constructType(method.getGenericReturnType()));

            return result;

        } catch (Exception e) {
            log.error("gRPC RPC 调用异常: requestId={}, service={}, method={}",
                    requestId, serviceClass.getName(), methodName, e);
            if (e instanceof RpcNotDispatchedException failure) {
                throw failure;
            }
            throw new RuntimeException("gRPC RPC调用失败: " + e.getMessage(), e);
        }
    }

    /**
     * 归一化目标地址：剥离 http(s):// 前缀，得到 gRPC 需要的 host:port。
     */
    private String normalizeTarget(String address) {
        if (address.startsWith("https://")) {
            return address.substring("https://".length());
        }
        return address.startsWith("http://") ? address.substring("http://".length()) : address;
    }

    @Override
    public <T> CompletableFuture<T> callAsync(Class<?> serviceClass, String methodName, Object... args) {
        // 提交时即确定本次调用的目标，排队期间切换默认地址不会使请求改发到其他实例。
        GrpcChannelPool.Entry entry;
        try {
            entry = channels.acquireDefault();
        } catch (IllegalStateException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        var response = new CompletableFuture<T>();
        try {
            CompletableFuture.runAsync(() -> {
                if (response.isDone()) {
                    channels.release(entry);
                    return;
                }
                try {
                    response.complete(invoke(entry, serviceClass, methodName, args));
                } catch (Throwable failure) {
                    response.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException | Error failure) {
            channels.release(entry);
            throw failure;
        }
        return response;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T createProxy(Class<T> serviceClass) {
        channels.checkOpen();
        return (T) Proxy.newProxyInstance(
                serviceClass.getClassLoader(),
                new Class<?>[]{serviceClass},
                (proxy, method, methodArgs) -> {
                    // 对于Object类的方法，直接调用
                    if (method.getDeclaringClass() == Object.class) {
                        return method.invoke(this, methodArgs);
                    }

                    GrpcChannelPool.Entry entry = channels.acquireDefault();
                    try {
                        return callInternal(entry.stub, serviceClass, method, methodArgs);
                    } finally {
                        channels.release(entry);
                    }
                }
        );
    }

    /**
     * 内部调用方法(支持返回类型推断)
     */
    private Object callInternal(GenericRpcServiceGrpc.GenericRpcServiceBlockingStub stub,
                                Class<?> serviceClass, Method method, Object[] args) throws Exception {
        String requestId = UUID.randomUUID().toString();
        
        log.debug("执行 gRPC RPC 调用: requestId={}, service={}, method={}", 
                requestId, serviceClass.getName(), method.getName());

        // 构建请求
        RpcRequest.Builder requestBuilder = RpcRequest.newBuilder()
                .setRequestId(requestId)
                .setServiceName(serviceClass.getName())
                .setMethodName(method.getName())
                .setTimestamp(System.currentTimeMillis());

        // 添加参数类型和参数值
        Class<?>[] parameterTypes = method.getParameterTypes();
        if (args != null && args.length > 0) {
            for (int i = 0; i < args.length; i++) {
                requestBuilder.addParameterTypes(parameterTypes[i].getName());
                if (args[i] != null) {
                    requestBuilder.addParameters(objectMapper.writeValueAsString(args[i]));
                } else {
                    requestBuilder.addParameters("null");
                }
            }
        }
        
        // 添加 RpcContext 中的 metadata（如用户信息）
        requestBuilder.putAllMetadata(RpcContext.getAll());

        // 执行调用
        RpcResponse response = executeWithRetry(stub, requestBuilder.build());

        // 处理响应
        if (!response.getSuccess()) {
            throw new RuntimeException(
                    String.format("gRPC RPC调用失败: %s - %s", 
                            response.getErrorCode(), response.getErrorMessage()));
        }

        // 反序列化结果
        String resultJson = response.getResult();
        if (resultJson == null || resultJson.isEmpty() || "null".equals(resultJson)) {
            return null;
        }

        // 使用泛型返回类型以支持 List<T>、Map<K,V> 等泛型类型
        return objectMapper.readValue(resultJson, 
                objectMapper.constructType(method.getGenericReturnType()));
    }

    /**
     * 带重试的执行（面向指定 base stub，deadline 每次尝试时新加，避免 deadline 过期）
     */
    private RpcResponse executeWithRetry(GenericRpcServiceGrpc.GenericRpcServiceBlockingStub baseStub,
                                         RpcRequest request) {
        // 每次调用独立附加认证头，复用通道不会固化旧凭证，重试沿用本次调用的凭证。
        String token = clientConfig.getAuthToken();
        if (token != null && !token.isEmpty()) {
            Metadata headers = new Metadata();
            headers.put(GrpcAuthTokenInterceptor.AUTH_TOKEN_KEY, token);
            baseStub = baseStub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
        }
        int retryCount = RpcContextHolder.isSingleAttempt() ? 0 : clientConfig.getRetryCount();
        long retryInterval = clientConfig.getRetryInterval();

        Exception lastException = null;
        for (int i = 0; i <= retryCount; i++) {
            try {
                // 每次调用时附加新deadline的stub，避免deadline过期问题
                long budget = Math.min(TimeUnit.MILLISECONDS.toNanos(clientConfig.getRequestTimeout()),
                        RpcContextHolder.remainingNanos());
                return baseStub.withDeadlineAfter(budget, TimeUnit.NANOSECONDS)
                        .call(request);
            } catch (Exception e) {
                lastException = e;
                if (i < retryCount) {
                    log.warn("gRPC RPC 调用失败，第 {} 次重试: {}", i + 1, e.getMessage());
                    try {
                        if (!channels.waitForRetry(retryInterval)) {
                            break;
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        
        if (retryCount == 0 && lastException instanceof StatusRuntimeException status
                && status.getStatus().getCode() == Status.Code.UNAVAILABLE
                && RpcNotDispatchedException.isConnectionRefused(status.getCause())) {
            throw new RpcNotDispatchedException("gRPC 建立连接失败", status);
        }
        throw new RuntimeException("gRPC RPC调用失败，已重试 " + retryCount + " 次", lastException);
    }

    @Override
    public String getServiceAddress(String serviceName) {
        return channels.address();
    }

    public void setTarget(String target) {
        channels.switchTarget(target);
    }

    @Override
    public void setTargetAddress(String address) {
        setTarget(normalizeTarget(address));
    }

    @Override
    public void close() {
        channels.close();
    }

    /**
     * 查找方法（根据方法名和参数类型）
     */
    private Method findMethod(Class<?> serviceClass, String methodName, Object[] args) {
        // 获取参数类型
        Class<?>[] parameterTypes = new Class<?>[args == null ? 0 : args.length];
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                parameterTypes[i] = args[i] != null ? args[i].getClass() : Object.class;
            }
        }
        
        // 尝试精确匹配
        try {
            return serviceClass.getMethod(methodName, parameterTypes);
        } catch (NoSuchMethodException e) {
            // 尝试模糊匹配（处理包装类型 vs 基本类型）
            for (Method method : serviceClass.getMethods()) {
                if (method.getName().equals(methodName) && 
                    method.getParameterCount() == parameterTypes.length) {
                    
                    // 检查参数类型是否兼容
                    Class<?>[] methodParams = method.getParameterTypes();
                    boolean compatible = true;
                    for (int i = 0; i < parameterTypes.length; i++) {
                        if (!isCompatible(parameterTypes[i], methodParams[i])) {
                            compatible = false;
                            break;
                        }
                    }
                    
                    if (compatible) {
                        return method;
                    }
                }
            }
        }
        
        return null;
    }
    
    /**
     * 检查类型是否兼容（处理包装类型和基本类型）
     */
    private boolean isCompatible(Class<?> argType, Class<?> paramType) {
        if (paramType.isAssignableFrom(argType)) {
            return true;
        }
        
        // 当参数为 null 时，argType 为 Object.class，此时与任何非基本类型参数兼容
        if (argType == Object.class && !paramType.isPrimitive()) {
            return true;
        }
        
        // 处理基本类型和包装类型
        if (paramType.isPrimitive()) {
            if (paramType == int.class && argType == Integer.class) return true;
            if (paramType == long.class && argType == Long.class) return true;
            if (paramType == double.class && argType == Double.class) return true;
            if (paramType == float.class && argType == Float.class) return true;
            if (paramType == boolean.class && argType == Boolean.class) return true;
            if (paramType == byte.class && argType == Byte.class) return true;
            if (paramType == short.class && argType == Short.class) return true;
            if (paramType == char.class && argType == Character.class) return true;
        }
        
        return false;
    }
}
