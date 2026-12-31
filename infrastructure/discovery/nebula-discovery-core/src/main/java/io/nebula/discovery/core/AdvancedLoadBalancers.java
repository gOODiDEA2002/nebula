package io.nebula.discovery.core;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 高级负载均衡器实现
 */

/**
 * 加权轮询负载均衡器
 */
class WeightedRoundRobinLoadBalancer implements LoadBalancer {
    private record ServiceKey(String service, String group) {}
    private record InstanceKey(String cluster, String id, String ip, int port) {}
    private record Round(Map<InstanceKey, Score> nodes, int selected) {}

    private static final class Score {
        final int weight;
        final int index;
        long current;

        Score(int weight, int index) {
            this.weight = weight;
            this.index = index;
        }
    }

    private final Map<ServiceKey, Round> rounds = new ConcurrentHashMap<>();

    @Override
    public ServiceInstance choose(List<ServiceInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return null;
        }
        var service = instances.getFirst();
        var key = new ServiceKey(service.getServiceName(), service.getGroupName());
        if (instances.size() == 1) {
            rounds.remove(key);
            return service.isAvailable() ? service : null;
        }
        // 同一服务的加权、选中和扣减必须一起完成。只保留本轮可用实例的进度。
        Round result = rounds.compute(key, (ignored, last) -> nextRound(instances, last));
        return result == null ? null : instances.get(result.selected());
    }

    private Round nextRound(List<ServiceInstance> instances, Round last) {
        // 只保存当轮的数值和位置，注册中心可原地修改实例。
        var nodes = LinkedHashMap.<InstanceKey, Score>newLinkedHashMap(instances.size());
        boolean weightsChanged = false;
        long total = 0;
        int index = 0;
        for (ServiceInstance instance : instances) {
            if (instance.isAvailable()) {
                var key = new InstanceKey(instance.getClusterName(), instance.getInstanceId(),
                        instance.getIp(), instance.getPort());
                var score = new Score(Math.max(1, (int) instance.getWeight()), index);
                Score previous = last == null ? null : last.nodes.get(key);
                if (previous != null) {
                    weightsChanged |= previous.weight != score.weight;
                    score.current = previous.current;
                }
                total += score.weight;
                nodes.put(key, score);
            }
            index++;
        }
        if (nodes.isEmpty()) return null;
        // 只有持续在线的节点改权时才重置。成员减少后历史分差最多保留一轮的额度。
        boolean reset = weightsChanged || nodes.size() == 1;
        Score winner = null;
        for (Score score : nodes.values()) {
            score.current = score.weight + (reset ? 0L : Math.clamp(score.current, -total, total));
            if (winner == null || score.current > winner.current) winner = score;
        }
        winner.current -= total;
        return new Round(nodes, winner.index);
    }
}

/**
 * 最少活跃调用负载均衡器
 */
class LeastActiveLoadBalancer implements LoadBalancer {
    private final Map<String, AtomicLong> activeCounts = new ConcurrentHashMap<>();
    
    @Override
    public ServiceInstance choose(List<ServiceInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return null;
        }
        
        // 过滤出可用实例
        List<ServiceInstance> availableInstances = instances.stream()
                .filter(ServiceInstance::isAvailable)
                .toList();
        
        if (availableInstances.isEmpty()) {
            return null;
        }
        
        if (availableInstances.size() == 1) {
            return availableInstances.get(0);
        }
        
        // 找到活跃调用数最少的实例
        ServiceInstance leastActiveInstance = null;
        long leastActive = Long.MAX_VALUE;
        
        for (ServiceInstance instance : availableInstances) {
            String key = instance.getUri();
            long activeCount = activeCounts.computeIfAbsent(key, k -> new AtomicLong(0)).get();
            
            if (activeCount < leastActive) {
                leastActive = activeCount;
                leastActiveInstance = instance;
            } else if (activeCount == leastActive && leastActiveInstance != null) {
                // 如果活跃数相同，基于权重随机选择
                if (ThreadLocalRandom.current().nextDouble() * 
                    (instance.getWeight() + leastActiveInstance.getWeight()) < instance.getWeight()) {
                    leastActiveInstance = instance;
                }
            }
        }
        
        // 增加选中实例的活跃计数
        if (leastActiveInstance != null) {
            activeCounts.get(leastActiveInstance.getUri()).incrementAndGet();
        }
        
        return leastActiveInstance;
    }
    
    /**
     * 调用完成后减少活跃计数
     * 
     * @param instance 服务实例
     */
    public void completeCall(ServiceInstance instance) {
        if (instance != null) {
            activeCounts.computeIfAbsent(instance.getUri(), k -> new AtomicLong(0)).decrementAndGet();
        }
    }
}

/**
 * 一致性哈希负载均衡器
 */
class ConsistentHashLoadBalancer implements LoadBalancer {
    private final int virtualNodes = 160; // 虚拟节点数
    private final TreeMap<Long, ServiceInstance> hashRing = new TreeMap<>();
    private volatile List<ServiceInstance> lastInstances = new ArrayList<>();
    
    @Override
    public ServiceInstance choose(List<ServiceInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return null;
        }
        
        // 过滤出可用实例
        List<ServiceInstance> availableInstances = instances.stream()
                .filter(ServiceInstance::isAvailable)
                .toList();
        
        if (availableInstances.isEmpty()) {
            return null;
        }
        
        if (availableInstances.size() == 1) {
            return availableInstances.get(0);
        }
        
        // 如果实例列表发生变化，重建哈希环
        if (!availableInstances.equals(lastInstances)) {
            buildHashRing(availableInstances);
            lastInstances = new ArrayList<>(availableInstances);
        }
        
