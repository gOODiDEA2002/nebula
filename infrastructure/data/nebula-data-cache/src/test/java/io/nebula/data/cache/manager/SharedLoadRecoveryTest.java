package io.nebula.data.cache.manager;

import io.nebula.data.cache.manager.impl.LocalCacheManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(15)
class SharedLoadRecoveryTest {
    private final LocalCacheManager local = new LocalCacheManager();
    private final LocalCacheManager remote = new LocalCacheManager();
    private final MultiLevelCacheManager cache = new MultiLevelCacheManager(local, remote,
            MultiLevelCacheConfig.builder().nullCachingEnabled(true).build());
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch retry = new CountDownLatch(1);
    private final AtomicInteger calls = new AtomicInteger();
    private final List<Thread> workers = new ArrayList<>();

    @AfterEach
    void close() throws InterruptedException {
        release.countDown();
        retry.countDown();
        for (Thread worker : workers) {
            worker.join(2000);
            assertThat(worker.isAlive()).isFalse();
        }
        local.destroy();
        remote.destroy();
    }

    private FutureTask<String> start(MultiLevelCacheManager manager, Supplier<String> loader) {
        FutureTask<String> task = new FutureTask<>(() -> manager.getOrSet("key", String.class, () -> {
            calls.incrementAndGet();
            return loader.get();
        }));
        workers.add(Thread.ofPlatform().daemon().start(task));
        return task;
    }

