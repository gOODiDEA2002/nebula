package io.nebula.messaging.rocketmq.producer;

import io.nebula.messaging.core.producer.MessageProducer.TransactionResult;
import io.nebula.messaging.core.serializer.JsonMessageSerializer;
import io.nebula.messaging.rocketmq.config.RocketMQProperties;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static java.util.concurrent.TimeUnit.SECONDS;

@EnabledIfEnvironmentVariable(named = "NEBULA_TEST_ROCKETMQ_ADDR", matches = ".+")
class RocketMQTransactionIntegrationTest {
    @Test void aFreshProducerRecoversBothOutcomesFromTheBusinessTableWithoutSending() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String topic = "NebulaTx" + suffix;
        var properties = new RocketMQProperties();
        properties.setNameServer(System.getenv("NEBULA_TEST_ROCKETMQ_ADDR"));
        String group = "NebulaProducer" + suffix;
        properties.getProducer().setGroup(group);
        String url = "jdbc:h2:mem:" + suffix;
        var invocations = new AtomicInteger();
        Map<String, String> answers = new ConcurrentHashMap<>();
        var client = new DefaultMQPullConsumer("reader" + suffix);
        client.setNamesrvAddr(properties.getNameServer());
        client.setInstanceName("reader" + suffix);
        try (var database = DriverManager.getConnection(url); var statement = database.createStatement()) {
            statement.execute("create table tx (grp varchar, topic varchar, id varchar primary key, outcome varchar)");
            var first = producer(properties, "a" + suffix, null);
            try {
                for (String outcome : new String[]{"COMMIT", "ROLLBACK"}) {
                    var result = first.sendTransactionMessage(topic, outcome, message -> {
                        invocations.incrementAndGet();
                        try (var insert = database.prepareStatement("insert into tx values (?, ?, ?, ?)")) {
                            insert.setString(1, group + "-tx");
                            insert.setString(2, topic);
                            insert.setString(3, message.getId());
                            insert.setString(4, outcome);
                            insert.executeUpdate();
                        } catch (SQLException failure) { throw new AssertionError(failure); }
                        return TransactionResult.UNKNOWN;
                    });
                    assertThat(result.getErrorMessage()).contains("事务结果待确认", result.getMessageId());
                }
            } finally { first.stop(); }
            var second = producer(properties, "b" + suffix, (g, t, id) -> {
                try (var read = DriverManager.getConnection(url);
                     var query = read.prepareStatement("select outcome from tx where grp=? and topic=? and id=?")) {
                    query.setString(1, g);
                    query.setString(2, t);
                    query.setString(3, id);
                    try (var rows = query.executeQuery()) {
                        if (!rows.next()) return TransactionResult.UNKNOWN;
                        answers.put(id, rows.getString(1));
                        return TransactionResult.valueOf(rows.getString(1));
                    }
                }
            });
            try {
                second.start();
                await().atMost(55, SECONDS).untilAsserted(() ->
                        assertThat(answers.values()).containsExactlyInAnyOrder("COMMIT", "ROLLBACK"));
                client.start();
                await().during(2, SECONDS).atMost(15, SECONDS).untilAsserted(() -> {
                    var delivered = new ArrayList<String>();
                    for (var queue : client.fetchSubscribeMessageQueues(topic)) {
                        var pull = client.pull(queue, "*", 0, 16);
                        if (pull.getMsgFoundList() != null) pull.getMsgFoundList().forEach(msg ->
                                delivered.add(new String(msg.getBody(), StandardCharsets.UTF_8)));
                    }
                    assertThat(delivered).singleElement().asString().contains("COMMIT").doesNotContain("ROLLBACK");
                });
                assertThat(invocations).hasValue(2);
                System.out.println("rocket-live callbacks=2 recovered=2 commitDelivered=1 rollbackDelivered=0");
            } finally {
                client.shutdown();
                second.stop();
            }
        }
    }

    private static RocketMQMessageProducer<String> producer(RocketMQProperties properties, String instance,
                                                            RocketMQTransactionChecker checker) {
        var nativeProducer = new DefaultMQProducer(properties.getProducer().getGroup());
        nativeProducer.setNamesrvAddr(properties.getNameServer());
        nativeProducer.setInstanceName(instance);
        return new RocketMQMessageProducer<>(nativeProducer, new JsonMessageSerializer(), properties, checker);
    }
}
