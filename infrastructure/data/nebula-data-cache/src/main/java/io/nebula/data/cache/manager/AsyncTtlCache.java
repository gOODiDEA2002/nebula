package io.nebula.data.cache.manager;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** 可选的二级缓存能力，写入与设置有效期应一次完成，收到确认后再完成 Future。 */
public interface AsyncTtlCache {
    CompletableFuture<Void> setAsync(String key, Object value, Duration ttl);
}
