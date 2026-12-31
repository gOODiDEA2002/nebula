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
    private static final int MAX_GROUPS = 1024;
    private record ServiceKey(String service, String group, Set<InstanceKey> anonymous) {}
    private record InstanceKey(String cluster, String id, String ip, int port) {}

    private static final class Score {
        final InstanceKey key;
        final int weight;
        final int index;
        long current;

        Score(InstanceKey key, int weight, int index) {
            this.key = key;
            this.weight = weight;
            this.index = index;
        }
    }

    private static final class Group {
        volatile List<Score> scores = List.of();
        boolean sampleFirst;
        boolean retired;
        final ServiceKey key;
        final AccessOrder order;
        long accessed;

        Group(ServiceKey key, AccessOrder order) {
            this.key = key;
            this.order = order;
        }
    }

    // 每张顺序表独立保护所辖组的访问次序和分数。淘汰只比较各队首，所有组共用同一限额。
    private final class AccessOrder {
        private final LinkedHashSet<Group> entries = new LinkedHashSet<>();
        private Group oldest;

        void touch(Group group) {
            group.accessed = sequence.incrementAndGet();
            if (!entries.isEmpty() && entries.getLast() == group) return;
            entries.addLast(group);
            oldest = entries.getFirst();
        }

        synchronized void remove(Group group) {
            group.retired = true;
            entries.remove(group);
            oldest = entries.isEmpty() ? null : entries.getFirst();
        }
    }

    private final Map<ServiceKey, Group> rounds = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final AccessOrder[] orders = new AccessOrder[8];

    @Override
    public ServiceInstance choose(List<ServiceInstance> instances) {
        if (instances == null || instances.isEmpty()) return null;
        var service = instances.getFirst();
        String name = service.getServiceName();
        boolean anonymous = name == null || name.isBlank();
        Set<InstanceKey> members = anonymous ? new HashSet<>() : Set.of();
        var key = new ServiceKey(anonymous ? null : name, service.getGroupName(), members);
        if (!anonymous && instances instanceof RandomAccess) {
            Group group = rounds.get(key);
            if (group != null) {
                int selected = stable(group, instances);
                if (selected >= 0) return instances.get(selected);
            }
        }
        var nodes = new ArrayList<Score>(instances.size());
        int index = 0;
        for (ServiceInstance instance : instances) {
            boolean available = instance.isAvailable();
            if (anonymous || available) {
                var endpoint = new InstanceKey(instance.getClusterName(), instance.getInstanceId(),
                        instance.getIp(), instance.getPort());
                // 匿名池由全体成员决定，健康变化只影响本轮候选。
                if (anonymous) members.add(endpoint);
                if (available) nodes.add(new Score(endpoint, Math.max(1, (int) instance.getWeight()), index));
            }
            index++;
        }
        int selected = next(key, nodes);
        return selected < 0 ? null : instances.get(selected);
    }

    // 稳定列表复用组内分数。锁外只比较不可变的成员属性，锁内确认列表仍属当前组。
    private int stable(Group group, List<ServiceInstance> instances) {
        List<Score> scores = group.scores;
        if (scores.size() != instances.size()) return -1;
        long total = 0;
        for (int i = 0; i < scores.size(); i++) {
            Score score = scores.get(i);
            ServiceInstance node = instances.get(i);
            InstanceKey key = score.key;
            if (score.index != i || !node.isAvailable() || key.port != node.getPort()
                    || score.weight != Math.max(1, (int) node.getWeight())
                    || !Objects.equals(key.ip, node.getIp()) || !Objects.equals(key.id, node.getInstanceId())
                    || !Objects.equals(key.cluster, node.getClusterName())) return -1;
            total += score.weight;
        }
        synchronized (group.order) {
            if (scores != group.scores || group.retired) return -1;
            group.order.touch(group);
            return select(scores, false, false, total);
        }
    }

    private int next(ServiceKey key, List<Score> nodes) {
        if (nodes.size() <= 1) {
            synchronized (rounds) {
                Group removed = rounds.remove(key);
                if (removed != null) removed.order.remove(removed);
            }
            return nodes.isEmpty() ? -1 : nodes.getFirst().index;
        }
        while (true) {
            Group group = rounds.get(key);
            if (group == null) group = register(key);
            synchronized (group.order) {
                if (group.retired) continue;
                group.order.touch(group);
                int selected = advance(nodes, group.scores, group.sampleFirst);
                group.sampleFirst = false;
                group.scores = nodes;
                return selected;
            }
        }
    }

    private Group register(ServiceKey key) {
        synchronized (rounds) {
            Group group = rounds.get(key);
            if (group != null) return group;
            int slot = key.hashCode() & (orders.length - 1);
            if (orders[slot] == null) orders[slot] = new AccessOrder();
            group = new Group(key, orders[slot]);
            if (rounds.size() == MAX_GROUPS) {
                evictOldest();
                group.sampleFirst = true;
            }
            synchronized (group.order) { group.order.touch(group); }
            rounds.put(key, group);
            return group;
        }
    }

    // 注册时只同时持有注册锁和一个顺序表锁。并发访问只会让队首变新，移除前复核候选。
    private void evictOldest() {
        while (true) {
            Group victim = null;
            long time = 0;
            for (AccessOrder order : orders) {
                if (order == null) continue;
                synchronized (order) {
                    Group candidate = order.oldest;
                    if (candidate != null && (victim == null || candidate.accessed - time < 0)) {
                        victim = candidate;
                        time = candidate.accessed;
                    }
                }
            }
            synchronized (victim.order) {
                if (victim.order.oldest != victim || victim.accessed != time) continue;
                rounds.remove(victim.key);
                victim.order.remove(victim);
                return;
            }
        }
    }

    long ticket(long total) {
        return ThreadLocalRandom.current().nextLong(total);
    }

    private int advance(List<Score> nodes, List<Score> last, boolean sampleFirst) {
        boolean weightsChanged = false;
        long total = 0;
        Map<InstanceKey, Score> byKey = null;
        for (int i = 0; i < nodes.size(); i++) {
            Score score = nodes.get(i);
            Score previous = i < last.size() ? last.get(i) : null;
            // 成员及顺序稳定时直接比较同一位置，只有变动时才为旧分数建索引。
            if (!last.isEmpty() && (previous == null || !previous.key.equals(score.key))) {
                if (byKey == null) {
                    byKey = HashMap.newHashMap(last.size());
                    for (Score prior : last) byKey.put(prior.key, prior);
                }
                previous = byKey.get(score.key);
            }
            if (previous != null) {
                weightsChanged |= previous.weight != score.weight;
                score.current = previous.current;
            }
            total += score.weight;
        }
        // 只有持续在线的节点改权时才重置。成员减少后历史分差最多保留一轮的额度。
        return select(nodes, weightsChanged, sampleFirst, total);
    }

    private int select(List<Score> nodes, boolean weightsChanged, boolean sampleFirst, long total) {
        Score winner = null;
        for (Score score : nodes) {
            score.current = score.weight + (weightsChanged ? 0L : Math.clamp(score.current, -total, total));
            if (winner == null || score.current > winner.current) winner = score;
        }
        if (sampleFirst) {
            long remaining = ticket(total);
            for (Score score : nodes) {
                remaining -= score.weight;
                if (remaining < 0) {
                    winner = score;
                    break;
                }
            }
        }
        winner.current -= total;
        return winner.index;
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
