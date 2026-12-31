package io.nebula.discovery.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * 负载均衡器接口
 * 用于在多个服务实例中选择一个进行调用
 */
public interface LoadBalancer {
    
    /**
     * 从服务实例列表中选择一个实例
     * 
     * @param instances 服务实例列表
     * @return 选中的服务实例，如果没有可用实例返回null
     */
    ServiceInstance choose(List<ServiceInstance> instances);
    
    /**
     * 从服务实例列表中选择一个实例（带上下文）
     * 
     * @param instances 服务实例列表
     * @param context 选择上下文（可包含请求信息、用户信息等）
     * @return 选中的服务实例，如果没有可用实例返回null
     */
    default ServiceInstance choose(List<ServiceInstance> instances, LoadBalanceContext context) {
        return choose(instances);
    }
}



/**
 * 负载均衡上下文
 * 包含选择实例时需要的上下文信息
 */
class LoadBalanceContext {
    private final String requestId;
    private final String userId;
    private final String clientIp;
    private final Object request;
    
    public LoadBalanceContext(String requestId, String userId, String clientIp, Object request) {
        this.requestId = requestId;
        this.userId = userId;
        this.clientIp = clientIp;
        this.request = request;
    }
    
    public String getRequestId() { return requestId; }
    public String getUserId() { return userId; }
    public String getClientIp() { return clientIp; }
    public Object getRequest() { return request; }
}

/**
 * 轮询负载均衡器实现
 */
class RoundRobinLoadBalancer implements LoadBalancer {
    private static final int MAX_GROUPS = 1024;
    private final LinkedHashMap<ServiceKey, Cursor> cursors = new LinkedHashMap<>(16, 0.75f, true);

    int firstIndex(int size) {
        return ThreadLocalRandom.current().nextInt(size);
    }

    private record Endpoint(String id, String cluster, String ip, int port) {
        static Endpoint of(ServiceInstance instance) {
            return new Endpoint(instance.getInstanceId(), instance.getClusterName(), instance.getIp(), instance.getPort());
        }
    }

    private record Cursor(List<Endpoint> order, int next) {
        boolean matches(List<ServiceInstance> available) {
            if (order.size() != available.size()) return false;
            for (int i = 0; i < order.size(); i++) {
                var key = order.get(i);
                var node = available.get(i);
                if (key.port != node.getPort() || !Objects.equals(key.ip, node.getIp())
                        || !Objects.equals(key.id, node.getInstanceId())
                        || !Objects.equals(key.cluster, node.getClusterName())) return false;
            }
            return true;
        }
    }

    private record ServiceKey(String name, String group, Set<Endpoint> anonymous) {
        static ServiceKey of(List<ServiceInstance> instances) {
            ServiceInstance first = instances.getFirst();
            String name = first.getServiceName();
            String group = first.getGroupName();
            if (name != null && !name.isBlank()) {
                return new ServiceKey(name, group, Set.of());
            }
            // 手工组装的列表可能没有服务名。地址集合不随排序和健康状态改变。
            Set<Endpoint> endpoints = instances.stream()
                    .map(Endpoint::of)
                    .collect(Collectors.toUnmodifiableSet());
            return new ServiceKey(null, group, endpoints);
        }
    }

    @Override
    public ServiceInstance choose(List<ServiceInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return null;
        }
        List<ServiceInstance> available = instances.stream().filter(ServiceInstance::isAvailable).toList();
        return available.isEmpty() ? null : next(ServiceKey.of(instances), available);
    }

    private synchronized ServiceInstance next(ServiceKey key, List<ServiceInstance> available) {
        Cursor cursor = cursors.get(key);
        ServiceInstance selected;
        if (cursor != null && cursor.matches(available)) {
            selected = available.get(cursor.next);
        } else {
            // 保留在线节点的顺序，下一候选下线时顺延。新节点按首次出现顺序追加。
            var nodes = LinkedHashMap.<Endpoint, ServiceInstance>newLinkedHashMap(available.size());
            for (var node : available) nodes.put(Endpoint.of(node), node);
            var order = new ArrayList<Endpoint>(nodes.size());
            var added = new LinkedHashSet<>(nodes.keySet());
            int next = -1;
            if (cursor != null) {
                for (int i = 0; i < cursor.order.size(); i++) {
                    Endpoint endpoint = cursor.order.get(i);
                    if (added.remove(endpoint)) {
                        if (i >= cursor.next && next < 0) next = order.size();
                        order.add(endpoint);
                    }
                }
            }
            order.addAll(added);
            if (cursor == null && cursors.size() == MAX_GROUPS) {
                next = firstIndex(order.size());
                cursors.pollFirstEntry();
            }
            cursor = new Cursor(order, Math.max(0, next));
            Endpoint target = order.get(cursor.next);
            selected = nodes.get(target);
        }
        cursors.put(key, new Cursor(cursor.order, (cursor.next + 1) % cursor.order.size()));
        return selected;
    }
}

/**
 * 随机负载均衡器实现
 */
class RandomLoadBalancer implements LoadBalancer {
    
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
        
        int index = ThreadLocalRandom.current().nextInt(availableInstances.size());
        return availableInstances.get(index);
    }
}

/**
 * 加权随机负载均衡器实现
 */
class WeightedRandomLoadBalancer implements LoadBalancer {
    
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
        
        // 计算总权重
        double totalWeight = availableInstances.stream()
                .mapToDouble(ServiceInstance::getWeight)
                .sum();
        
        if (totalWeight <= 0) {
            // 如果没有权重信息，使用随机选择
            int index = ThreadLocalRandom.current().nextInt(availableInstances.size());
            return availableInstances.get(index);
        }
        
        // 生成随机数
        double random = ThreadLocalRandom.current().nextDouble(totalWeight);
        
        // 选择实例
        double currentWeight = 0;
        for (ServiceInstance instance : availableInstances) {
            currentWeight += instance.getWeight();
            if (random <= currentWeight) {
                return instance;
            }
        }
        
        // 兜底返回最后一个实例
        return availableInstances.get(availableInstances.size() - 1);
    }
}
