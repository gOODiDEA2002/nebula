package io.nebula.lock.redis;

import io.nebula.lock.*;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 基于Redis的分布式锁实现
 * 
 * 使用Redisson作为底层实现,提供:
 * - 可重入锁
 * - 看门狗自动续期
 * - 锁等待和超时
 * - 线程安全
 *
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
public class RedisLock implements Lock {
    
    private final RLock rLock;
    private final String key;
    private final LockConfig config;
    
    public RedisLock(RLock rLock, String key, LockConfig config) {
        this.rLock = rLock;
        this.key = key;
        this.config = config != null ? config : LockConfig.defaultConfig();
    }
    
    private long leaseMillis() {
        if (config.isEnableWatchdog()) {
            return -1L;
        }
        Duration lease = config.getLeaseTime();
        long millis = lease == null ? 0 : lease.toMillis();
        if (millis < 1) {
            throw new IllegalArgumentException("关闭自动续期时，固定租期至少为 1 毫秒");
        }
        return millis;
    }

    @Override
    public void lock() throws LockException {
        long lease = leaseMillis();
        try {
            rLock.lock(lease, TimeUnit.MILLISECONDS);
            log.debug("成功获取锁: key={}, watchdog={}, thread={}", key, config.isEnableWatchdog(), Thread.currentThread().getName());
        } catch (Exception e) {
            log.error("获取锁失败: key={}, thread={}", key, Thread.currentThread().getName(), e);
            throw new LockAcquisitionException("Failed to acquire lock: " + key, e);
        }
    }
    
    @Override
    public void lockInterruptibly() throws LockException, InterruptedException {
        long leaseTimeMs = leaseMillis();
        try {
            rLock.lockInterruptibly(leaseTimeMs, TimeUnit.MILLISECONDS);
            log.debug("成功获取锁(可中断): key={}, thread={}", key, Thread.currentThread().getName());
        } catch (InterruptedException e) {
            log.warn("获取锁被中断: key={}, thread={}", key, Thread.currentThread().getName());
            throw e;
        } catch (Exception e) {
            log.error("获取锁失败(可中断): key={}, thread={}", key, Thread.currentThread().getName(), e);
            throw new LockAcquisitionException("Failed to acquire lock interruptibly: " + key, e);
        }
    }
    
    @Override
    public boolean tryLock() {
        try {
            return tryLock(0, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public boolean tryLock(long timeout, TimeUnit unit) throws InterruptedException {
        long leaseTimeMs = leaseMillis();
        try {
            // Redisson 用同一个单位解释等待时间和租期。
            boolean acquired = rLock.tryLock(unit.toMillis(timeout), leaseTimeMs, TimeUnit.MILLISECONDS);
            
            if (acquired) {
                log.debug("成功尝试获取锁(超时): key={}, waitTime={}ms, thread={}",
                        key, unit.toMillis(timeout), Thread.currentThread().getName());
            } else {
                log.debug("尝试获取锁超时: key={}, waitTime={}ms, thread={}",
                        key, unit.toMillis(timeout), Thread.currentThread().getName());
            }
            
            return acquired;
        } catch (InterruptedException e) {
            log.warn("尝试获取锁被中断: key={}, thread={}", key, Thread.currentThread().getName());
            throw e;
        } catch (Exception e) {
            log.error("尝试获取锁异常(超时): key={}, thread={}", key, Thread.currentThread().getName(), e);
            return false;
        }
    }
    
    @Override
    public void unlock() throws LockException {
        try {
            // 只有锁的持有者才能释放锁
            if (rLock.isHeldByCurrentThread()) {
                rLock.unlock();
                log.debug("成功释放锁: key={}, thread={}", key, Thread.currentThread().getName());
            } else {
                log.warn("尝试释放非当前线程持有的锁: key={}, thread={}", key, Thread.currentThread().getName());
            }
        } catch (IllegalMonitorStateException e) {
            // 尝试释放未持有的锁,记录警告但不抛出异常
            log.warn("尝试释放未持有的锁: key={}, thread={}", key, Thread.currentThread().getName());
        } catch (Exception e) {
            log.error("释放锁失败: key={}, thread={}", key, Thread.currentThread().getName(), e);
            throw new LockReleaseException("Failed to release lock: " + key, e);
        }
    }
    
    @Override
    public String getKey() {
        return key;
    }
    
    @Override
    public boolean isHeldByCurrentThread() {
        try {
            return rLock.isHeldByCurrentThread();
        } catch (Exception e) {
            log.error("检查锁持有状态失败: key={}", key, e);
            return false;
        }
    }
    
    @Override
    public boolean isLocked() {
        try {
            return rLock.isLocked();
        } catch (Exception e) {
            log.error("检查锁状态失败: key={}", key, e);
            return false;
        }
    }
    
    @Override
    public long getRemainingLeaseTime() {
        try {
            long remaining = rLock.remainTimeToLive();
            return remaining > 0 ? remaining : 0;
        } catch (Exception e) {
            log.error("获取锁剩余时间失败: key={}", key, e);
            return 0;
        }
    }
    
    /**
     * 强制释放锁(无论是否由当前线程持有)
     * 
     * 注意: 谨慎使用,可能导致并发问题
     */
    public void forceUnlock() {
        try {
            rLock.forceUnlock();
            log.warn("强制释放锁: key={}", key);
        } catch (Exception e) {
            log.error("强制释放锁失败: key={}", key, e);
        }
    }
    
    /**
     * 获取锁的持有数(重入次数)
     */
    public int getHoldCount() {
        try {
            return rLock.getHoldCount();
        } catch (Exception e) {
            log.error("获取锁持有数失败: key={}", key, e);
            return 0;
        }
    }
}

