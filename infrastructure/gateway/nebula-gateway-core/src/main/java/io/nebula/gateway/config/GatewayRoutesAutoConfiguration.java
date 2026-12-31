package io.nebula.gateway.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.handler.predicate.PredicateDefinition;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 网关路由和 CORS 自动配置
 * <p>
 * 将 nebula.gateway 的配置转换为 Spring Cloud Gateway 配置。
 * 服务发现场景统一使用 lb:// 协议交由 Spring Cloud LoadBalancer 动态路由，
 * 不再在启动时解析固定地址（避免路由钉死到单实例）。
 */
@Slf4j
@Configuration
@ConditionalOnClass(name = "org.springframework.cloud.gateway.config.GatewayProperties")
@ConditionalOnProperty(prefix = "nebula.gateway", name = "enabled", havingValue = "true", matchIfMissing = true)
public class GatewayRoutesAutoConfiguration {

    private final Set<String> discoveryServiceIds = new HashSet<>();
    private final GatewayProperties nebulaGatewayProperties;
    private final org.springframework.cloud.gateway.config.GatewayProperties springGatewayProperties;

    public GatewayRoutesAutoConfiguration(GatewayProperties nebulaGatewayProperties,
                                           org.springframework.cloud.gateway.config.GatewayProperties springGatewayProperties) {
        this.nebulaGatewayProperties = nebulaGatewayProperties;
        this.springGatewayProperties = springGatewayProperties;
    }

    @PostConstruct
    public void configureRoutes() {
        configureHttpProxyRoutes();
        configureCustomRoutes();
        configureDefaultFilters();
        
        log.info("Nebula Gateway 路由配置完成，共 {} 条路由", springGatewayProperties.getRoutes().size());
    }

    /** 仅包含本配置实际生成的动态服务，手工 lb:// 路由继续采用原有实例来源。 */
    public Set<String> getDiscoveryServiceIds() {
        return Set.copyOf(discoveryServiceIds);
    }

    private void configureHttpProxyRoutes() {
        GatewayProperties.HttpProxyConfig httpConfig = nebulaGatewayProperties.getHttp();
        if (!httpConfig.isEnabled() || httpConfig.getServices().isEmpty()) {
            log.info("HTTP 代理未启用或无服务配置");
            return;
        }

        Set<String> existingIds = springGatewayProperties.getRoutes().stream()
                .map(RouteDefinition::getId).collect(Collectors.toSet());
        List<GatewayProperties.RouteDefinition> definitions = nebulaGatewayProperties.getRoutes().getDefinitions();
        if (definitions != null) {
            definitions.forEach(definition -> existingIds.add(definition.getId()));
        }
        for (Map.Entry<String, GatewayProperties.HttpServiceConfig> entry : httpConfig.getServices().entrySet()) {
            String serviceName = entry.getKey();
            GatewayProperties.HttpServiceConfig serviceConfig = entry.getValue();
            
            String routeId = "nebula-http-" + serviceName;
            if (!serviceConfig.isEnabled() || existingIds.contains(routeId)) {
                continue;
            }
            
            List<String> apiPaths = serviceConfig.getApiPaths();
            if (apiPaths == null || apiPaths.isEmpty()) {
                log.warn("服务 {} 未配置 API 路径，跳过", serviceName);
                continue;
            }
            
            URI targetUri = resolveTargetUri(serviceName, serviceConfig, httpConfig.isUseDiscovery());
            
            RouteDefinition route = new RouteDefinition();
            route.setId(routeId);
            route.setUri(targetUri);
            route.setOrder(0);
            
            PredicateDefinition pathPredicate = new PredicateDefinition();
            pathPredicate.setName("Path");
            int idx = 0;
            for (String apiPath : apiPaths) {
                pathPredicate.addArg("_genkey_" + idx++, apiPath.trim());
            }
            route.setPredicates(List.of(pathPredicate));
            
            springGatewayProperties.getRoutes().add(route);
            log.info("配置 HTTP 代理路由: {} -> {}, paths={}", serviceName, targetUri, apiPaths);
        }
    }

