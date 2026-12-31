package io.nebula.rpc.core.discovery;

import io.nebula.rpc.core.client.RpcNotDispatchedException;
import io.nebula.discovery.core.ServiceDiscovery;
import io.nebula.discovery.core.ServiceInstance;
import io.nebula.discovery.core.LoadBalancer;
import io.nebula.discovery.core.LoadBalancerFactory;
import io.nebula.discovery.core.LoadBalanceStrategy;
import io.nebula.discovery.core.ServiceDiscoveryException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.PropertySource;
/**
 * 集成服务发现的 RPC 客户端
 * 自动从服务发现中获取服务实例，并进行负载均衡
 */
@Slf4j
public class ServiceDiscoveryRpcClient implements io.nebula.rpc.core.client.RpcClient {
    
    private final ServiceDiscovery serviceDiscovery;
    private final LoadBalancer loadBalancer;
    private final io.nebula.rpc.core.client.RpcClient delegateClient;
    private final Environment environment;
    private final Executor asyncExecutor;
    private final ConcurrentHashMap<String, List<ServiceInstance>> serviceCache = new ConcurrentHashMap<>();
    
    public ServiceDiscoveryRpcClient(ServiceDiscovery serviceDiscovery, 
                                   LoadBalancer loadBalancer, 
                                   io.nebula.rpc.core.client.RpcClient delegateClient,
                                   Environment environment) {
        this(serviceDiscovery, loadBalancer, delegateClient, environment, ForkJoinPool.commonPool());
    }

    public ServiceDiscoveryRpcClient(ServiceDiscovery serviceDiscovery,
                                   LoadBalancer loadBalancer,
                                   io.nebula.rpc.core.client.RpcClient delegateClient,
                                   Environment environment,
                                   Executor asyncExecutor) {
        this.serviceDiscovery = serviceDiscovery;
        this.loadBalancer = loadBalancer;
        this.delegateClient = delegateClient;
        this.environment = environment;
        this.asyncExecutor = asyncExecutor != null ? asyncExecutor : ForkJoinPool.commonPool();
        
        log.info("ServiceDiscoveryRpcClient 初始化完成，负载均衡策略: {}", 
                loadBalancer.getClass().getSimpleName());
    }
    
    public ServiceDiscoveryRpcClient(ServiceDiscovery serviceDiscovery, 
                                   LoadBalanceStrategy strategy, 
                                   io.nebula.rpc.core.client.RpcClient delegateClient,
                                   Environment environment) {
        this(serviceDiscovery, LoadBalancerFactory.getLoadBalancer(strategy), delegateClient, environment);
    }
    
    public ServiceDiscoveryRpcClient(ServiceDiscovery serviceDiscovery, 
                                   io.nebula.rpc.core.client.RpcClient delegateClient,
                                   Environment environment) {
        this(serviceDiscovery, LoadBalancerFactory.getDefaultLoadBalancer(), delegateClient, environment);
    }
    
    @Override
    public <T> T call(Class<?> serviceClass, String methodName, Object... args) {
        return invoke(serviceClass, methodName, null, args);
    }

    @Override
    public <T> T callWithMethod(Class<?> serviceClass, Method method, Object... args) {
        return invoke(serviceClass, method.getName(), method, args);
    }

    private <T> T invoke(Class<?> serviceClass, String methodName, Method method, Object[] args) {
        // 优先从 ThreadLocal 获取服务名（由 RpcClientFactoryBean 设置）
        String serviceName = io.nebula.rpc.core.context.RpcContextHolder.getServiceName();
        
        // 如果 ThreadLocal 中没有，则从 @RpcClient 注解获取
        if (!org.springframework.util.StringUtils.hasText(serviceName)) {
            serviceName = getServiceName(serviceClass);
        }
        
        ServiceInstance instance;
        try {
            instance = selectServiceInstance(serviceName);
        } catch (ServiceDiscoveryException e) {
            throw new IllegalStateException("无法获取服务实例: " + serviceName, e);
        }

        if (instance == null) {
            throw new RpcNotDispatchedException("没有可用的服务实例: " + serviceName, null);
        }
        
        try {
            // 目标地址随本次请求传递，不改写共享 delegate 的状态，避免并发串地址
            if (delegateClient instanceof ConfigurableRpcClient configurable) {
                String target = resolveTargetAddress(delegateClient, instance);
                return method == null
                        ? configurable.callWithTarget(target, serviceClass, methodName, args)
                        : configurable.callWithTargetAndMethod(target, serviceClass, method, args);
            }
            // 非可配置客户端：无目标寻址能力，直接调用
            return method == null ? delegateClient.call(serviceClass, methodName, args)
                    : delegateClient.callWithMethod(serviceClass, method, args);

        } catch (RpcNotDispatchedException e) {
            throw e;
        } catch (Exception e) {
            log.error("RPC调用失败: serviceName={}, instance={}, method={}", 
                    serviceName, instance.getAddress(), methodName, e);
            throw new RuntimeException("RPC调用失败: " + e.getMessage(), e);
        }
    }
    
