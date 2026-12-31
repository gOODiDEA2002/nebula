package io.nebula.rpc.http.client;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import io.nebula.rpc.core.client.RpcNotDispatchedException;
import io.nebula.rpc.core.context.RpcContextHolder;
import io.nebula.rpc.core.discovery.ServiceDiscoveryRpcClient;
import io.nebula.rpc.core.message.RpcRequest;
import io.nebula.rpc.core.message.RpcResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.HttpHostConnectException;
import org.springframework.http.MediaType;
import org.springframework.util.ClassUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * HTTP RPC 客户端实现
 * 基于 Spring 6.1+ RestClient，支持服务发现集成
 *
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
public class HttpRpcClient implements ServiceDiscoveryRpcClient.ConfigurableRpcClient {
    
    private final RestClient restClient;
    private volatile String baseUrl;
    private final Executor executor;
    private final ObjectMapper objectMapper;
    private final String authToken;

    /** 本次请求的目标地址覆盖(per-thread)，避免并发调不同实例时改写共享 baseUrl 造成串地址。 */
    private final ThreadLocal<String> targetOverride = new ThreadLocal<>();

    private final ConcurrentHashMap<MethodCacheKey, List<Method>> methodCache = new ConcurrentHashMap<>();

    public HttpRpcClient(RestClient restClient, String baseUrl, Executor executor, ObjectMapper objectMapper) {
        this(restClient, baseUrl, executor, objectMapper, "");
    }

    public HttpRpcClient(RestClient restClient, String baseUrl, Executor executor,
                         ObjectMapper objectMapper, String authToken) {
        this.restClient = restClient;
        this.baseUrl = baseUrl;
        this.executor = executor;
        this.objectMapper = objectMapper;
        this.authToken = authToken == null ? "" : authToken;
    }

    /** 本次调用生效的 baseUrl：优先 per-request 覆盖，否则用配置的默认 baseUrl。 */
    String effectiveBaseUrl() {
        String override = targetOverride.get();
        return override != null ? override : baseUrl;
    }

    /** 在当前线程内以指定目标地址执行 action，结束后清理覆盖。无锁、无跨线程共享状态。 */
    <T> T runWithTarget(String targetAddress, java.util.function.Supplier<T> action) {
        targetOverride.set(targetAddress);
        try {
            return action.get();
        } finally {
            targetOverride.remove();
        }
    }

    @Override
    public <T> T callWithTarget(String targetAddress, Class<?> serviceClass, String methodName, Object... args) {
        return runWithTarget(targetAddress, () -> call(serviceClass, methodName, args));
    }
    
    @Override
    public <T> T callWithTargetAndMethod(String targetAddress, Class<?> serviceClass, Method method, Object... args) {
        return runWithTarget(targetAddress, () -> callWithMethod(serviceClass, method, args));
    }

