package io.nebula.messaging.redis.stream;

import io.nebula.messaging.core.message.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ObjectRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisStreamRecoveryTest extends RedisFixture {
    private final Duration wait = Duration.ofMillis(450);

    @Test
    void explicitRequeueKeepsRecordAndRejectsExpiredReceipt() {
        var first = consumer();
        var peer = consumer();
        producer.send(topic, "v");
        var message = first.pullOne(topic, wait);
        assertThat(first.nack(message, true)).isTrue();
        assertThat(first.ack(message)).isFalse();
        var next = peer.pullOne(topic, wait);
        assertThat(next).isNotNull();
        assertThat(next.getRetryCount()).isOne();
        assertThat(next.getId()).isEqualTo(message.getId());
        assertThat(next.getHeaders().get("_recordId")).isEqualTo(message.getHeaders().get("_recordId"));
        assertThat(first.ack(message)).isFalse();
        assertThat(first.nack(message, false)).isFalse();
        assertThat(peer.ack(next)).isTrue();
        assertThat(peer.ack(next)).isFalse();
        assertThat(pending()).isZero();
        assertThat(redis.opsForStream().size(key())).isOne();
    }

    @Test
    void abandonedPullHasOneWinnerAndDoesNotDuplicateInAnotherGroup() throws Exception {
        var original = consumer();
        var one = consumer();
        var two = consumer();
        one.getConfig().setConsumeTimeout(Duration.ofMillis(250));
        two.getConfig().setConsumeTimeout(Duration.ofMillis(250));
        producer.send(topic, "abandoned");
        var old = original.pullOne(topic, wait);
        original.stop();
        var first = one.pullAsync(topic, 1, Duration.ofSeconds(2));
        var second = two.pullAsync(topic, 1, Duration.ofSeconds(2));
        var winner = (List<?>) CompletableFuture.anyOf(first, second).get(3, TimeUnit.SECONDS);
        assertThat(winner).hasSize(1);
        var received = (Message<?>) winner.getFirst();
        assertThat(received.getId()).isEqualTo(old.getId());
        assertThat(original.ack(old)).isFalse();
        var owner = first.isDone() ? one : two;
        var result = first.isDone() ? first.join() : second.join();
        assertThat(owner.ack(result.getFirst())).isTrue();
        assertThat(first.get(3, TimeUnit.SECONDS).size() + second.get(3, TimeUnit.SECONDS).size()).isOne();
        properties.getStream().setConsumerGroup("other");
        var other = consumer();
        var copy = other.pull(topic, 10, wait);
        assertThat(copy).hasSize(1);
        assertThat(copy.getFirst().getRetryCount()).isZero();
        assertThat(other.ack(copy.getFirst())).isTrue();
    }

    @Test
    void exceptionAndExplicitNackSkipAutoAckAndRetryInPushMode() {
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(130));
        var calls = new ConcurrentLinkedQueue<Integer>();
        client.subscribe(topic, handler(message -> {
            calls.add(message.getRetryCount());
            if (message.getRetryCount() == 0) {
                throw new IllegalStateException("handler failed");
            }
            if (message.getRetryCount() == 1) {
                assertThat(client.nack(message, true)).isTrue();
            }
        }));
        client.start();
        producer.send(topic, "retry");
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            assertThat(calls).containsExactly(0, 1, 2);
            assertThat(pending()).isZero();
        });
    }

    private String adopt(String last, String expected, String boundary) {
        String group = properties.getStream().getConsumerGroup();
        RedisScript<String> script = RedisScript.of(new ClassPathResource("adopt.lua", getClass()), String.class);
        return redis.execute(script, List.of(key(), new StreamKeys(key()).boundary(group)),
                group, "adopt", last, expected, boundary);
    }

    @Test
    void concurrentFreshSubscriptionsCreateOneGroupAndRejectOverflowingBoundary() throws Exception {
        var first = consumer();
        var peer = consumer();
        var marker = new StreamKeys(key()).boundary(first.getConsumerGroup());
        CompletableFuture.allOf(CompletableFuture.runAsync(() -> first.subscribe(topic, handler(m -> {})), executor),
                CompletableFuture.runAsync(() -> peer.subscribe(topic, handler(m -> {})), executor))
                .get(4, TimeUnit.SECONDS);
        assertThat(redis.opsForStream().groups(key()).size()).isOne();
        assertThat(redis.opsForValue().get(marker)).isEqualTo("0-0");
        redis.opsForValue().set(marker, "18446744073709551616-0");
        assertThatThrownBy(() -> first.pullOne(topic, wait)).hasStackTraceContaining("Invalid stream ID");
        assertThat(redis.opsForValue().get(marker)).isEqualTo("18446744073709551616-0");
    }

    @Test
    void missingBoundaryDoesNotAdvanceOnPullRestartOrConcurrentAdoption() throws Exception {
        var client = consumer();
        var peer = consumer();
        var group = client.getConsumerGroup();
        var marker = new StreamKeys(key()).boundary(group);
        producer.send(topic, "pending");
        var receipt = client.pullOne(topic, wait);
        String last = receipt.getHeaders().get("_recordId");
        redis.delete(marker);
        assertThatThrownBy(() -> client.pullOne(topic, wait)).hasStackTraceContaining("missing stream recovery boundary");
        assertThatThrownBy(() -> peer.subscribe(topic, handler(m -> {}))).hasStackTraceContaining("missing stream recovery boundary");
        assertThatThrownBy(() -> adopt("0-0", "1", "0-0")).hasStackTraceContaining("position changed");
        assertThatThrownBy(() -> adopt(last, "0", "0-0")).hasStackTraceContaining("position changed");
        assertThatThrownBy(() -> adopt(last, "1", "9999999999999999999-0")).hasStackTraceContaining("invalid stream");
        assertThat(redis.hasKey(marker)).isFalse();
        assertThat(pending()).isOne();
        var winners = new AtomicInteger();
        Runnable attempt = () -> {
            try {
                assertThat(adopt(last, "1", "0-0")).isEqualTo("0-0");
                winners.incrementAndGet();
            } catch (RuntimeException e) {
                assertThat(e).hasStackTraceContaining("boundary already exists");
            }
        };
        CompletableFuture.allOf(CompletableFuture.runAsync(attempt, executor),
                CompletableFuture.runAsync(attempt, executor)).get(4, TimeUnit.SECONDS);
        assertThat(winners.get()).isOne();
        assertThat(redis.opsForValue().get(marker)).isEqualTo("0-0");
        peer.getConfig().setConsumeTimeout(Duration.ofMillis(10));
        var retry = peer.pullOne(topic, wait);
        assertThat(retry.getId()).isEqualTo(receipt.getId());
        assertThat(peer.ack(retry)).isTrue();
    }

    @Test
    void lostBoundaryStopsPushAndDelaysUntilRepaired() {
        var client = consumer();
        var keys = new StreamKeys(key());
        var processed = new ConcurrentLinkedQueue<String>();
        client.subscribe(topic, handler(m -> processed.add(m.getPayload())));
        client.start();
        producer.send(topic, "initial");
        await().atMost(Duration.ofSeconds(4)).until(() -> processed.size() == 1 && pending() == 0);
        redis.delete(keys.boundary(client.getConsumerGroup()));
        producer.sendDelayMessage(topic, "delayed", Duration.ofMillis(10));
        await().atMost(Duration.ofSeconds(4)).until(() -> !client.isRunning());
        assertThat(processed).containsExactly("initial");
        assertThat(redis.hasKey(keys.boundary(client.getConsumerGroup()))).isFalse();
        assertThat(redis.opsForZSet().zCard(keys.delayed())).isOne();
    }

    @Test
    void preUpgradePendingIsExcludedAcrossRestarts() {
        String group = properties.getStream().getConsumerGroup();
        producer.send(topic, "historical");
        redis.opsForStream().createGroup(key(), ReadOffset.from("0-0"), group);
        var old = redis.opsForStream().read(Consumer.from(group, "old"), StreamReadOptions.empty().count(1),
                StreamOffset.create(key(), ReadOffset.lastConsumed())).getFirst();
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(50));
        producer.send(topic, "new");
        assertThatThrownBy(() -> client.pullOne(topic, wait)).hasStackTraceContaining("missing stream recovery boundary");
        adopt(old.getId().getValue(), "1", old.getId().getValue());
        var current = client.pullOne(topic, wait);
        assertThat(current.getPayload()).isEqualTo("new");
        var restarted = consumer();
        restarted.getConfig().setConsumeTimeout(Duration.ofMillis(50));
        var retry = restarted.pullOne(topic, wait);
        assertThat(retry).isNotNull();
        assertThat(retry.getId()).isEqualTo(current.getId());
        assertThat(restarted.ack(retry)).isTrue();
        assertThat(restarted.pullOne(topic, Duration.ofMillis(100))).isNull();
        var remaining = redis.opsForStream().pending(key(), group);
        assertThat(remaining.getTotalPendingMessages()).isOne();
        assertThat(remaining.minRecordId()).isEqualTo(old.getId());
    }

    @Test
    void pausePreventsClaimUntilResume() {
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(70));
        var calls = new AtomicInteger();
        client.subscribe(topic, handler(message -> {
            if (calls.incrementAndGet() == 1) {
                client.pause();
                throw new IllegalStateException("暂停");
            }
        }));
        client.start();
        producer.send(topic, "retry");
        await().atMost(Duration.ofSeconds(2)).until(client::isPaused);
        await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(1)).until(() -> calls.get() == 1);
        client.resume();
        await().atMost(Duration.ofSeconds(2)).until(() -> calls.get() == 2 && pending() == 0);
    }

    @Test
    void limitAndExplicitRejectWriteFailureFirst() {
        var client = consumer();
        var keys = new StreamKeys(key());
        String failed = keys.failures(client.getConsumerGroup());
        client.getConfig().setMaxRetries(2);
        producer.send(Message.<String>builder().topic(topic).payload("limited").maxRetryCount(1).build());
        var original = client.pullOne(topic, wait);
        assertThat(client.nack(original, true)).isTrue();
        var retry = client.pullOne(topic, wait);
        assertThat(retry.getRetryCount()).isOne();
        assertThat(client.nack(retry, true)).isTrue();
        assertThat(pending()).isZero();
        assertThat(client.pullOne(topic, Duration.ofMillis(70))).isNull();
        var failure = redis.opsForStream().range(failed, Range.unbounded()).getFirst().getValue();
        assertThat(failure).containsEntry("reason", "retries_exhausted")
                .containsEntry("recordId", original.getHeaders().get("_recordId"))
                .containsEntry("messageId", original.getId()).containsEntry("deliveries", "2")
                .containsEntry("group", client.getConsumerGroup()).containsEntry("stream", key());
        assertThat(serializer.deserialize(failure.get("payload").toString()).getPayload()).isEqualTo("limited");

        producer.send(topic, "discard");
        assertThat(client.nack(client.pullOne(topic, wait), false)).isTrue();
        assertThat(pending()).isZero();
        assertThat(redis.opsForStream().range(failed, Range.unbounded()).getLast().getValue())
                .containsEntry("reason", "rejected").containsEntry("deliveries", "1");
    }

    @Test
    void failureStreamWriteErrorPreservesOriginalAndBlocksAutoAck() {
        var client = consumer();
        String failed = new StreamKeys(key()).failures(client.getConsumerGroup());
        redis.opsForValue().set(failed, "wrong-type");
        var rejected = new ConcurrentLinkedQueue<Boolean>();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(300));
        client.getConfig().setMaxRetries(0);
        client.subscribe(topic, handler(message -> rejected.add(client.nack(message, false))));
        client.start();
        producer.send(topic, "retain");
        await().atMost(Duration.ofSeconds(2)).until(() -> rejected.size() == 1
                && client.getStats().getProcessingCount() == 0);
        assertThat(rejected).containsExactly(false);
        assertThat(pending()).isOne();
        redis.delete(failed);
        await().atMost(Duration.ofSeconds(2)).until(() -> pending() == 0);
        assertThat(redis.opsForStream().size(failed)).isOne();
        assertThat(client.getStats().getSuccessCount()).isZero();
    }

    @Test
    void unavailableFailureStreamDoesNotBlockNewDeliveriesOrDiscardEarlierClaims() throws Exception {
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(120));
        producer.send(topic, "retry");
        producer.send(Message.<String>builder().topic(topic).payload("exhausted").maxRetryCount(0).build());
        assertThat(client.pull(topic, 2, wait)).hasSize(2);
        String failed = new StreamKeys(key()).failures(client.getConsumerGroup());
        redis.opsForValue().set(failed, "bad destination");
        Thread.sleep(160);
        producer.send(topic, "fresh");
        var batch = client.pull(topic, 3, wait);
        assertThat(batch).extracting(Message::getPayload).containsExactly("retry", "fresh");
        batch.forEach(message -> assertThat(client.ack(message)).isTrue());
        assertThat(pending()).isOne();
        redis.delete(failed);
        assertThat(client.pullOne(topic, Duration.ofMillis(100))).isNull();
        assertThat(pending()).isZero();
        assertThat(redis.opsForStream().size(failed)).isOne();
    }

    @Test
    void trimmedPendingMessageIsRecordedBeforeAcknowledge() {
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(120));
        producer.send(topic, "to-trim");
        var old = client.pullOne(topic, wait);
        redis.opsForStream().trim(key(), 0);
        assertThat(client.pullOne(topic, wait)).isNull();
        assertThat(pending()).isZero();
        var failure = redis.opsForStream().range(new StreamKeys(key()).failures(client.getConsumerGroup()),
                Range.unbounded()).getFirst().getValue();
        assertThat(failure).containsEntry("reason", "trimmed")
                .containsEntry("recordId", old.getHeaders().get("_recordId")).containsEntry("stream", key());
    }

    @Test
    void failedManualAcknowledgementDoesNotCountAsSuccess() {
        var client = consumer();
        var outcome = new ConcurrentLinkedQueue<Boolean>();
        client.subscribe(topic, handler(message -> {
            // 先交还重试资格，再模拟同一处理器的迟到确认。
            if (message.getRetryCount() == 0) {
                client.pause();
                outcome.add(client.nack(message, true));
                outcome.add(client.ack(message));
            }
        }));
        client.start();
        producer.send(topic, "v");
        await().atMost(Duration.ofSeconds(2)).until(() -> outcome.size() == 2
                && client.getStats().getProcessingCount() == 0);
        assertThat(outcome).containsExactly(true, false);
        assertThat(client.getStats().getSuccessCount()).isZero();
        assertThat(client.getStats().getFailedCount()).isOne();
        assertThat(pending()).isOne();
        client.resume();
        await().atMost(Duration.ofSeconds(2)).until(() -> pending() == 0);
    }

    @Test
    void manualPushTimesOutAndOnlyCurrentAttemptCanAcknowledge() {
        var client = consumer();
        client.getConfig().setAutoAck(false);
        client.getConfig().setConsumeTimeout(Duration.ofMillis(250));
        var arrivals = new ConcurrentLinkedQueue<Message<String>>();
        client.subscribe(topic, handler(arrivals::add));
        client.start();
        producer.send(topic, "v");
        await().atMost(Duration.ofSeconds(3)).until(() -> arrivals.size() == 2);
        assertThat(client.ack(arrivals.remove())).isFalse();
        assertThat(client.ack(arrivals.remove())).isTrue();
        assertThat(pending()).isZero();
    }

    @Test
    void legacyReadAfterActivationCanBeRecoveredByNewConsumer() {
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(100));
        producer.send(topic, "initialize");
        client.ack(client.pullOne(topic, wait));
        producer.send(topic, "old-app");
        redis.opsForStream().read(Consumer.from(client.getConsumerGroup(), "legacy-v1"),
                StreamReadOptions.empty().count(1), StreamOffset.create(key(), ReadOffset.lastConsumed()));
        var recovered = client.pullOne(topic, wait);
        assertThat(recovered.getPayload()).isEqualTo("old-app");
        assertThat(recovered.getRetryCount()).isOne();
        assertThat(client.ack(recovered)).isTrue();
    }

    @Test
    void failingPushUsesConfiguredBudgetWithoutRepublishing() {
        var client = consumer();
        client.getConfig().setConsumeTimeout(Duration.ofMillis(100));
        client.getConfig().setMaxRetries(1);
        var calls = new AtomicInteger();
        client.subscribe(topic, handler(message -> {
            calls.incrementAndGet();
            throw new IllegalStateException("business failure");
        }));
        client.start();
        producer.send(topic, "poison");
        String failed = new StreamKeys(key()).failures(client.getConsumerGroup());
        await().atMost(Duration.ofSeconds(3)).until(() -> redis.opsForStream().size(failed) == 1);
        assertThat(pending()).isZero();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(redis.opsForStream().size(key())).isOne();
        assertThat(redis.opsForStream().range(failed, Range.unbounded()).getFirst().getValue())
                .containsEntry("deliveries", "2").containsEntry("reason", "retries_exhausted");
    }

    @Test
    void rejectedMessageAndNewMessagesTakeTurns() {
        var client = consumer();
        producer.send(topic, "retry");
        var first = client.pullOne(topic, wait);
        assertThat(client.nack(first, true)).isTrue();
        producer.send(topic, "new");
        var second = client.pullOne(topic, wait);
        assertThat(second.getPayload()).isEqualTo("retry");
        assertThat(client.nack(second, true)).isTrue();
        var next = client.pullOne(topic, wait);
        assertThat(next.getPayload()).isEqualTo("new");
        assertThat(client.ack(next)).isTrue();
        assertThat(client.ack(client.pullOne(topic, wait))).isTrue();
    }

    private long pending() {
        return redis.opsForStream().pending(key(), properties.getStream().getConsumerGroup()).getTotalPendingMessages();
    }

    @Test
    void invalidPhysicalAddressFailsBeforeWriteOrGroupCreation() {
        var reader = consumer();
        for (String suffix : List.of("}", "{}")) {
            String name = topic + suffix;
            assertThat(producer.send(name, "a").isSuccess()).isFalse();
            assertThat(producer.sendDelayMessage(name, "a", Duration.ZERO).isSuccess()).isFalse();
            assertThat(producer.sendDelayMessage(name, "a", wait).isSuccess()).isFalse();
            assertThatThrownBy(() -> reader.pullOne(name, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
            assertThat(redis.hasKey(key() + suffix)).isFalse();
            assertThat(producer.send(name, "队列", "encoded").isSuccess()).isTrue();
            var encoded = reader.pull(name, "队列", 1, wait).getFirst();
            assertThat(reader.ack(encoded)).isTrue();
        }
        properties.setChannelPrefix("}prefix:");
        assertThat(producer.send(topic, "a").isSuccess()).isFalse();
        properties.setChannelPrefix("{租户}:");
        assertThat(producer.send(topic + "}", "ok").isSuccess()).isTrue();
        assertThat(reader.ack(reader.pullOne(topic + "}", wait))).isTrue();
    }

    @Test
    void timedPullChecksRequeuedCursorBeforeBlocking() {
        properties.getStream().setPollTimeout(1000);
        var blocks = new AtomicInteger();
        var reader = new RedisStreamConsumer<String>(redis, properties, serializer, listener, executor) {
            @Override List<ObjectRecord<String, String>> readRecords(String key, int count, long blockMillis) {
                if (blockMillis > 0) blocks.incrementAndGet();
                return super.readRecords(key, count, blockMillis);
            }
        };
        consumers.add(reader);
        reader.getConfig().setConsumeTimeout(Duration.ofSeconds(30));
        producer.send(topic, "first");
        producer.send(topic, "busy");
        var rows = reader.pull(topic, 2, wait);
        var previous = rows.getFirst();
        blocks.set(0);
        for (int attempt = 1; attempt <= 2; attempt++) {
            assertThat(reader.nack(previous, true)).isTrue();
            var retry = reader.pullOne(topic, Duration.ofMillis(200));
            assertThat(blocks).hasValue(0);
            assertThat(retry).isNotNull();
            assertThat(retry.getPayload()).isEqualTo("first");
            assertThat(retry.getRetryCount()).isEqualTo(attempt);
            assertThat(reader.ack(previous)).isFalse();
            previous = retry;
        }
        assertThat(reader.ack(previous)).isTrue();
        assertThat(reader.ack(rows.getLast())).isTrue();
        assertThat(reader.pullOne(topic, Duration.ofMillis(100))).isNull();
        assertThat(blocks).hasValue(1);
    }

    @Test
    void timedPullWrapsAcrossPagesAfterPeerRemovesCursor() {
        properties.getStream().setBatchSize(2);
        properties.getStream().setPollTimeout(1000);
        var peer = consumer();
        var reader = consumer();
        reader.getConfig().setConsumeTimeout(Duration.ofSeconds(30));
        for (int i = 0; i < 8; i++) producer.send(topic, "m" + i);
        var rows = peer.pull(topic, 8, wait);
        assertThat(rows).hasSize(8);
        for (int i = 0; i < 3; i++) assertThat(reader.pullOne(topic, Duration.ZERO)).isNull();
        assertThat(peer.ack(rows.get(5))).isTrue();
        assertThat(peer.nack(rows.get(3), true)).isTrue();
        assertThat(peer.nack(rows.get(4), true)).isTrue();
        var retries = reader.pull(topic, 2, Duration.ofMillis(200));
        assertThat(retries).extracting(Message::getPayload).containsExactly("m3");
        assertThat(reader.ack(retries.getFirst())).isTrue();
        assertThat(reader.pullOne(topic, Duration.ZERO).getPayload()).isEqualTo("m4");
    }

    @Test
    void nonBlockingPullAdvancesPastBusyRowsAndClaimsOnlyOne() {
        properties.getStream().setBatchSize(3);
        var reader = consumer();
        for (int i = 0; i < 8; i++) producer.send(topic, "m" + i);
        var rows = reader.pull(topic, 8, wait);
        assertThat(rows).hasSize(8);
        assertThat(reader.nack(rows.get(1), true)).isTrue();
        assertThat(reader.nack(rows.get(7), true)).isTrue();
        var first = reader.pullOne(topic, Duration.ZERO);
        assertThat(first.getPayload()).isEqualTo("m1");
        assertThat(reader.ack(first)).isTrue();
        assertThat(reader.pullOne(topic, Duration.ZERO)).isNull();
        var last = reader.pullOne(topic, Duration.ZERO);
        assertThat(last.getPayload()).isEqualTo("m7");
        assertThat(reader.ack(last)).isTrue();
        assertThat(reader.ack(rows.getFirst())).isTrue();
        assertThat(reader.ack(rows.get(7))).isFalse();
    }

    @Test
    void scanWindowCanExceedClaimLimitWithoutTakingExtraMessages() {
        var reader = consumer();
        for (int i = 0; i < 6; i++) producer.send(topic, "row" + i);
        var batch = reader.pull(topic, 6, wait);
        for (int i = 3; i < 6; i++) assertThat(reader.nack(batch.get(i), true)).isTrue();
        assertThat(reader.pull(topic, 2, Duration.ZERO)).extracting(Message::getPayload)
                .containsExactly("row3", "row4");
        var last = reader.pullOne(topic, Duration.ZERO);
        assertThat(last.getPayload()).isEqualTo("row5");
        assertThat(last.getRetryCount()).isOne();
    }
}
