package io.nebula.discovery.nacos.util;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * 网络工具类测试
 * 
 * 测试目的: 验证网络地址首选配置和网络接口过滤功能
 */
class NetworkUtilsTest {
    
    @Test
    void testGetLocalHost() {
        // 测试获取本机IP地址
        String localHost = NetworkUtils.getLocalHost();
        
        // 验证不为空且不是默认地址
        assertThat(localHost).isNotEqualTo("0.0.0.0");
        
        assertThat(localHost).matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }
    
    @Test
    void testGetLocalHostWithPreferredNetworks() {
        // 注意：这个测试可能会因为实际网络环境而有不同的结果
        
        // 常见的内网IP段
        List<String> preferredNetworks = Arrays.asList("192.168.", "10.", "172.16.");
        
        String localHost = NetworkUtils.getLocalHost(preferredNetworks, null);
        
        assertThat(localHost).matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }
    
    @Test
    void testGetLocalHostWithIgnoredInterfaces() {
        // 测试忽略某些网络接口
        List<String> ignoredInterfaces = Arrays.asList("docker", "veth", "br-");
        
        String localHost = NetworkUtils.getLocalHost(null, ignoredInterfaces);
        
        assertThat(localHost).matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }
    
    @Test
    void testGetLocalHostWithPreferredNetworksAndIgnoredInterfaces() {
        // 测试同时使用首选网络和忽略接口
        List<String> preferredNetworks = Arrays.asList("192.168.");
        List<String> ignoredInterfaces = Arrays.asList("docker", "veth");
        
        String localHost = NetworkUtils.getLocalHost(preferredNetworks, ignoredInterfaces);
        
        assertThat(localHost).matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }
    
    @Test
    void testGetLocalHostWithEmptyPreferredNetworks() {
        // 测试空的首选网络列表
        String localHost = NetworkUtils.getLocalHost(Collections.emptyList(), null);
        
        assertThat(localHost).matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }
    
    @Test
    void testGetLocalHostWithEmptyIgnoredInterfaces() {
        // 测试空的忽略接口列表
        String localHost = NetworkUtils.getLocalHost(null, Collections.emptyList());
        
        assertThat(localHost).matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }
    
    @Test
    void testMultipleCallsConsistency() {
        // 测试多次调用的一致性
        String localHost1 = NetworkUtils.getLocalHost();
        String localHost2 = NetworkUtils.getLocalHost();
        String localHost3 = NetworkUtils.getLocalHost();
        
        // 多次调用应该返回相同的结果
        assertThat(localHost1).isEqualTo(localHost2);
        assertThat(localHost2).isEqualTo(localHost3);
    }
    
    @Test
    void testPreferredNetworkPriority() {
        // 设置一个通常不会匹配的首选网络
        List<String> preferredNetworks = Arrays.asList("240.240.");
        String localHost = NetworkUtils.getLocalHost(preferredNetworks, null);
        
        assertThat(localHost).matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }
    
    @Test
    void testGetLocalHostIsValidIPFormat() {
        // 测试返回值是有效的IPv4格式
        String localHost = NetworkUtils.getLocalHost();
        
        // 分割成4个部分
        String[] parts = localHost.split("\\.");
        
        assertThat(parts)
                .as("IP address should have 4 parts")
                .hasSize(4);
        
        // 验证每个部分都是有效的数字
        for (String part : parts) {
            int value = Integer.parseInt(part);
            assertThat(value)
                    .as("Each part of IP should be between 0 and 255")
                    .isBetween(0, 255);
        }
    }
}