        return chooseFromHashRing();
    }
    
    @Override
    public ServiceInstance choose(List<ServiceInstance> instances, LoadBalanceContext context) {
        if (instances == null || instances.isEmpty()) {
            return null;
        }
        
        // 过滤出可用实例
        List<ServiceInstance> availableInstances = instances.stream()
                .filter(ServiceInstance::isAvailable)
                .toList();
        
        if (availableInstances.isEmpty()) {
            return null;
        }
        
        if (availableInstances.size() == 1) {
            return availableInstances.get(0);
        }
        
        // 如果实例列表发生变化，重建哈希环
        if (!availableInstances.equals(lastInstances)) {
            buildHashRing(availableInstances);
            lastInstances = new ArrayList<>(availableInstances);
        }
        
        return chooseFromHashRing(context);
    }
    
    private void buildHashRing(List<ServiceInstance> instances) {
        hashRing.clear();
        
        for (ServiceInstance instance : instances) {
            for (int i = 0; i < virtualNodes; i++) {
                String virtualNodeKey = instance.getUri() + "#" + i;
                long hash = hash(virtualNodeKey);
                hashRing.put(hash, instance);
            }
        }
    }
    
    private ServiceInstance chooseFromHashRing() {
        // 使用随机键进行选择
        String randomKey = "random#" + ThreadLocalRandom.current().nextLong();
        return chooseFromHashRing(randomKey);
    }
    
    private ServiceInstance chooseFromHashRing(LoadBalanceContext context) {
        // 使用请求ID或用户ID作为哈希键
        String hashKey = context.getRequestId();
        if (hashKey == null || hashKey.isEmpty()) {
            hashKey = context.getUserId();
        }
        if (hashKey == null || hashKey.isEmpty()) {
            hashKey = "random#" + ThreadLocalRandom.current().nextLong();
        }
        
        return chooseFromHashRing(hashKey);
    }
    
    private ServiceInstance chooseFromHashRing(String key) {
        if (hashRing.isEmpty()) {
            return null;
        }
        
        long hash = hash(key);
        
        // 找到第一个大于等于该哈希值的节点
        Map.Entry<Long, ServiceInstance> entry = hashRing.ceilingEntry(hash);
        
        // 如果没有找到，选择第一个节点（形成环）
        if (entry == null) {
            entry = hashRing.firstEntry();
        }
        
        return entry.getValue();
    }
    
    private long hash(String key) {
        // 简单的哈希函数，实际项目中可以使用更好的哈希算法如MurmurHash
        return key.hashCode() & 0x7fffffffL;
    }
}

/**
 * 最快响应负载均衡器
 */
class FastestResponseLoadBalancer implements LoadBalancer {
    private final Map<String, AtomicLong> responseTimes = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> callCounts = new ConcurrentHashMap<>();
    
    @Override
    public ServiceInstance choose(List<ServiceInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return null;
        }
        
        // 过滤出可用实例
        List<ServiceInstance> availableInstances = instances.stream()
                .filter(ServiceInstance::isAvailable)
                .toList();
        
        if (availableInstances.isEmpty()) {
            return null;
        }
        
        if (availableInstances.size() == 1) {
            return availableInstances.get(0);
        }
        
        // 找到平均响应时间最短的实例
        ServiceInstance fastestInstance = null;
        long shortestAvgResponseTime = Long.MAX_VALUE;
        
        for (ServiceInstance instance : availableInstances) {
            String key = instance.getUri();
            long totalResponseTime = responseTimes.computeIfAbsent(key, k -> new AtomicLong(0)).get();
            long totalCalls = callCounts.computeIfAbsent(key, k -> new AtomicLong(0)).get();
            
            long avgResponseTime;
            if (totalCalls == 0) {
                // 如果没有调用历史，给个默认值，优先选择
                avgResponseTime = 1;
            } else {
                avgResponseTime = totalResponseTime / totalCalls;
            }
            
            if (avgResponseTime < shortestAvgResponseTime) {
                shortestAvgResponseTime = avgResponseTime;
                fastestInstance = instance;
            } else if (avgResponseTime == shortestAvgResponseTime && fastestInstance != null) {
                // 如果响应时间相同，基于权重随机选择
                if (ThreadLocalRandom.current().nextDouble() * 
                    (instance.getWeight() + fastestInstance.getWeight()) < instance.getWeight()) {
                    fastestInstance = instance;
                }
            }
        }
        
        return fastestInstance;
    }
    
    /**
     * 记录调用响应时间
     * 
     * @param instance 服务实例
     * @param responseTime 响应时间（毫秒）
     */
    public void recordResponseTime(ServiceInstance instance, long responseTime) {
        if (instance != null && responseTime > 0) {
            String key = instance.getUri();
            responseTimes.computeIfAbsent(key, k -> new AtomicLong(0)).addAndGet(responseTime);
            callCounts.computeIfAbsent(key, k -> new AtomicLong(0)).incrementAndGet();
        }
    }
    
    /**
     * 获取平均响应时间
     * 
     * @param instance 服务实例
     * @return 平均响应时间，没有数据返回-1
     */
    public long getAverageResponseTime(ServiceInstance instance) {
        if (instance == null) {
            return -1;
        }
        
        String key = instance.getUri();
        long totalResponseTime = responseTimes.getOrDefault(key, new AtomicLong(0)).get();
        long totalCalls = callCounts.getOrDefault(key, new AtomicLong(0)).get();
        
        return totalCalls > 0 ? totalResponseTime / totalCalls : -1;
    }
}
