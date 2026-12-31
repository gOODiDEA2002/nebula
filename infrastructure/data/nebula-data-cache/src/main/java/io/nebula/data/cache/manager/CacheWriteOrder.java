package io.nebula.data.cache.manager;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * 同键回填与显式变更共用一个写入顺序。锁内只登记加载、预留次序或解除登记。
 * 每个完成信号只表示当前操作已经结束，不传播业务异常，也不暴露给调用方。
 */
final class CacheWriteOrder<L> {
    private static final CompletableFuture<Void> READY = CompletableFuture.completedFuture(null);
    private final Map<String, L> loads = new HashMap<>();
    private final Map<String, Turn> tails = new HashMap<>();
    private CompletableFuture<Void> barrier = READY;

    L joinLoad(String key, L mine, Consumer<L> registerWaiter) {
        while (true) {
            CompletableFuture<Void> pending;
            synchronized (this) {
                L existing = loads.get(key);
                if (existing != null) {
                    // 候补登记与首次失败选定接手者互斥。回调只登记依赖，不等待或调用后端。
                    registerWaiter.accept(existing);
                    return existing;
                }
                Turn tail = tails.get(key);
                pending = tail == null ? barrier : tail.done;
                if (pending.isDone()) {
                    loads.put(key, mine);
                    return null;
                }
            }
            // 变更期间到达的未命中请求须在完成后复查，不能以旧数据开启下一轮回源。
            pending.join();
        }
    }

    synchronized void leaveLoad(String key, L load) {
        loads.remove(key, load);
    }

    synchronized void invalidate(String key) {
        loads.remove(key);
    }

    synchronized void invalidateAll() {
        loads.clear();
    }

    // 仅允许原本就能并发的显式同步 set 共享次序，回填、异步操作与删除仍独占。
    synchronized Turn reserveSet(String key, L load) {
        Turn tail = tails.get(key);
        if (load == null && tail != null && tail.parallelSets) {
            tail.participants++;
            return tail;
        }
        return reserve(key, load, load == null);
    }

    synchronized Turn reserveMutation(String key) {
        return reserve(key, null, false);
    }

    private Turn reserve(String key, L load, boolean parallelSets) {
        if (load == null) {
            loads.remove(key);
        } else if (loads.get(key) != load) {
            return null;
        }
        Turn tail = tails.get(key);
        Turn turn = new Turn(key, tail == null ? barrier : tail.done, parallelSets);
        tails.put(key, turn);
        return turn;
    }

    synchronized Turn reserveClear() {
        loads.clear();
        CompletableFuture<Void> writes = CompletableFuture.allOf(tails.values().stream().map(t -> t.done).toArray(CompletableFuture[]::new));
        Turn turn = new Turn(null, CompletableFuture.allOf(barrier, writes), false);
        tails.clear();
        barrier = turn.done;
        return turn;
    }

    final class Turn implements AutoCloseable {
        private final String key;
        final CompletableFuture<Void> previous;
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        private final boolean parallelSets;
        private int participants = 1;

        private Turn(String key, CompletableFuture<Void> previous, boolean parallelSets) {
            this.parallelSets = parallelSets;
            this.key = key;
            this.previous = previous;
        }

        void await() {
            previous.join();
        }

        @Override
        public void close() {
            synchronized (CacheWriteOrder.this) {
                if (--participants != 0) {
                    return;
                }
                tails.remove(key, this);
            }
            // 唤醒后续操作时可能同步执行回调，不能持有登记锁。
            done.complete(null);
        }
    }
}