    private URI resolveTargetUri(String serviceName, GatewayProperties.HttpServiceConfig serviceConfig,
                                 boolean useDiscovery) {
        String address = serviceConfig.getAddress();
        if (address != null && !address.isBlank()) {
            return URI.create(address.trim());
        }
        if (!useDiscovery) {
            throw new IllegalStateException("服务 " + serviceName + " 缺少 nebula.gateway.http.services."
                    + serviceName + ".address，且 nebula.gateway.http.use-discovery=false");
        }
        String target = serviceConfig.getServiceName();
        String serviceId = target == null || target.isBlank() ? serviceName : target.trim();
        URI uri = URI.create("lb://" + serviceId);
        discoveryServiceIds.add(serviceId);
        return uri;
    }

    /**
     * 配置自定义路由
     */
    private void configureCustomRoutes() {
        List<GatewayProperties.RouteDefinition> definitions = nebulaGatewayProperties.getRoutes().getDefinitions();
        if (definitions == null || definitions.isEmpty()) {
            return;
        }

        for (GatewayProperties.RouteDefinition def : definitions) {
            RouteDefinition route = new RouteDefinition();
            route.setId(def.getId());
            route.setUri(URI.create(def.getUri()));
            route.setOrder(def.getOrder());

            // Path 谓词
            if (!def.getPaths().isEmpty()) {
                PredicateDefinition pathPredicate = new PredicateDefinition();
                pathPredicate.setName("Path");
                int idx = 0;
                for (String path : def.getPaths()) {
                    pathPredicate.addArg("_genkey_" + idx++, path.trim());
                }
                route.setPredicates(List.of(pathPredicate));
            }

            // 过滤器
            if (!def.getFilters().isEmpty()) {
                List<FilterDefinition> filters = def.getFilters().stream()
                        .map(filterName -> {
                            FilterDefinition filter = new FilterDefinition();
                            filter.setName(filterName);
                            return filter;
                        })
                        .collect(Collectors.toList());
                route.setFilters(filters);
            }

            springGatewayProperties.getRoutes().add(route);
            log.debug("添加自定义路由: id={}, paths={}", def.getId(), def.getPaths());
        }
    }

    /**
     * 配置默认过滤器
     */
    private void configureDefaultFilters() {
        List<String> defaultFilters = nebulaGatewayProperties.getRoutes().getDefaultFilters();
        if (defaultFilters == null || defaultFilters.isEmpty()) {
            return;
        }

        for (String filterName : defaultFilters) {
            FilterDefinition filter = new FilterDefinition();
            filter.setName(filterName);
            
            // 为 RequestRateLimiter 配置参数
            if ("RequestRateLimiter".equals(filterName)) {
                GatewayProperties.RateLimitConfig rateLimitConfig = nebulaGatewayProperties.getRateLimit();
                filter.addArg("redis-rate-limiter.replenishRate", String.valueOf(rateLimitConfig.getReplenishRate()));
                filter.addArg("redis-rate-limiter.burstCapacity", String.valueOf(rateLimitConfig.getBurstCapacity()));
                filter.addArg("redis-rate-limiter.requestedTokens", String.valueOf(rateLimitConfig.getRequestedTokens()));
                filter.addArg("key-resolver", "#{@defaultKeyResolver}");
                log.info("配置 RequestRateLimiter: replenishRate={}, burstCapacity={}", 
                        rateLimitConfig.getReplenishRate(), rateLimitConfig.getBurstCapacity());
            }
            
            springGatewayProperties.getDefaultFilters().add(filter);
        }
    }

    /**
     * CORS 配置
     */
    @Bean
    @ConditionalOnProperty(prefix = "nebula.gateway.cors", name = "enabled", havingValue = "true", matchIfMissing = true)
    public CorsWebFilter corsWebFilter() {
        GatewayProperties.CorsConfig corsConfig = nebulaGatewayProperties.getCors();
        
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(corsConfig.getAllowedOrigins());
        config.setAllowedMethods(corsConfig.getAllowedMethods());
        config.setAllowedHeaders(corsConfig.getAllowedHeaders());
        config.setExposedHeaders(corsConfig.getExposedHeaders());
        config.setAllowCredentials(corsConfig.isAllowCredentials());
        config.setMaxAge(corsConfig.getMaxAge());
        
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        
        log.info("配置 CORS: allowedOrigins={}, allowedMethods={}", 
                corsConfig.getAllowedOrigins(), corsConfig.getAllowedMethods());
        
        return new CorsWebFilter(source);
    }
}
