package io.nebula.messaging.core.consumer;

/** 支持按订阅传入参数的消费者。空队列由适配器按主题或标签推导。 */
public interface SubscriptionAwareConsumer<T> extends MessageConsumer<T> {

    record Subscription(String topic, String queue, String tag, boolean autoAck) {}

    void subscribe(Subscription subscription, MessageHandler<T> handler);
}
