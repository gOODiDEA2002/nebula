package io.nebula.messaging.redis.annotation;

import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.consumer.RedisMessageConsumer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.*;

class RedisMessageHandlerProcessorTest {
    record Order(int id) {}

    @SuppressWarnings("unchecked")
    private final RedisMessageConsumer<Object> consumer = mock(RedisMessageConsumer.class);
    private final RedisMessageHandlerProcessor processor = new RedisMessageHandlerProcessor(consumer, Runnable::run);

    @Test
    void incompatibleExplicitTypeFailsBeforeSubscription() {
        class Direct {
            @RedisMessageHandler(channel = "a", payloadType = String.class)
            void receive(Order value) {}
        }
        class Wrapped {
            @RedisMessageHandler(channel = "a", payloadType = String.class)
            void receive(Message<Order> value) {}
        }
        for (Object bean : List.of(new Direct(), new Wrapped())) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> processor.postProcessAfterInitialization(bean, "incompatible"))
                    .withMessageContaining("receive");
        }
        verifyNoInteractions(consumer);
    }

    @Test
    void unresolvedAndNestedTypesKeepTheDefaultAndConcreteTypesAreAvailableAtRegistration() {
        class Handlers {
            @RedisMessageHandler(channel = "nested") void nested(Message<List<Order>> message) {}
            @RedisMessageHandler(channel = "any") void any(Object obj) {}
            @RedisMessageHandler(channel = "wildcard") void wildcard(Message<?> message) {}
            @RedisMessageHandler(channel = "explicit", payloadType = Order.class) void explicit(Object value) {}
            @RedisMessageHandler(channel = "direct") void direct(Order order) {}
            @RedisMessageHandler(channel = "wrapped") void wrapped(Message<Order> message) {}
        }
        processor.postProcessAfterInitialization(new Handlers(), "handlers");
        for (String channel : List.of("nested", "any", "wildcard")) {
            verify(consumer).subscribe(eq(channel), argThat(handler -> handler.getMessageType().equals(Object.class)));
        }
        for (String channel : List.of("direct", "explicit", "wrapped")) {
            verify(consumer).subscribe(eq(channel), argThat(handler -> handler.getMessageType().equals(Order.class)));
        }
    }
}
