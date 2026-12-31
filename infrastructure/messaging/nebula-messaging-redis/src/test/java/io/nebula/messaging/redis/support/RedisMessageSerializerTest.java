package io.nebula.messaging.redis.support;

import io.nebula.messaging.core.message.Message;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RedisMessageSerializerTest {

    private final RedisMessageSerializer serializer = new RedisMessageSerializer();

    @Test
    void typedPayloadRoundTripsWithoutDegradingToMap() {
        Message<TestPayload> message = Message.of("orders", new TestPayload("order-1", 3));

        Message<TestPayload> restored = serializer.deserialize(
                serializer.serialize(message), TestPayload.class);

        assertThat(restored.getPayload()).isInstanceOf(TestPayload.class);
        assertThat(restored.getPayload().getId()).isEqualTo("order-1");
        assertThat(restored.getPayload().getQuantity()).isEqualTo(3);
    }

    record Receipt(List<BigDecimal> amounts) {}

    @Test
    void taggedDecimalsRetainValueAndScaleIncludingExponents() {
        var expected = new Receipt(List.of(new BigDecimal("123456789012345.6789"),
                new BigDecimal("1.2000"), new BigDecimal("3.450E+7")));
        var message = Message.of("orders", null, " ", expected);
        message.getHeaders().put("tag", "ok");
        String json = serializer.serialize(message);
        assertThat(serializer.deserializeTagged(json, Integer.class, "other")).isNull();
        assertThat(serializer.deserializeTagged(json, Receipt.class, "ok").getPayload()).isEqualTo(expected);
        assertThat(serializer.deserializeTagged(json, Receipt.class, "*").getPayload()).isEqualTo(expected);
    }

    @Test
    void publicObjectHelpersRemainCompatible() {
        TestPayload restored = serializer.deserializeObject(
                serializer.serializeObject(new TestPayload("order-2", 5)), TestPayload.class);

        assertThat(restored.getId()).isEqualTo("order-2");
        assertThat(restored.getQuantity()).isEqualTo(5);
    }

    static class TestPayload {
        private String id;
        private int quantity;

        TestPayload() {
        }

        TestPayload(String id, int quantity) {
            this.id = id;
            this.quantity = quantity;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public int getQuantity() {
            return quantity;
        }

        public void setQuantity(int quantity) {
            this.quantity = quantity;
        }
    }
}
