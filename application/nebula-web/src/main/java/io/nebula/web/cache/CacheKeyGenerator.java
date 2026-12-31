package io.nebula.web.cache;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 缓存键生成器接口
 */
public interface CacheKeyGenerator {
    
    /**
     * 生成缓存键
     * 
     * @param request HTTP请求
     * @return 缓存键，返回 null 时跳过读写
     */
    String generateKey(HttpServletRequest request);

    /** 是否将该请求头的所有值纳入键。未声明覆盖能力时不复用依赖此头的响应。 */
    default boolean includesHeader(String lowerCaseName) {
        return false;
    }
}
