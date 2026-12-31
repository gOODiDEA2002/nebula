package io.nebula.discovery.core;

import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 健康检查器接口
 * 用于检查服务实例的健康状态
 */
public interface HealthChecker {
    
    /**
     * 检查服务实例是否健康
     * 
     * @param instance 服务实例
     * @return 健康检查结果
     */
    HealthCheckResult check(ServiceInstance instance);
    
    /**
     * 异步检查服务实例是否健康
     * 
     * @param instance 服务实例
     * @return 健康检查结果的CompletableFuture
     */
    default CompletableFuture<HealthCheckResult> checkAsync(ServiceInstance instance) {
        return CompletableFuture.supplyAsync(() -> check(instance));
    }
    
    /**
     * 获取健康检查类型
     * 
     * @return 健康检查类型
     */
    HealthCheckType getType();
    
    /**
     * 获取检查超时时间（毫秒）
     * 
     * @return 超时时间
     */
    default long getTimeout() {
        return 5000; // 默认5秒
    }
}

/**
 * 健康检查结果
 */
class HealthCheckResult {
    private final boolean healthy;
    private final String message;
    private final long responseTime;
    private final long timestamp;
    private final Throwable exception;
    
    private HealthCheckResult(boolean healthy, String message, long responseTime, Throwable exception) {
        this.healthy = healthy;
        this.message = message;
        this.responseTime = responseTime;
        this.timestamp = System.currentTimeMillis();
        this.exception = exception;
    }
    
    /**
     * 创建健康的检查结果
     * 
     * @param message 消息
     * @param responseTime 响应时间
     * @return 健康检查结果
     */
    public static HealthCheckResult healthy(String message, long responseTime) {
        return new HealthCheckResult(true, message, responseTime, null);
    }
    
    /**
     * 创建不健康的检查结果
     * 
     * @param message 消息
     * @param responseTime 响应时间
     * @return 健康检查结果
     */
    public static HealthCheckResult unhealthy(String message, long responseTime) {
        return new HealthCheckResult(false, message, responseTime, null);
    }
    
    /**
     * 创建异常的检查结果
     * 
     * @param message 消息
     * @param exception 异常
     * @return 健康检查结果
     */
    public static HealthCheckResult exception(String message, Throwable exception) {
        return new HealthCheckResult(false, message, -1, exception);
    }
    
    public boolean isHealthy() { return healthy; }
    public String getMessage() { return message; }
    public long getResponseTime() { return responseTime; }
    public long getTimestamp() { return timestamp; }
    public Throwable getException() { return exception; }
}

/**
 * 健康检查类型
 */
enum HealthCheckType {
    /**
     * HTTP检查
     */
    HTTP("http"),
    
    /**
     * HTTPS检查
     */
    HTTPS("https"),
    
    /**
     * TCP检查
     */
    TCP("tcp"),
    
    /**
     * MySQL检查
     */
    MYSQL("mysql"),
    
    /**
     * Redis检查
     */
    REDIS("redis"),
    
    /**
     * 自定义检查
     */
    CUSTOM("custom");
    
    private final String name;
    
    HealthCheckType(String name) {
        this.name = name;
    }
    
    public String getName() {
        return name;
    }
}

/**
 * HTTP健康检查器实现
 */
class HttpHealthChecker implements HealthChecker {
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final String healthPath;
    private final long timeout;

    public HttpHealthChecker(String healthPath, long timeout) {
        this.healthPath = healthPath == null || healthPath.isBlank() ? "/health" : healthPath;
        this.timeout = timeout > 0 ? timeout : HealthChecker.super.getTimeout();
    }

    @Override
    public HealthCheckResult check(ServiceInstance instance) {
        long started = System.nanoTime();
        try {
            HttpRequest request = HttpRequest.newBuilder(address(instance))
                    .timeout(Duration.ofMillis(timeout)).GET().build();
            HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            // 只检查状态码，无须等响应正文接收完毕。
            try (InputStream ignored = response.body()) {
                int status = response.statusCode();
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                return status >= 200 && status < 300
                        ? HealthCheckResult.healthy("HTTP " + status, elapsed)
                        : HealthCheckResult.unhealthy("HTTP " + status, elapsed);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return HealthCheckResult.exception("HTTP health check interrupted", e);
        } catch (Exception e) {
            return HealthCheckResult.exception("HTTP health check failed: " + e.getMessage(), e);
        }
    }

    private URI address(ServiceInstance instance) throws URISyntaxException {
        String scheme = instance.getProtocol();
        if (scheme == null || scheme.isBlank()) {
            scheme = "http";
        }
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("健康检查只支持 HTTP 和 HTTPS");
        }
        int port = instance.getPort();
        if (port <= 0 || port > 65535 || instance.getIp() == null || instance.getIp().isBlank()) {
            throw new IllegalArgumentException("实例地址或端口无效");
        }
        URI host = new URI(scheme, null, instance.getIp(), port, null, null, null);
        URI path = new URI(healthPath);
        if (host.getHost() == null || host.getPort() != port || host.getUserInfo() != null
                || !host.getRawPath().isEmpty() || !healthPath.startsWith("/") || healthPath.startsWith("//")
                || path.getRawFragment() != null) {
            throw new IllegalArgumentException("健康检查目标无效");
        }
        return host.resolve(path);
    }

    @Override
    public HealthCheckType getType() {
        return HealthCheckType.HTTP;
    }
    
    @Override
    public long getTimeout() {
        return timeout;
    }
}

/**
 * TCP健康检查器实现
 */
class TcpHealthChecker implements HealthChecker {
    private final long timeout;
    
    public TcpHealthChecker(long timeout) {
        this.timeout = timeout;
    }
    
    @Override
    public HealthCheckResult check(ServiceInstance instance) {
        long startTime = System.currentTimeMillis();
        
        try {
            // 使用Socket连接检查TCP端口是否可达
            java.net.Socket socket = new java.net.Socket();
            socket.connect(new java.net.InetSocketAddress(instance.getIp(), instance.getPort()), 
                          (int) timeout);
            socket.close();
            
            long responseTime = System.currentTimeMillis() - startTime;
            return HealthCheckResult.healthy("TCP connection successful", responseTime);
            
        } catch (Exception e) {
            long responseTime = System.currentTimeMillis() - startTime;
            return HealthCheckResult.exception("TCP connection failed: " + e.getMessage(), e);
        }
    }
    
    @Override
    public HealthCheckType getType() {
        return HealthCheckType.TCP;
    }
    
    @Override
    public long getTimeout() {
        return timeout;
    }
}
