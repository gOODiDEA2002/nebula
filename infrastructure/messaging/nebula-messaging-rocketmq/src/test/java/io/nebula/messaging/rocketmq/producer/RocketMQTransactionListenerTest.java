package io.nebula.messaging.rocketmq.producer;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.core.producer.MessageProducer.TransactionCallback;
import io.nebula.messaging.core.producer.MessageProducer.TransactionResult;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.apache.rocketmq.client.producer.LocalTransactionState.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class RocketMQTransactionListenerTest {
    private static MessageExt message(String id) {
        var msg = new MessageExt();
        msg.setTopic("orders");
        msg.setTransactionId(id);
        return msg;
    }

    private static RocketMQTransactionListener.Invocation call(TransactionCallback callback) {
        return new RocketMQTransactionListener.Invocation(callback, Message.of("orders", "payload"));
    }

    private static RocketMQTransactionListener listener(String group, RocketMQTransactionChecker checker) {
        return new RocketMQTransactionListener(group, checker, 10_000, Duration.ofMinutes(30), System::nanoTime);
    }

    @Test void firstConfirmationHasFixedLifetimeAndCapacityAndStopClearsIt() {
        var time = new AtomicLong();
        var listener = new RocketMQTransactionListener("g", null, 10_000, Duration.ofMinutes(30), time::get);
        try (listener) {
            for (int i = 0; i <= 10_000; i++) {
                listener.executeLocalTransaction(message(String.valueOf(i)), call(msg -> TransactionResult.COMMIT));
            }
            assertThat(listener.size()).isEqualTo(10_000);
            assertThat(listener.checkLocalTransaction(message("0"))).isEqualTo(UNKNOW);
            time.set(Duration.ofMinutes(30).toNanos() - 1);
            assertThat(listener.checkLocalTransaction(message("1"))).isEqualTo(COMMIT_MESSAGE);
            time.incrementAndGet();
            assertThat(listener.checkLocalTransaction(message("1"))).isEqualTo(UNKNOW);
            assertThat(listener.size()).isZero();
            listener.executeLocalTransaction(message("new"), call(msg -> TransactionResult.ROLLBACK));
            assertThat(listener.size()).isOne();
        }
        assertThat(listener.size()).isZero();
        assertThat(listener.checkLocalTransaction(message("new"))).isEqualTo(UNKNOW);
    }

    @Test void missingIdPreventsExecutionAndAmbiguousOutcomesNeverReplayBusiness() {
        var executions = new AtomicInteger();
        try (var listener = listener("g", null)) {
            var invocation = call(msg -> {
                assertThat(msg.getId()).isEqualTo("id");
                executions.incrementAndGet();
                throw new IllegalStateException("after commit");
            });
            for (String id : new String[]{null, " "}) {
                assertThat(listener.executeLocalTransaction(message(id), invocation)).isEqualTo(ROLLBACK_MESSAGE);
                assertThat(listener.checkLocalTransaction(message(id))).isEqualTo(UNKNOW);
            }
            assertThat(listener.executeLocalTransaction(message("id"), invocation)).isEqualTo(UNKNOW);
            assertThat(listener.executeLocalTransaction(message("id2"), call(msg -> null))).isEqualTo(UNKNOW);
            for (int i = 0; i < 3; i++) assertThat(listener.checkLocalTransaction(message("id"))).isEqualTo(UNKNOW);
            assertThat(executions).hasValue(1);
            assertThat(listener.size()).isZero();
        }
    }

    @Test void groupsAndTopicsAreIndependentAndUnavailableRecordsAreRetried() {
        var failed = new AtomicInteger();
        RocketMQTransactionChecker checker = (group, topic, id) -> {
            if (failed.incrementAndGet() <= 2) throw new IllegalStateException("offline");
            return group.equals("a") && topic.equals("orders") ? TransactionResult.COMMIT : TransactionResult.ROLLBACK;
        };
        try (var a = listener("a", checker); var b = listener("b", checker)) {
            var msg = message("id");
            assertThat(a.checkLocalTransaction(msg)).isEqualTo(UNKNOW);
            assertThat(a.checkLocalTransaction(msg)).isEqualTo(UNKNOW);
            assertThat(a.checkLocalTransaction(msg)).isEqualTo(COMMIT_MESSAGE);
            assertThat(a.checkLocalTransaction(msg)).isEqualTo(COMMIT_MESSAGE);
            assertThat(b.checkLocalTransaction(msg)).isEqualTo(ROLLBACK_MESSAGE);
            msg.setTopic("other");
            assertThat(a.checkLocalTransaction(msg)).isEqualTo(ROLLBACK_MESSAGE);
            assertThat(failed).hasValue(5);
        }
    }

    @Test void concurrentQueriesShareOneSlotAndLateUnknownCannotReplaceACommit() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var checks = new AtomicInteger();
        try (var listener = listener("g", (g, t, id) -> {
            checks.incrementAndGet();
            entered.countDown();
            release.await();
            return TransactionResult.UNKNOWN;
        })) {
            var first = CompletableFuture.supplyAsync(() -> listener.checkLocalTransaction(message("id")));
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            var second = new FutureTask<>(() -> listener.checkLocalTransaction(message("id")));
            Thread waiter = Thread.startVirtualThread(second);
            org.awaitility.Awaitility.await().atMost(1, TimeUnit.SECONDS)
                    .until(() -> waiter.getState() == Thread.State.TIMED_WAITING);
            listener.executeLocalTransaction(message("id"), call(m -> TransactionResult.COMMIT));
            assertThat(first.get(1, TimeUnit.SECONDS)).isEqualTo(COMMIT_MESSAGE);
            assertThat(second.get(1, TimeUnit.SECONDS)).isEqualTo(COMMIT_MESSAGE);
            release.countDown();
            assertThat(listener.checkLocalTransaction(message("id"))).isEqualTo(COMMIT_MESSAGE);
            assertThat(checks).hasValue(1);
        } finally { release.countDown(); }
    }

    @Test void fourHungQueriesRejectExcessAndCannotWriteBackAfterStop() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(4);
        var exited = new CountDownLatch(4);
        var calls = new AtomicInteger();
        var listener = listener("g", (g, t, id) -> {
            calls.incrementAndGet();
            entered.countDown();
            while (release.getCount() > 0) {
                try { release.await(); } catch (InterruptedException ignored) { }
            }
            exited.countDown();
            return TransactionResult.COMMIT;
        });
        try (listener) {
            for (int i = 0; i < 4; i++) {
                var msg = message("id" + i);
                Thread.startVirtualThread(() -> listener.checkLocalTransaction(msg));
            }
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            assertTimeoutPreemptively(Duration.ofMillis(500), () -> {
                for (int i = 0; i < 100; i++) assertThat(listener.checkLocalTransaction(message("over" + i))).isEqualTo(UNKNOW);
            });
            assertThat(calls).hasValue(4);
            System.out.println("rocket-capacity active=4 rejected=100/100");
        } finally { release.countDown(); }
        assertThat(exited.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(listener.size()).isZero();
    }

    @Test void timeoutInterruptsTheLookupAndDoesNotCacheItsLateAnswer() throws Exception {
        var interrupted = new CountDownLatch(1);
        try (var listener = listener("g", (g, t, id) -> {
            try { Thread.sleep(10_000); } catch (InterruptedException expected) { interrupted.countDown(); }
            return TransactionResult.COMMIT;
        })) {
            assertTimeoutPreemptively(Duration.ofSeconds(4), () ->
                    assertThat(listener.checkLocalTransaction(message("id"))).isEqualTo(UNKNOW));
            assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(listener.size()).isZero();
        }
    }
}
