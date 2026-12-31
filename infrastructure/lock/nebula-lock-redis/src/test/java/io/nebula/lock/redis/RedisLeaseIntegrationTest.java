package io.nebula.lock.redis;

import io.nebula.lock.LockConfig;
import io.nebula.lock.LockType;
import io.nebula.lock.Locked;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisLeaseIntegrationTest {
    public static class Service {
        private final RedisLockManager locks;

        public Service(RedisLockManager locks) {
            this.locks = locks;
        }

        @Locked(key = "#key", watchdog = false, waitTime = 0, leaseTime = 2)
        public long immediate(String key) {
            return locks.getLock(key).getRemainingLeaseTime();
        }

        @Locked(key = "#key", watchdog = false, waitTime = 1, leaseTime = 2)
        public long timed(String key) {
            return locks.getLock(key).getRemainingLeaseTime();
        }
    }

    @Test
    void expirationAndRenewalUseTheSamePolicyForImmediateAndTimedAcquisition() throws Exception {
        var config = new Config().setLockWatchdogTimeout(3000);
        config.useSingleServer().setAddress("redis://127.0.0.1:" + System.getenv("NEBULA_TEST_REDIS_PORT"));
        var first = Redisson.create(config);
        var second = Redisson.create(config);
        String key = "lease:" + UUID.randomUUID();
        try {
            var locks = new RedisLockManager(first);
            var proxy = new AspectJProxyFactory(new Service(locks));
            proxy.addAspect(new LockedAspect(locks));
            Service service = proxy.getProxy();
            long immediate = service.immediate(key);
            long timed = service.timed(key);
            System.out.printf("Redis lease milliseconds: wait=0 %d, wait=1 %d%n", immediate, timed);
            assertThat(immediate).isBetween(1200L, 2000L);
            assertThat(timed).isBetween(1200L, 2000L);

            var fixed = LockConfig.builder().enableWatchdog(false).leaseTime(Duration.ofSeconds(2)).build();
            var instantLock = locks.getLock(key + ":instant", fixed);
            var timedLock = locks.getLock(key + ":timed", fixed);
            long start = System.nanoTime();
            assertThat(instantLock.tryLock()).isTrue();
            assertThat(timedLock.tryLock(1, TimeUnit.SECONDS)).isTrue();
            var instantContender = second.getLock(key + ":instant");
            var timedContender = second.getLock(key + ":timed");
            assertThat(instantContender.tryLock()).isFalse();
            assertThat(timedContender.tryLock()).isFalse();
            await().atMost(Duration.ofSeconds(5)).until(() -> !instantContender.isLocked() && !timedContender.isLocked());
            long elapsed = Duration.ofNanos(System.nanoTime() - start).toMillis();
            System.out.printf("Redis fixed lease expired after %d ms%n", elapsed);
            assertThat(elapsed).isGreaterThanOrEqualTo(1800L);
            assertThat(instantContender.tryLock()).isTrue();
            assertThat(timedContender.tryLock()).isTrue();
            instantLock.unlock();
            timedLock.unlock();
            assertThat(instantContender.isHeldByCurrentThread()).isTrue();
            assertThat(timedContender.isHeldByCurrentThread()).isTrue();
            instantContender.unlock();
            timedContender.unlock();

            var lease = LockConfig.builder().enableWatchdog(false).leaseTime(Duration.ofMillis(500))
                    .lockType(LockType.FAIR).build();
            var expired = locks.getLock(key, lease);
            assertThat(expired.tryLock()).isTrue();
            assertThat(expired.getRemainingLeaseTime()).isBetween(100L, 500L);
            var next = second.getFairLock(key);
            assertThat(next.tryLock()).isFalse();
            await().atMost(Duration.ofSeconds(3)).until(() -> !next.isLocked());
            assertThat(next.tryLock()).isTrue();
            expired.unlock();
            assertThat(next.isHeldByCurrentThread()).isTrue();
            next.unlock();

            var renewed = locks.getLock(key);
            assertThat(renewed.tryLock()).isTrue();
            try {
                Thread.sleep(4000);
                assertThat(second.getLock(key).tryLock(0, TimeUnit.MILLISECONDS)).isFalse();
                assertThat(renewed.getRemainingLeaseTime()).isPositive();
            } finally {
                renewed.unlock();
            }
        } finally {
            second.shutdown();
            first.shutdown();
        }
    }
}
