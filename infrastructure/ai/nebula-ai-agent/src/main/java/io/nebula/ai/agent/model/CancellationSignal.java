package io.nebula.ai.agent.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** 取消注册无丢失竞态；失败回调不阻止其他资源关闭。 */
public final class CancellationSignal {
    private final Set<Registration> callbacks = new LinkedHashSet<>();
    private final AtomicInteger callbackFailures = new AtomicInteger();
    private volatile boolean cancelled;

    public boolean isCancelled() { return cancelled; }
    public int callbackFailures() { return callbackFailures.get(); }
    public synchronized int registered() { return callbacks.size(); }

    public Registration register(Runnable action) {
        var registration = new Registration(Objects.requireNonNull(action));
        boolean cancelNow;
        synchronized (this) {
            cancelNow = cancelled;
            if (!cancelNow) callbacks.add(registration);
        }
        if (cancelNow) registration.fire();
        return registration;
    }

    public void cancel() {
        ArrayList<Registration> active;
        synchronized (this) {
            if (cancelled) return;
            cancelled = true;
            active = new ArrayList<>(callbacks);
            callbacks.clear();
        }
        active.forEach(Registration::fire);
    }

    public final class Registration implements AutoCloseable {
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final Runnable action;

        private Registration(Runnable action) { this.action = action; }

        private void fire() {
            if (!active.compareAndSet(true, false)) return;
            try { action.run(); }
            catch (RuntimeException failure) { callbackFailures.incrementAndGet(); }
        }

        @Override
        public void close() {
            active.set(false);
            synchronized (CancellationSignal.this) { callbacks.remove(this); }
        }
    }
}
