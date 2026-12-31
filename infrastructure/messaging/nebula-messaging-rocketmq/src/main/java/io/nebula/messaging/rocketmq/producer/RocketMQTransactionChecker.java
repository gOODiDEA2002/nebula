package io.nebula.messaging.rocketmq.producer;

import io.nebula.messaging.core.producer.MessageProducer.TransactionResult;

/**
 * 从共享业务记录只读查询事务终态，禁止重放本地事务。首次业务回调收到的消息 ID
 * 即 transactionId，应与业务变更原子保存。没有凭据时返回 UNKNOWN。
 */
@FunctionalInterface
public interface RocketMQTransactionChecker {
    TransactionResult check(String producerGroup, String topic, String transactionId) throws Exception;
}