    @Override
    public <T> CompletableFuture<T> callAsync(Class<?> serviceClass, String methodName, Object... args) {
        return CompletableFuture.supplyAsync(() -> call(serviceClass, methodName, args), asyncExecutor);
    }
    
    @Override
    public <T> T createProxy(Class<T> serviceClass) {
        return (T) java.lang.reflect.Proxy.newProxyInstance(
                serviceClass.getClassLoader(),
                new Class<?>[]{serviceClass},
                (proxy, method, methodArgs) -> {
                    // 对于Object类的方法，直接调用
                    if (method.getDeclaringClass() == Object.class) {
                        return method.invoke(this, methodArgs);
                    }
                    
                    // RPC调用
                    return callWithMethod(serviceClass, method, methodArgs);
                }
        );
    }
    
    @Override
    public String getServiceAddress(String serviceName) {
        try {
            ServiceInstance instance = selectServiceInstance(serviceName);
            return instance != null ? instance.getAddress() : null;
        } catch (ServiceDiscoveryException e) {
            return null;
        }
    }
    
    @Override
    public void close() {
        try {
            if (delegateClient != null) {
                delegateClient.close();
            }
            
            // 清理缓存
            serviceCache.clear();
            
            log.info("ServiceDiscoveryRpcClient 已关闭");
        } catch (Exception e) {
            log.error("关闭 ServiceDiscoveryRpcClient 时发生异常", e);
        }
    }
    
    /**
     * 选择服务实例
     * 
     * @param serviceName 服务名称
     * @return 选中的服务实例，如果没有可用实例返回null
     */
    private ServiceInstance selectServiceInstance(String serviceName) throws ServiceDiscoveryException {
        try {
            // 从服务发现获取服务实例
            List<ServiceInstance> instances = serviceDiscovery.getInstances(serviceName, true);
            
            if (instances == null || instances.isEmpty()) {
                log.warn("没有找到可用的服务实例: {}", serviceName);
                return null;
            }
            
            // 更新缓存
            serviceCache.put(serviceName, instances);
            
            // 使用负载均衡器选择实例
            ServiceInstance selectedInstance = loadBalancer.choose(instances);
            
            if (selectedInstance != null) {
                log.debug("选择服务实例: serviceName={}, instance={}", 
                        serviceName, selectedInstance.getAddress());
            } else {
                log.warn("负载均衡器未能选择到服务实例: {}", serviceName);
            }
            
            return selectedInstance;
            
        } catch (ServiceDiscoveryException e) {
            log.error("获取服务实例失败: serviceName={}", serviceName, e);
            
            // 尝试使用缓存
            List<ServiceInstance> cachedInstances = serviceCache.get(serviceName);
            if (cachedInstances != null && !cachedInstances.isEmpty()) {
                log.info("使用缓存的服务实例: serviceName={}, count={}", 
                        serviceName, cachedInstances.size());
                return loadBalancer.choose(cachedInstances);
            }
            
            throw e;
        }
    }
    
    /**
     * 设置目标地址到委托客户端
     * 这里需要根据具体的RpcClient实现来设置目标地址
     * 
     * @param client RPC客户端
     * @param instance 服务实例
     */
    private String resolveTargetAddress(io.nebula.rpc.core.client.RpcClient client, ServiceInstance instance) {
        // GrpcRpcClient 从元数据获取 gRPC 端口
        try {
            Class<?> grpcClientClass = Class.forName("io.nebula.rpc.grpc.client.GrpcRpcClient");
            if (grpcClientClass.isInstance(client)) {
                String grpcAddress = buildGrpcAddress(instance);
                log.debug("gRPC 目标地址: {}", grpcAddress);
                return grpcAddress;
            }
        } catch (ClassNotFoundException e) {
            // gRPC 模块未引入，忽略
        }
        // 其他类型客户端使用 HTTP 地址
        return instance.getAddress();
    }
    
    /**
     * 构建 gRPC 地址（从元数据获取端口）
     * 
     * @param instance 服务实例
     * @return gRPC 地址（如：192.168.2.200:9081）
     */
    private String buildGrpcAddress(ServiceInstance instance) {
        String host = extractHost(instance.getAddress());
        
        // 优先从元数据获取 gRPC 端口（兼容 grpcPort 和 grpc.port 两种 key）
        Map<String, String> metadata = instance.getMetadata();
        if (metadata != null) {
            String grpcPort = metadata.getOrDefault("grpcPort", metadata.get("grpc.port"));
            if (grpcPort != null && !grpcPort.isEmpty() && !"-1".equals(grpcPort)) {
                log.debug("从元数据获取 gRPC 端口: host={}, grpcPort={}", host, grpcPort);
                return host + ":" + grpcPort;
            }
        }
        
        // ✅ 兜底：使用 HTTP 端口 + 1000
        int httpPort = extractPort(instance.getAddress());
        int grpcPort = httpPort + 1000;
        log.debug("使用默认规则计算 gRPC 端口: host={}, httpPort={}, grpcPort={}", 
                host, httpPort, grpcPort);
        return host + ":" + grpcPort;
    }
    
