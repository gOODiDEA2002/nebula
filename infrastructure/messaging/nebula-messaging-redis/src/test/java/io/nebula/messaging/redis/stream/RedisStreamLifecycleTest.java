package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.support.RedisMessageSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.stream.ObjectRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@Timeout(12)
@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisStreamLifecycleTest extends RedisFixture {
    private final String group = properties.getStream().getConsumerGroup();
    private static final Duration WAIT = Duration.ofSeconds(4);

    private long pending() {
        return redis.opsForStream().pending(key(), group).getTotalPendingMessages();
    }

    @Test
    void cancelledBeforeThreadEntryDoesNotReadEvenAfterStopTimeout() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        AtomicReference<Thread> reader = new AtomicReference<>();
        AtomicInteger reads = new AtomicInteger();
        var client = new RedisStreamConsumer<String>(redis, properties, serializer, executor, task -> {
            var thread = Thread.ofVirtual().unstarted(() -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                task.run();
            });
            reader.set(thread);
            return thread;
        }) {
            @Override
            List<ObjectRecord<String, String>> readRecords(String stream, int count, long block) {
                reads.incrementAndGet();
                return super.readRecords(stream, count, block);
            }
        };
        consumers.add(client);
        var seen = new ConcurrentLinkedQueue<String>();
        client.subscribe(topic, handler(m -> seen.add(m.getPayload())));
        assertThat(reader.get()).isNull();
        try {
            client.start();
            client.unsubscribe(topic);
            producer.send(topic, "after-stop");
        } finally {
            gate.countDown();
        }
        assertThat(reader.get().join(WAIT)).isTrue();
        assertThat(reads).hasValue(0);
        assertThat(seen).isEmpty();
        assertThat(pending()).isZero();
        assertThat(client.pullOne(topic, WAIT).getPayload()).isEqualTo("after-stop");
    }

    @Test
    void cancelAfterReadLeavesUnprocessedRecordsPending() throws Exception {
        var returned = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        var client = new RedisStreamConsumer<String>(redis, properties, serializer, listener, executor) {
            @Override
            List<ObjectRecord<String, String>> readRecords(String stream, int count, long block) {
                var records = super.readRecords(stream, count, block);
                if (!records.isEmpty()) {
                    returned.countDown();
                    try {
                        new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        cancelled.set(true);
                    }
                }
                return records;
            }
        };
        consumers.add(client);
        var seen = new ConcurrentLinkedQueue<String>();
        producer.send(topic, "returned");
        client.subscribe(topic, handler(m -> seen.add(m.getPayload())));
        client.start();
        assertThat(returned.await(4, TimeUnit.SECONDS)).isTrue();
        client.unsubscribe(topic);
        assertThat(cancelled).isTrue();
        assertThat(seen).isEmpty();
        assertThat(pending()).isOne();
        var next = consumer();
        next.getConfig().setMaxRetries(0);
        next.getConfig().setConsumeTimeout(Duration.ofMillis(20));
        var message = next.pullOne(topic, WAIT);
        assertThat(message.getPayload()).isEqualTo("returned");
        assertThat(message.getRetryCount()).isZero();
        assertThat(next.ack(message)).isTrue();
    }

    @Test
    void slowCallbacksDoNotExpireMessagesWaitingBehindThem() {
        properties.getStream().setBatchSize(10);
        var client = consumer();
        client.getConfig().setMaxRetries(0);
        client.getConfig().setConsumeTimeout(Duration.ofMillis(600));
        var seen = new ConcurrentLinkedQueue<String>();
        client.subscribe(topic, handler(m -> {
            seen.add(m.getPayload());
            try {
                Thread.sleep(270);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }));
        for (var value : List.of("a", "b", "c", "d")) {
            producer.send(topic, value);
        }
        client.start();
        await().atMost(WAIT).until(() -> client.getStats().getSuccessCount() == 4);
        assertThat(seen).containsExactly("a", "b", "c", "d");
        assertThat(pending()).isZero();
        assertThat(redis.hasKey(new StreamKeys(key()).failures(group))).isFalse();
    }

    @Test
    void pauseAfterClaimReturnsOnlyUndispatchedAttempts() throws Exception {
        properties.getStream().setBatchSize(10);
        var original = consumer();
        for (var value : List.of("a", "b", "c", "d")) {
            producer.send(topic, value);
        }
        var initial = original.pull(topic, 4, WAIT);
        assertThat(initial).hasSize(4);
        initial.forEach(m -> assertThat(original.nack(m, true)).isTrue());
        var claimed = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var delayed = new RedisMessageSerializer() {
            @Override
            public <T> Message<T> deserialize(String json, Class<T> type) {
                claimed.countDown();
                try {
                    resume.await(4, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return super.deserialize(json, type);
            }
        };
        var client = new RedisStreamConsumer<String>(redis, properties, delayed, listener, executor);
        consumers.add(client);
        client.getConfig().setMaxRetries(1);
        client.getConfig().setConsumeTimeout(Duration.ofMillis(600));
        var handled = new AtomicInteger();
        client.subscribe(topic, handler(m -> handled.incrementAndGet()));
        client.start();
        try {
            assertThat(claimed.await(4, TimeUnit.SECONDS)).isTrue();
            var outstanding = redis.opsForStream().pending(key(), group);
            assertThat(outstanding.getPendingMessagesPerConsumer().get(client.getConsumerName())).isOne();
            client.pause();
        } finally {
            resume.countDown();
        }
        await().atMost(WAIT).until(() -> !redis.opsForStream().pending(key(), group)
                .getPendingMessagesPerConsumer().containsKey(client.getConsumerName()));
        assertThat(handled).hasValue(0);
        assertThat(original.ack(initial.getFirst())).isFalse();
        var peer = consumer();
        peer.getConfig().setConsumeTimeout(Duration.ofMillis(600));
        peer.getConfig().setMaxRetries(1);
        var messages = peer.pull(topic, 4, WAIT);
        assertThat(messages).extracting(Message::getPayload).containsExactly("a", "b", "c", "d");
        messages.forEach(m -> {
            assertThat(m.getRetryCount()).isOne();
            assertThat(peer.ack(m)).isTrue();
        });
        assertThat(pending()).isZero();
        assertThat(redis.hasKey(new StreamKeys(key()).failures(group))).isFalse();
    }

    @Test
    void scriptPermissionFailureCannotLookLikeAnEmptyStream() {
        var client = new RedisStreamConsumer<String>(redis, properties, serializer, listener, executor) {
            @Override
            List<ObjectRecord<String, String>> readRecords(String stream, int count, long block) {
                throw new IllegalStateException("ERR ACL failure in script: permission denied");
            }
        };
        consumers.add(client);
        assertThatThrownBy(() -> client.pullOne(topic, WAIT))
                .hasMessageContaining("消费组不可用").hasRootCauseMessage("ERR ACL failure in script: permission denied");
    }

    @Test
    void boundaryLossDuringReadReturnsCurrentBatchAndReportsOnNextPull() {
        var client = new RedisStreamConsumer<String>(redis, properties, serializer, listener, executor) {
            @Override
            List<ObjectRecord<String, String>> readRecords(String stream, int count, long block) {
                var records = super.readRecords(stream, count, block);
                redis.delete(new StreamKeys(stream).boundary(group));
                return records;
            }
        };
        consumers.add(client);
        producer.send(topic, "partial");
        assertThat(client.pull(topic, 2, WAIT)).extracting(Message::getPayload).containsExactly("partial");
        assertThatThrownBy(() -> client.pullOne(topic, WAIT)).hasMessageContaining("上次拉取");
        assertThatThrownBy(() -> client.pullOne(topic, WAIT)).hasStackTraceContaining("missing stream recovery boundary");
        assertThat(pending()).isOne();
    }

    @Test
    void callbackCanReplaceItselfAndFinishAcknowledgementBeforeNextRead() throws Exception {
        var client = consumer();
        var release = new CountDownLatch(1);
        var next = new LinkedBlockingQueue<String>();
        var replaced = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        client.subscribe(topic, handler(m -> {
            client.unsubscribe(topic);
            client.subscribe(topic, handler(n -> next.add(n.getPayload())));
            replaced.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        }));
        client.start();
        client.start();
        try {
            producer.send(topic, "first");
            assertThat(replaced.await(4, TimeUnit.SECONDS)).isTrue();
            producer.send(topic, "next");
            assertThat(next.poll(200, TimeUnit.MILLISECONDS)).isNull();
            assertThat(pending()).isOne();
        } finally {
            release.countDown();
        }
        assertThat(next.poll(4, TimeUnit.SECONDS)).isEqualTo("next");
        await().atMost(WAIT).untilAsserted(() -> assertThat(pending()).isZero());
        assertThat(interrupted).isFalse();
        await().atMost(WAIT).untilAsserted(() -> assertThat(client.getStats().getSuccessCount()).isEqualTo(2));
    }

    @Test
    void rejectedRecoveryTaskDoesNotDisableFuturePollsOrNewMessages() throws Exception {
        var rejected = new CountDownLatch(1);
        var client = new RedisStreamConsumer<String>(redis, properties, serializer, listener, command -> {
            if (rejected.getCount() > 0) {
                rejected.countDown();
                throw new RejectedExecutionException("first poll");
            }
            executor.execute(command);
        });
        consumers.add(client);
        var seen = new LinkedBlockingQueue<String>();
        client.subscribe(topic, handler(m -> seen.add(m.getPayload())));
        client.start();
        assertThat(rejected.await(4, TimeUnit.SECONDS)).isTrue();
        producer.send(topic, "now");
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("now");
        producer.sendDelayMessage(topic, "later", Duration.ofMillis(50));
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("later");
    }

    @Test
    void groupLossIsIsolatedUntilExplicitRepairAndResubscription() throws Exception {
        var client = consumer();
        var seen = new LinkedBlockingQueue<String>();
        var keys = new StreamKeys(key());
        var action = handler(m -> seen.add(m.getPayload()));
        client.subscribe(topic, action);
        client.subscribe(topic, "ok", action);
        client.start();
        producer.send(topic, "before");
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("before");
        await().atMost(WAIT).untilAsserted(() -> assertThat(pending()).isZero());
        String confirmed = redis.opsForStream().range(key(), org.springframework.data.domain.Range.unbounded())
                .getFirst().getId().getValue();
        String boundary = redis.opsForValue().get(keys.boundary(group));
        assertThat(redis.opsForStream().destroyGroup(key(), group)).isTrue();
        await().atMost(WAIT).until(() -> !client.isRunning());
        producer.send(topic, "after");
        producer.sendDelayMessage(topic, "delayed", Duration.ofMillis(40));
        producer.send(topic, "ok", "healthy");
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("healthy");
        var restarted = consumer();
        assertThatThrownBy(() -> restarted.subscribe(topic, action)).hasStackTraceContaining("NOGROUP");
        assertThatThrownBy(() -> restarted.pullOne(topic, WAIT)).isInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("NOGROUP");
        assertThat(redis.opsForStream().groups(key()).size()).isZero();
        assertThat(redis.opsForZSet().zCard(keys.delayed())).isOne();
        assertThat(redis.opsForValue().get(keys.boundary(group))).isEqualTo(boundary);
        assertThat(redis.hasKey(keys.failures(group))).isFalse();

        redis.opsForStream().createGroup(key(), ReadOffset.from(confirmed), group);
        client.subscribe(topic, action);
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("after");
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("delayed");
        await().atMost(WAIT).untilAsserted(() -> assertThat(pending()).isZero());
        assertThat(client.isRunning()).isTrue();
        assertThat(redis.opsForValue().get(keys.boundary(group))).isEqualTo(boundary);
    }

    @Test
    void survivingBoundaryBlocksRecreationOfMissingStreamAndGroup() {
        var client = consumer();
        var keys = new StreamKeys(key());
        assertThat(client.pullOne(topic, Duration.ZERO)).isNull();
        redis.delete(key());
        assertThatThrownBy(() -> client.pullOne(topic, WAIT)).hasStackTraceContaining("NOGROUP");
        assertThat(redis.hasKey(key())).isFalse();
        producer.send(topic, "recreated");
        assertThatThrownBy(() -> client.pullOne(topic, WAIT)).hasStackTraceContaining("NOGROUP");
        assertThat(redis.opsForStream().groups(key()).size()).isZero();
        redis.opsForValue().set(keys.boundary(group), "broken");
        assertThatThrownBy(() -> client.pullOne(topic, WAIT)).hasStackTraceContaining("invalid stream recovery boundary");
        // 所有本例的键都丢失后，没有存量信息可与首次部署区分。
        redis.delete(key());
        redis.delete(keys.boundary(group));
        producer.send(topic, "new");
        assertThat(client.pullOne(topic, WAIT).getPayload()).isEqualTo("new");
    }

    @Test
    void groupLossAfterClaimReturnsPartialBatchThenSignalsFailure() {
        var original = consumer();
        producer.send(topic, "claimed");
        assertThat(original.pullOne(topic, WAIT)).isNotNull();
        var client = new RedisStreamConsumer<String>(redis, properties, serializer, listener, executor) {
            @Override
            List<ObjectRecord<String, String>> readRecords(String stream, int count, long block) {
                redis.opsForStream().destroyGroup(stream, group);
                return super.readRecords(stream, count, block);
            }
        };
        consumers.add(client);
        client.getConfig().setConsumeTimeout(Duration.ofMillis(1));
        await().atMost(WAIT).until(() -> pending() == 1);
        var messages = client.pull(topic, 2, WAIT);
        assertThat(messages).hasSize(1);
        assertThat(messages.getFirst().getPayload()).isEqualTo("claimed");
        assertThatThrownBy(() -> client.pullOne(topic, WAIT)).hasMessageContaining("上次拉取");
        assertThatThrownBy(() -> client.pullOne(topic, WAIT)).hasStackTraceContaining("NOGROUP");
    }

    @Test
    void groupLossDoesNotStopOtherGroupOnSameStreamOrSharedContainer() throws Exception {
        listener.start();
        var first = consumer();
        properties.getStream().setConsumerGroup("other");
        var other = consumer();
        var seen = new LinkedBlockingQueue<String>();
        first.subscribe(topic, handler(m -> {}));
        other.subscribe(topic, handler(m -> seen.add(m.getPayload())));
        first.start();
        other.start();
        assertThat(redis.opsForStream().destroyGroup(key(), group)).isTrue();
        await().atMost(WAIT).until(() -> !first.isRunning());
        first.stop();
        producer.send(topic, "healthy");
        assertThat(seen.poll(4, TimeUnit.SECONDS)).isEqualTo("healthy");
        assertThat(other.isRunning()).isTrue();
        assertThat(listener.isRunning()).isTrue();
        assertThat(redis.opsForStream().groups(key()).size()).isOne();
    }
}