    private FutureTask<String> first(MultiLevelCacheManager manager, Supplier<String> outcome) throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        var task = start(manager, () -> {
            started.countDown();
            await(release);
            return outcome.get();
        });
        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        return task;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // 所有调用都停在加载函数或共享结果上后才放行，避免用固定延时猜测跟随者是否已加入。
    private void allWaiting() throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (workers.stream().anyMatch(t -> t.isAlive() && t.getState() != Thread.State.WAITING)) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.sleep(1);
        }
    }

    private List<FutureTask<String>> followers(Supplier<String> outcome) throws Exception {
        var tasks = new ArrayList<FutureTask<String>>();
        for (int i = 0; i < 11; i++) {
            tasks.add(start(cache, outcome));
        }
        allWaiting();
        assertThat(calls).hasValue(1);
        return tasks;
    }

    private static String fail() {
        throw new IllegalStateException("first");
    }

    @Test
    void recoveryIsSharedByTheOriginalWaitersAndLateArrivals() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        CountDownLatch began = new CountDownLatch(1);
        var waiting = followers(() -> {
            began.countDown();
            await(retry);
            return "second";
        });
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(began.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(cache.getOrSet("other", String.class, () -> "parallel")).isEqualTo("parallel");
        waiting.add(start(cache, () -> "unexpected"));
        allWaiting();
        retry.countDown();
        for (var result : waiting) {
            assertThat(result.get()).isEqualTo("second");
        }
        assertThat(calls).hasValue(2);
    }

    @Test
    void secondFailureEndsTheRoundAndSubsequentRequestCanLoad() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var waiting = followers(() -> { throw new IllegalArgumentException("second"); });
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        for (var result : waiting) {
            assertThatThrownBy(result::get).hasCauseInstanceOf(IllegalArgumentException.class);
        }
        assertThat(calls).hasValue(2);
        assertThat(cache.getOrSet("key", String.class, () -> "new")).isEqualTo("new");
    }

    @Test
    void recoveryRechecksCacheBeforeCallingSupplier() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var waiting = followers(() -> "unexpected");
        cache.set("key", "concurrent");
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        for (var result : waiting) assertThat(result.get()).isEqualTo("concurrent");
        assertThat(calls).hasValue(1);
    }

    @Test
    void recoverySharesNullAndRetainsNegativeCache() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var waiting = followers(() -> null);
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        for (var result : waiting) assertThat(result.get()).isNull();
        assertThat(cache.getOrSet("key", String.class, () -> "unexpected")).isNull();
        assertThat(calls).hasValue(2);
    }

    @Test
    void noWaiterMeansNoAutomaticRetry() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(1);
        assertThat(cache.getOrSet("key", String.class, () -> "new")).isEqualTo("new");
    }

    private void shouldNotRecover(MultiLevelCacheManager manager, Supplier<String> outcome,
                                  Class<? extends Throwable> expected) throws Exception {
        var leader = first(manager, outcome);
        var waiting = start(manager, () -> "unexpected");
        allWaiting();
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(expected);
        assertThatThrownBy(waiting::get).hasCauseInstanceOf(expected);
        assertThat(calls).hasValue(1);
    }

    @Test
    void readFailureDuringRecoveryDoesNotRunTheSupplierAgain() throws Exception {
        var unavailable = new AtomicBoolean();
        var broken = new LocalCacheManager() {
            @Override public <T> Optional<T> get(String key, Class<T> type) {
                if (unavailable.get()) {
                    throw new IllegalArgumentException("read unavailable");
                }
                return super.get(key, type);
            }
        };
        try {
            var manager = new MultiLevelCacheManager(broken, remote);
            var leader = first(manager, () -> {
                unavailable.set(true);
                return fail();
            });
            var waiter = start(manager, () -> "unexpected");
            allWaiting();
            release.countDown();
            assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(waiter::get).hasCauseInstanceOf(IllegalArgumentException.class);
            assertThat(calls).hasValue(1);
            unavailable.set(false);
            assertThat(manager.getOrSet("key", String.class, () -> "new")).isEqualTo("new");
        } finally {
            broken.destroy();
        }
    }

    @Test
    void cacheWriteFailureDoesNotRepeatTheLoader() throws Exception {
        var failing = new MultiLevelCacheManager(local, remote) {
            @Override public void set(String key, Object value, Duration ttl) {
                throw new IllegalStateException("write");
            }
        };
        shouldNotRecover(failing, () -> "loaded", IllegalStateException.class);
    }

    @Test
    void cyclicFailureChainReleasesWaiters() throws Exception {
        var outer = new IllegalArgumentException();
        outer.initCause(new IllegalStateException(outer));
        shouldNotRecover(cache, () -> { throw outer; }, IllegalArgumentException.class);
        assertThat(cache.getOrSet("key", String.class, () -> "new")).isEqualTo("new");
    }

    @Test
    void cancellationIsNotRetried() throws Exception {
        shouldNotRecover(cache, () -> { throw new CancellationException(); }, CancellationException.class);
    }

    @Test
    void errorIsNotRetried() throws Exception {
        shouldNotRecover(cache, () -> { throw new AssertionError("fatal"); }, AssertionError.class);
    }

    @Test
    void interruptionIsNotRetried() throws Exception {
        shouldNotRecover(cache, () -> {
            Thread.currentThread().interrupt();
            return fail();
        }, IllegalStateException.class);
    }

    @Test
    void recursiveAndWrappedFailuresNeverTriggerRecovery() throws Exception {
        shouldNotRecover(cache, () -> {
            try {
                return cache.getOrSet("key", String.class, () -> "unexpected");
            } catch (IllegalStateException e) {
                throw new IllegalArgumentException(e);
            }
        }, IllegalArgumentException.class);
        assertThat(cache.getOrSet("key", String.class, () -> "new")).isEqualTo("new");
    }

    @Test
    void indirectRecursionFailsButOtherKeysAndManagersAreIndependent() throws Exception {
        var cycle = start(cache, () -> cache.getOrSet("b", String.class,
                () -> cache.getOrSet("key", String.class, () -> "unexpected")));
        assertThatThrownBy(() -> cycle.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
        var other = new MultiLevelCacheManager(local, remote);
        assertThat(cache.getOrSet("key", String.class, () -> cache.getOrSet("b", String.class,
                () -> other.getOrSet("key", String.class, () -> "ok")))).isEqualTo("ok");
    }

    @Test
    void recursiveRecoveryReleasesAllWaiters() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var waiting = followers(() -> cache.getOrSet("key", String.class, () -> "unexpected"));
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        for (var result : waiting) {
            assertThatThrownBy(() -> result.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
        }
        assertThat(calls).hasValue(2);
    }

    @Test
    void lateRecoveryCannotOverwriteAnExplicitUpdate() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        CountDownLatch began = new CountDownLatch(1);
        var waiting = followers(() -> {
            began.countDown();
            await(retry);
            return "old";
        });
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(began.await(3, TimeUnit.SECONDS)).isTrue();
        cache.set("key", "new");
        retry.countDown();
        for (var result : waiting) assertThat(result.get()).isEqualTo("old");
        assertThat(local.get("key", String.class)).contains("new");
        assertThat(remote.get("key", String.class)).contains("new");
    }

    @Test
    void invalidatedLoadDoesNotCaptureNewReadersOrPublishNull() throws Exception {
        var first = first(cache, () -> null);
        cache.delete("key");
        assertThat(start(cache, () -> "new").get(3, TimeUnit.SECONDS)).isEqualTo("new");
        release.countDown();
        assertThat(first.get()).isNull();
        assertThat(local.get("key", String.class)).contains("new");
        assertThat(remote.get("key", String.class)).contains("new");
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void crossThreadCyclesReleaseFollowersAndNestedLoads(int count) throws Exception {
        CountDownLatch ready = new CountDownLatch(count);
        var results = new ArrayList<FutureTask<String>>();
        for (int i = 0; i < count; i++) {
            String key = "k" + i;
            String next = "k" + ((i + 1) % count);
            var task = new FutureTask<>(() -> cache.getOrSet(key, String.class, () -> {
                ready.countDown();
                await(release);
                Supplier<String> join = () -> cache.getOrSet(next, String.class, () -> "unexpected");
                return count == 3 ? cache.getOrSet("nested-" + key, String.class, join) : join.get();
            }));
            results.add(task);
            workers.add(Thread.ofPlatform().daemon().start(task));
        }
        assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue();
        var follower = new FutureTask<>(() -> cache.getOrSet("k0", String.class, () -> "unexpected"));
        results.add(follower);
        workers.add(Thread.ofPlatform().daemon().start(follower));
        allWaiting();
        assertThat(cache.getOrSet("other", String.class, () -> "parallel")).isEqualTo("parallel");
        release.countDown();
        for (var task : results) {
            assertThatThrownBy(() -> task.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
        }
        assertThat(cache.getOrSet("k0", String.class, () -> "fresh")).isEqualTo("fresh");
    }

    @Test
    void standbyKeepsParentDependencyWhenTakingOver() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var peer = new FutureTask<>(() -> cache.getOrSet("peer", String.class, () -> {
            await(retry);
            return cache.getOrSet("outer", String.class, () -> "unexpected");
        }));
        workers.add(Thread.ofPlatform().daemon().start(peer));
        var outer = new FutureTask<>(() -> cache.getOrSet("outer", String.class, () ->
                cache.getOrSet("key", String.class, () -> {
                    retry.countDown();
                    return cache.getOrSet("peer", String.class, () -> "unexpected");
                })));
        workers.add(Thread.ofPlatform().daemon().start(outer));
        allWaiting();
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(IllegalStateException.class);
        for (var task : List.of(outer, peer)) {
            assertThatThrownBy(() -> task.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
        }
    }

    private <T> FutureTask<T> typedWaiter(Class<T> type, Supplier<T> loader) throws Exception {
        var task = new FutureTask<>(() -> cache.getOrSet("key", type, () -> {
            calls.incrementAndGet();
            return loader.get();
        }));
        workers.add(Thread.ofPlatform().daemon().start(task));
        allWaiting();
        return task;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherTypeRechecksBeforeTakingOver(boolean externalWrite) throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var candidate = typedWaiter(Integer.class, () -> 7);
        var follower = typedWaiter(Integer.class, () -> 9);
        if (externalWrite) remote.set("key", 42);
        release.countDown();
        assertThatThrownBy(leader::get).hasRootCauseMessage("first");
        assertThat(candidate.get()).isEqualTo(externalWrite ? 42 : 7);
        assertThat(follower.get()).isEqualTo(candidate.get());
        assertThat(calls).hasValue(externalWrite ? 1 : 2);
    }

    @Test
    void differentTypesCannotEachStartARecovery() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var candidate = typedWaiter(Integer.class, () -> { throw new IllegalArgumentException("second"); });
        var follower = typedWaiter(Long.class, () -> 9L);
        release.countDown();
        assertThatThrownBy(leader::get).hasRootCauseMessage("first");
        assertThatThrownBy(candidate::get).hasRootCauseMessage("second");
        assertThatThrownBy(follower::get).hasRootCauseMessage("second");
        assertThat(calls).hasValue(2);
        assertThat(cache.getOrSet("key", String.class, () -> "next")).isEqualTo("next");
    }

    @Test
    void sameTypeStandbyHasPriorityAndOtherTypesRecheckInsteadOfCasting() throws Exception {
        var leader = first(cache, SharedLoadRecoveryTest::fail);
        var integer = typedWaiter(Integer.class, () -> 99);
        var follower = typedWaiter(String.class, () -> {
            remote.set("key", 42);
            throw new IllegalArgumentException("second");
        });
        release.countDown();
        assertThatThrownBy(leader::get).hasRootCauseMessage("first");
        assertThatThrownBy(follower::get).hasRootCauseMessage("second");
        assertThat(integer.get()).isEqualTo(42);
        assertThat(calls).hasValue(2);
    }

    @Test
    void cancellationDoesNotHandOffToAnotherType() throws Exception {
        var leader = first(cache, () -> { throw new CancellationException(); });
        var candidate = typedWaiter(Integer.class, () -> 7);
        release.countDown();
        assertThatThrownBy(leader::get).hasCauseInstanceOf(CancellationException.class);
        assertThatThrownBy(candidate::get).hasCauseInstanceOf(CancellationException.class);
        assertThat(calls).hasValue(1);
    }
}