    /**
     * 提取主机地址
     */
    private String extractHost(String address) {
        // http://192.168.2.200:8081 → 192.168.2.200
        String host = address.replace("http://", "").replace("https://", "");
        if (host.contains(":")) {
            return host.substring(0, host.indexOf(":"));
        }
        return host;
    }
    
    /**
     * 提取端口号
     */
    private int extractPort(String address) {
        // http://192.168.2.200:8081 → 8081
        String host = address.replace("http://", "").replace("https://", "");
        if (host.contains(":")) {
            try {
                return Integer.parseInt(host.substring(host.indexOf(":") + 1));
            } catch (NumberFormatException e) {
                log.warn("无法解析端口号: {}", address);
            }
        }
        return 8080; // 默认端口
    }
    
    /**
     * 可配置的RPC客户端接口
     * 用于设置目标地址
     */
    public interface ConfigurableRpcClient extends io.nebula.rpc.core.client.RpcClient {
        /**
         * 设置目标地址
         *
         * @param address 目标地址
         */
        void setTargetAddress(String address);

        /**
         * 面向指定目标地址发起一次调用。
         * <p>
         * 默认实现同步 {@code setTargetAddress + call}，避免并发调用不同实例时共享可变 target 被互相覆盖
         * (导致请求打到错误实例)。无共享可变状态的实现(如 HTTP 用 per-request ThreadLocal)应重写为无锁版本。
         */
        default <T> T callWithTarget(String targetAddress, Class<?> serviceClass, String methodName, Object... args) {
            synchronized (this) {
                setTargetAddress(targetAddress);
                return call(serviceClass, methodName, args);
            }
        }

        /** 同时传递本次请求的目标和签名，默认保留原客户端的寻址逻辑。 */
        default <T> T callWithTargetAndMethod(String targetAddress, Class<?> serviceClass,
                                              Method method, Object... args) {
            return callWithTarget(targetAddress, serviceClass, method.getName(), args);
        }
    }
    
    /**
     * 获取服务实例缓存
     * 
     * @return 服务实例缓存
     */
    public ConcurrentHashMap<String, List<ServiceInstance>> getServiceCache() {
        return serviceCache;
    }
    
    /**
     * 刷新服务实例缓存
     * 
     * @param serviceName 服务名称
     */
    public void refreshServiceCache(String serviceName) {
        try {
            List<ServiceInstance> instances = serviceDiscovery.getInstances(serviceName, true);
            if (instances != null) {
                serviceCache.put(serviceName, instances);
                log.info("刷新服务实例缓存: serviceName={}, count={}", serviceName, instances.size());
            }
        } catch (ServiceDiscoveryException e) {
            log.error("刷新服务实例缓存失败: serviceName={}", serviceName, e);
        }
    }
    
    /**
     * 清理服务实例缓存
     * 
     * @param serviceName 服务名称
     */
    public void clearServiceCache(String serviceName) {
        serviceCache.remove(serviceName);
        log.info("清理服务实例缓存: serviceName={}", serviceName);
    }
    
    /**
     * 获取服务发现客户端
     * 
     * @return 服务发现客户端
     */
    public ServiceDiscovery getServiceDiscovery() {
        return serviceDiscovery;
    }
    
    /**
     * 获取负载均衡器
     * 
     * @return 负载均衡器
     */
    public LoadBalancer getLoadBalancer() {
        return loadBalancer;
    }
    
    /**
     * 从 @RpcClient 注解获取服务名
     * 
     * @param serviceClass 服务接口类
     * @return 服务名称(应用名,用于从 Nacos 获取服务实例)
     */
    private String getServiceName(Class<?> serviceClass) {
        io.nebula.rpc.core.annotation.RpcClient annotation = 
                serviceClass.getAnnotation(io.nebula.rpc.core.annotation.RpcClient.class);
        
        if (annotation != null) {
            // 优先使用 value 属性(应用名,用于服务发现)
            if (StringUtils.hasText(annotation.value())) {
                // 解析 Spring 占位符 (如 ${property:defaultValue})
                String originalValue = annotation.value();
                String resolvedValue = resolvePlaceholders(originalValue);
                return resolvedValue;
            }
            // 其次使用 name 属性(兼容旧版本)
            if (StringUtils.hasText(annotation.name())) {
                String originalName = annotation.name();
                String resolvedName = resolvePlaceholders(originalName);
                return resolvedName;
            }
        }     
        // 默认使用接口全限定名
        return serviceClass.getName();
    }
    
    /**
     * 解析配置占位符
     * 
     * @param value 可能包含占位符的值
     * @return 解析后的值
     */
    private String resolvePlaceholders(String value) {
        if (environment != null && StringUtils.hasText(value)) {
            try {
                return environment.resolvePlaceholders(value);
            } catch (Exception e) {
                log.warn("解析占位符失败，使用原始值: value={}, error={}", value, e.getMessage());
                return value;
            }
        }
        return value;
    }
}