    @Override
    public <T> T call(Class<?> serviceClass, String methodName, Object... args) {
        return callWithMethod(serviceClass, resolveMethod(serviceClass, methodName, args), args);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T callWithMethod(Class<?> serviceClass, Method method, Object... args) {
        if (!method.getDeclaringClass().isAssignableFrom(serviceClass)
                || method.getParameterCount() != (args == null ? 0 : args.length)
                || matchRank(method.getParameterTypes(), args) < 0) {
            throw new IllegalArgumentException("RPC 服务或实参与方法声明不符: " + method);
        }
        RpcRequest request = buildRequestWithMethodInfo(serviceClass.getName(), method, args);
        RpcResponse response = sendRequest(request);
        if (!response.isSuccess()) {
            throw new RuntimeException("RPC调用失败: 服务=" + serviceClass.getName()
                    + ", 方法=" + method.getName() + ", 错误=" + response.getMessage());
        }
        Object result = response.getResult();
        return result == null ? null : (T) convertResult(result, method, serviceClass, method.getName());
    }

    /**
     * 转换 RPC 响应结果到目标类型
     * <p>
     * 使用方法的泛型返回类型（GenericReturnType）构建 JavaType，
     * 确保 List&lt;SearchResult&gt; 等嵌套泛型能被正确反序列化。
     * <p>
     * 典型场景: RpcResponse.result 被 Jackson 反序列化为 LinkedHashMap，
     * 需要转换为 SearchResponse（内含 List&lt;SearchResult&gt;）。
     */
    private Object convertResult(Object result, Method serviceMethod,
                                  Class<?> serviceClass, String methodName) {
        try {
            Type genericReturnType = serviceMethod.getGenericReturnType();
            JavaType javaType = objectMapper.getTypeFactory().constructType(genericReturnType);
            // List<Dto> 等参数化类型还需要转换集合内元素。
            if (!javaType.getRawClass().isInstance(result) || javaType.hasGenericTypes()) {
                return objectMapper.convertValue(result, javaType);
            }
            return result;
        } catch (IllegalArgumentException e) {
            String errorMsg = String.format(
                "RPC响应类型转换失败: 服务=%s, 方法=%s, 实际类型=%s, 错误=%s",
                serviceClass.getName(), methodName, result.getClass().getName(), e.getMessage()
            );
            log.error(errorMsg, e);
            throw new RuntimeException(errorMsg, e);
        }
    }
    
    /** 旧的按名调用只能依靠本次实参推断签名，缓存中只保存候选方法。 */
    private Method resolveMethod(Class<?> serviceClass, String methodName, Object[] args) {
        int arity = args == null ? 0 : args.length;
        MethodCacheKey key = new MethodCacheKey(serviceClass, methodName, arity);
        List<Method> candidates = methodCache.computeIfAbsent(key, ignored -> {
            List<Method> methods = Arrays.stream(serviceClass.getMethods())
                    .filter(m -> !m.isBridge() && m.getName().equals(methodName) && m.getParameterCount() == arity)
                    .toList();
            if (methods.isEmpty()) {
                throw new IllegalArgumentException("无匹配方法: " + serviceClass.getName() + "." + methodName);
            }
            return methods;
        });

        Method best = null;
        int bestRank = Integer.MAX_VALUE;
        boolean ambiguous = false;
        for (Method candidate : candidates) {
            int rank = matchRank(candidate.getParameterTypes(), args);
            if (rank < 0) continue;
            if (rank < bestRank) {
                best = candidate;
                bestRank = rank;
                ambiguous = false;
            } else if (rank == bestRank) {
                ambiguous = true;
            }
        }
        if (best == null || ambiguous) {
            throw new IllegalArgumentException((ambiguous ? "无法区分重载方法" : "无匹配方法")
                    + ": " + serviceClass.getName() + "." + methodName + "，参数个数=" + arity);
        }
        return best;
    }

    /** 优先级依次为运行时类型完全相同、仅需拆箱、其他可赋值类型。null 不能提供类型信息。 */
    private static int matchRank(Class<?>[] parameterTypes, Object[] args) {
        int rank = 0;
        for (int i = 0; i < parameterTypes.length; i++) {
            Class<?> parameter = parameterTypes[i];
            Object value = args[i];
            if (!ClassUtils.isAssignableValue(parameter, value)) return -1;
            if (value == null || parameter == value.getClass()) continue;
            rank = Math.max(rank, parameter.isPrimitive() ? 1 : 2);
        }
        return rank;
    }

    @Override
    public <T> CompletableFuture<T> callAsync(Class<?> serviceClass, String methodName, Object... args) {
        return CompletableFuture.supplyAsync(() -> call(serviceClass, methodName, args), executor);
    }
    
    @Override
    @SuppressWarnings("unchecked")
    public <T> T createProxy(Class<T> serviceClass) {
        return (T) Proxy.newProxyInstance(
                serviceClass.getClassLoader(),
                new Class<?>[]{serviceClass},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return method.invoke(this, args);
                    }
                    
                    return callWithMethod(serviceClass, method, args);
                }
        );
    }
    
    @Override
    public String getServiceAddress(String serviceName) {
        return effectiveBaseUrl() + "/" + serviceName;
    }
    
    @Override
    public void close() {
        log.info("HTTP RPC客户端已关闭");
    }
    
    @Override
    public void setTargetAddress(String address) {
        if (address != null && !address.startsWith("http://") && !address.startsWith("https://")) {
            address = "http://" + address;
        }
        this.baseUrl = address;
        log.debug("设置目标地址: {}", address);
    }
    
    /**
     * 使用方法声明信息构建 RPC 请求
     * 直接使用方法声明的参数类型，避免参数值推断导致的类型不匹配
     */
    private RpcRequest buildRequestWithMethodInfo(String serviceName, Method method, Object[] args) {
        return RpcRequest.builder()
                .requestId(UUID.randomUUID().toString())
                .serviceName(serviceName)
                .methodName(method.getName())
                .parameters(args)
                .parameterTypes(toTypeNames(method.getParameterTypes()))
                .timestamp(System.currentTimeMillis())
                .timeout(Math.min(30000, Math.max(1, TimeUnit.NANOSECONDS.toMillis(RpcContextHolder.remainingNanos()))))
                .version("1.0")
                .build();
    }
    
    private String[] toTypeNames(Class<?>[] types) {
        if (types == null) {
            return new String[0];
        }
        String[] names = new String[types.length];
        for (int i = 0; i < types.length; i++) {
            names[i] = types[i].getName();
        }
        return names;
    }
    
    private RpcResponse sendRequest(RpcRequest request) {
        try {
            String url = effectiveBaseUrl() + "/rpc";
            
            String jsonBody = objectMapper.writeValueAsString(request);
            log.debug("RPC请求序列化: url={}, bodyLength={}, service={}, method={}",
                    url, jsonBody.length(), request.getServiceName(), request.getMethodName());
            
            var spec = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .header("X-Request-ID", request.getRequestId());
            if (!authToken.isEmpty()) {
                spec = spec.header(io.nebula.rpc.http.server.HttpRpcController.AUTH_TOKEN_HEADER, authToken);
            }
            return spec.body(jsonBody)
                    .retrieve()
                    .body(RpcResponse.class);
        } catch (Exception e) {
            if (e instanceof ResourceAccessException && (e.getCause() instanceof HttpHostConnectException
                    || RpcNotDispatchedException.isConnectionRefused(e.getCause()))) {
                throw new RpcNotDispatchedException("HTTP RPC 建立连接失败", e);
            }
            log.error("发送RPC请求失败: requestId={}", request.getRequestId(), e);
            return RpcResponse.exception(request.getRequestId(), e);
        }
    }
    
    private record MethodCacheKey(Class<?> serviceClass, String methodName, int paramCount) {}
}
