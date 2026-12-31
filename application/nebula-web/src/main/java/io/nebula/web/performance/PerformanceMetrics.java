package io.nebula.web.performance;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 性能指标数据类
 * 
 * @author nebula
 */
public class PerformanceMetrics {
    public static final int DEFAULT_MAX_PATH_COUNT = 1024;
    static final String UNKNOWN = "UNKNOWN";
    private static final String OTHER = "OTHER";

    private final int templateLimit;
    private int templateCount;
    private long generation;

    public PerformanceMetrics() {
        this(DEFAULT_MAX_PATH_COUNT);
    }

    public PerformanceMetrics(int maxPathCount) {
        if (maxPathCount < 2) {
            throw new IllegalArgumentException("nebula.web.performance.max-path-count 至少为 2");
        }
        this.templateLimit = maxPathCount - 2;
    }
    
    /**
     * 请求总数
     */
    private volatile long totalRequests = 0;
    
    /**
     * 成功请求数
     */
    private volatile long successfulRequests = 0;
    
    /**
     * 失败请求数
     */
    private volatile long failedRequests = 0;
    
    /**
     * 总响应时间（毫秒）
     */
    private volatile long totalResponseTime = 0;
    
    /**
     * 最小响应时间（毫秒）
     */
    private volatile long minResponseTime = Long.MAX_VALUE;
    
    /**
     * 最大响应时间（毫秒）
     */
    private volatile long maxResponseTime = 0;
    
    /**
     * 慢请求数量
     */
    private volatile long slowRequestCount = 0;
    
    /**
     * 活跃请求数
     */
    private volatile long activeRequests = 0;
    
    /**
     * 各状态码的请求数量
     */
    private final Map<Integer, Long> statusCounts = new ConcurrentHashMap<>();
    
    /**
     * 各 API 路径的请求数量
     */
    private final Map<String, Long> pathCounts = new ConcurrentHashMap<>();
    
    /**
     * 最后更新时间
     */
    private volatile LocalDateTime lastUpdateTime = LocalDateTime.now();
    
    public synchronized void incrementTotalRequests() {
        totalRequests++;
    }
    
    public synchronized void incrementSuccessfulRequests() {
        successfulRequests++;
    }
    
    public synchronized void incrementFailedRequests() {
        failedRequests++;
    }
    
    public synchronized void addResponseTime(long responseTime) {
        totalResponseTime += responseTime;
        if (responseTime < minResponseTime) {
            minResponseTime = responseTime;
        }
        if (responseTime > maxResponseTime) {
            maxResponseTime = responseTime;
        }
    }
    
    public synchronized void incrementSlowRequestCount() {
        slowRequestCount++;
    }
    
    public synchronized void incrementActiveRequests() {
        activeRequests++;
    }
    
    public synchronized void decrementActiveRequests() {
        if (activeRequests > 0) {
            activeRequests--;
        }
    }
    
    public synchronized void incrementStatusCount(int statusCode) {
        statusCounts.merge(statusCode, 1L, Long::sum);
    }
    
    public synchronized void incrementPathCount(String path) {
        if (path == null || path.isBlank()) {
            path = UNKNOWN;
        }
        if (!UNKNOWN.equals(path) && !OTHER.equals(path) && !pathCounts.containsKey(path)) {
            if (templateCount >= templateLimit) {
                path = OTHER;
            } else {
                templateCount++;
            }
        }
        pathCounts.merge(path, 1L, Long::sum);
    }

    synchronized long beginRequest(String path) {
        totalRequests++;
        activeRequests++;
        incrementPathCount(path);
        return generation;
    }

    synchronized void finishRequest(Object requestGeneration, int status, long elapsed, boolean slow) {
        // reset 前已开始的请求不再计入新一轮指标。
        if (requestGeneration instanceof Long value && value != generation) {
            return;
        }
        decrementActiveRequests();
        addResponseTime(elapsed);
        incrementStatusCount(status);
        if (status >= 200 && status < 400) {
            successfulRequests++;
        } else {
            failedRequests++;
        }
        if (slow) {
            slowRequestCount++;
        }
        updateLastUpdateTime();
    }
    
    public synchronized void updateLastUpdateTime() {
        lastUpdateTime = LocalDateTime.now();
    }

    /**
     * 重置全部指标（供 /performance/reset 端点真实生效）。
     */
    public synchronized void reset() {
        totalRequests = 0;
        successfulRequests = 0;
        failedRequests = 0;
        totalResponseTime = 0;
        minResponseTime = Long.MAX_VALUE;
        maxResponseTime = 0;
        slowRequestCount = 0;
        activeRequests = 0;
        statusCounts.clear();
        pathCounts.clear();
        templateCount = 0;
        generation++;
        lastUpdateTime = LocalDateTime.now();
    }
    
    /**
     * 获取平均响应时间
     */
    public double getAverageResponseTime() {
        return totalRequests > 0 ? (double) totalResponseTime / totalRequests : 0;
    }
    
    /**
     * 获取成功率
     */
    public double getSuccessRate() {
        return totalRequests > 0 ? (double) successfulRequests / totalRequests * 100 : 0;
    }
    
    /**
     * 获取失败率
     */
    public double getFailureRate() {
        return totalRequests > 0 ? (double) failedRequests / totalRequests * 100 : 0;
    }
    
    // Getters
    public long getTotalRequests() { return totalRequests; }
    public long getSuccessfulRequests() { return successfulRequests; }
    public long getFailedRequests() { return failedRequests; }
    public long getTotalResponseTime() { return totalResponseTime; }
    public long getMinResponseTime() { return minResponseTime == Long.MAX_VALUE ? 0 : minResponseTime; }
    public long getMaxResponseTime() { return maxResponseTime; }
    public long getSlowRequestCount() { return slowRequestCount; }
    public long getActiveRequests() { return activeRequests; }
    public Map<Integer, Long> getStatusCounts() { return new ConcurrentHashMap<>(statusCounts); }
    public Map<String, Long> getPathCounts() { return new ConcurrentHashMap<>(pathCounts); }
    public LocalDateTime getLastUpdateTime() { return lastUpdateTime; }
}
