package io.nebula.messaging.rabbitmq.producer;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Return;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.core.producer.MessageProducer;
import io.nebula.messaging.core.serializer.MessageSerializer;
import io.nebula.messaging.rabbitmq.config.RabbitMQProperties;
import io.nebula.messaging.rabbitmq.delay.DelayMessageProducer;
import io.nebula.messaging.rabbitmq.delay.DelayMessageResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * RabbitMQ 消息生产者实现
 *
 * @author nebula
 */
public class RabbitMQMessageProducer<T> implements MessageProducer<T> {

    private static final Logger logger = LoggerFactory.getLogger(RabbitMQMessageProducer.class);

    private final Connection connection;
    private final MessageSerializer messageSerializer;
    private final DelayMessageProducer delayMessageProducer;
    private final RabbitMQProperties.Producer publisher;

    private volatile OrderedPublisher orderedPublisher;
    private volatile ThreadPoolExecutor batchExecutor;

    private Duration timeout = Duration.ofSeconds(30);
    private volatile boolean started = false;
    private final AtomicLong sentCount = new AtomicLong();
    private final AtomicLong successCount = new AtomicLong();
    private final AtomicLong failedCount = new AtomicLong();
    private final AtomicLong totalElapsedTime = new AtomicLong();
    private final AtomicLong statsStartTime = new AtomicLong(System.currentTimeMillis());

    public RabbitMQMessageProducer(Connection connection, MessageSerializer messageSerializer, 
                                   DelayMessageProducer delayMessageProducer) {
        this(connection, messageSerializer, delayMessageProducer, new RabbitMQProperties.Producer());
    }

    public RabbitMQMessageProducer(Connection connection, MessageSerializer messageSerializer,
                                   DelayMessageProducer delayMessageProducer, RabbitMQProperties.Producer publisher) {
        this.publisher = publisher;
        this.connection = connection;
        this.messageSerializer = messageSerializer;
        this.delayMessageProducer = delayMessageProducer;
        initializePublishers();
    }

    private void initializePublishers() {
        orderedPublisher = new OrderedPublisher(connection, publisher.getOrderedChannels());
        int workers = publisher.getBatchConcurrency();
        batchExecutor = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(publisher.getBatchQueueCapacity()),
                Thread.ofPlatform().daemon().name("nebula-rabbit-batch-", 0).factory());
        batchExecutor.allowCoreThreadTimeOut(true);
    }

    @Override
    public SendResult send(Message<T> message) {
        return sendItem(message.getTopic(), message.getQueue(), message.getPayload(), message.getHeaders(),
                message.getTag(), null);
    }

    @Override
    public SendResult send(String topic, T payload) {
        return send(topic, null, payload, null);
    }

    @Override
    public SendResult send(String topic, String queue, T payload) {
        return send(topic, queue, payload, null);
    }

    @Override
    public SendResult send(String topic, T payload, Map<String, String> headers) {
        return send(topic, null, payload, headers);
    }

    @Override
    public SendResult send(String topic, String queue, T payload, Map<String, String> headers) {
        return sendItem(topic, queue, payload, headers, null, null);
    }

    /**
     * 统一发送实现
     *
     * @param tag 指定队列时仅保留为元数据，未指定队列时用于主题路由
     */
    private SendResult sendItem(String topic, String queue, T payload, Map<String, String> headers,
                                String tag, String shardKey) {
        long startTime = System.currentTimeMillis();
        String messageId = generateMessageId();
        Exception failure = null;
        try {
            OrderedPublisher ordered = orderedPublisher;
            if (ordered == null) {
                throw new IllegalStateException("生产者已停止，未发送");
            }
            byte[] body = messageSerializer.serialize(payload);
            AMQP.BasicProperties properties = buildMessageProperties(messageId, headers, tag);
            if (orderedPublisher != ordered) {
                throw new IllegalStateException("生产者已停止，未发送");
            }
            if (shardKey != null) {
                ordered.publish(topic, queue, shardKey, properties, body, publisher.getConfirmTimeout());
            } else {
                publishOnce(topic, queue, tag, properties, body);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            failure = e;
            logger.error("Failed to send message: topic={}, queue={}, messageId={}", topic, queue, messageId, e);
        }
        long elapsed = System.currentTimeMillis() - startTime;
        recordSend(failure == null, elapsed);
        return new RabbitMQSendResult(failure == null, messageId, topic, queue, startTime, elapsed,
                failure == null ? null : "Failed to send message: " + failure.getMessage(), failure);
    }

    private void publishOnce(String topic, String queue, String tag, AMQP.BasicProperties properties, byte[] body)
            throws IOException, InterruptedException, TimeoutException {
        Channel channel = connection.createChannel();
        if (channel == null) {
            throw new IOException("RabbitMQ 没有可用的发布通道");
        }
        try {
            if (queue != null && !queue.isBlank()) {
                publishToQueue(channel, queue, properties, body);
            } else {
                declareExchangeIfNotExists(channel, topic);
                channel.basicPublish(topic, tag != null && !tag.isBlank() ? tag : topic, properties, body);
            }
        } finally {
            closeChannel(channel);
        }
    }

    static void closeChannel(Channel channel) {
        try {
            channel.close();
        } catch (Exception closeFailure) {
            // 关闭失败不能改变已完成的发布结果，否则调用方可能重复发送。
            try {
                channel.abort();
            } catch (Exception abortFailure) {
                closeFailure.addSuppressed(abortFailure);
            }
            logger.warn("关闭 RabbitMQ 发布通道失败", closeFailure);
        }
    }

    @Override
    public CompletableFuture<SendResult> sendAsync(Message<T> message) {
        return CompletableFuture.supplyAsync(() -> send(message));
    }

    @Override
    public CompletableFuture<SendResult> sendAsync(String topic, T payload) {
        return CompletableFuture.supplyAsync(() -> send(topic, payload));
    }

    @Override
    public CompletableFuture<SendResult> sendAsync(String topic, String queue, T payload) {
        return CompletableFuture.supplyAsync(() -> send(topic, queue, payload));
    }

    @Override
    public SendResult sendDelayMessage(String topic, T payload, Duration delay) {
        if (delayMessageProducer == null) {
            logger.warn("DelayMessageProducer not available, sending immediately");
            return send(topic, payload);
        }
        
        DelayMessageResult result = delayMessageProducer.send(topic, payload, delay);
        return convertDelayResult(result);
    }

    @Override
    public SendResult sendDelayMessage(String topic, String queue, T payload, Duration delay) {
        if (delayMessageProducer == null) {
            logger.warn("DelayMessageProducer not available, sending immediately");
            return send(topic, queue, payload);
        }
        
        DelayMessageResult result = delayMessageProducer.send(topic, queue, payload, delay);
        return convertDelayResult(result);
    }
    
    /**
     * 转换延时消息结果为标准发送结果
     */
    private SendResult convertDelayResult(DelayMessageResult delayResult) {
        recordSend(delayResult.isSuccess(), delayResult.getElapsedTime());
        return new RabbitMQSendResult(
                delayResult.isSuccess(),
                delayResult.getMessageId(),
                null, // topic
                null, // queue
                delayResult.getTimestamp(),
                delayResult.getElapsedTime(),
                delayResult.getErrorMessage(),
                delayResult.getException()
        );
    }

    @Override
    public SendResult sendOrderedMessage(String topic, T payload, String shardKey) {
        return sendOrderedMessage(topic, null, payload, shardKey);
    }

    @Override
    public SendResult sendOrderedMessage(String topic, String queue, T payload, String shardKey) {
        if (shardKey == null || shardKey.isBlank()) {
            throw new IllegalArgumentException("分片键不能为空");
        }
        String targetQueue = queue == null || queue.isBlank() ? null : queue;
        if (targetQueue == null && (topic == null || topic.isBlank())) {
            throw new IllegalArgumentException("消息主题不能为空");
        }
        return sendItem(topic, targetQueue, payload, null, null, shardKey);
    }

    @Override
    public SendResult sendTransactionMessage(String topic, T payload, TransactionCallback callback) {
        // RabbitMQ 的事务消息实现相对复杂，这里提供基础版本
        throw new UnsupportedOperationException("RabbitMQ 适配器暂不支持事务消息");
    }

    @Override
    public BatchSendResult sendBatch(List<Message<T>> messages) {
        requireBatch(messages);
        return sendItems(messages, batchExecutor);
    }

    @Override
    public BatchSendResult sendBatch(String topic, List<T> payloads) {
        requireBatch(payloads);
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("消息主题不能为空");
        }
        return sendBatch(payloads.stream().map(payload -> Message.of(topic, payload)).toList());
    }

    private static void requireBatch(List<?> items) {
        if (items == null) {
            throw new IllegalArgumentException("批量消息列表不能为 null");
        }
    }

    private BatchSendResult sendItems(List<Message<T>> messages, ThreadPoolExecutor executor) {
        long start = System.nanoTime();
        List<SendResult> results = new ArrayList<>(messages.size());
        for (Message<T> message : messages) {
            String reason = null;
            if (Thread.currentThread().isInterrupted()) {
                reason = "线程已中断，未发送";
            } else if (executor.isShutdown()) {
                reason = "生产者已停止，未发送";
            } else if (message == null || message.getTopic() == null || message.getTopic().isBlank()
                    || message.getPayload() == null) {
                reason = "消息、主题或载荷为空，未发送";
            }
            if (reason == null) {
                results.add(send(message));
            } else {
                recordSend(false, 0);
                results.add(new RabbitMQSendResult(false, generateMessageId(),
                        message == null ? null : message.getTopic(), message == null ? null : message.getQueue(),
                        System.currentTimeMillis(), 0, reason, null));
            }
        }
        return new BatchResult(List.copyOf(results), results.stream().filter(r -> !r.isSuccess()).toList(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    @Override
    public CompletableFuture<BatchSendResult> sendBatchAsync(List<Message<T>> messages) {
        ThreadPoolExecutor executor = batchExecutor;
        try {
            requireBatch(messages);
            List<Message<T>> snapshot = messages.stream().map(this::snapshot).toList();
            BatchTask task = new BatchTask(() -> sendItems(snapshot, executor), new CompletableFuture<>());
            executor.execute(task);
            return task.future();
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private Message<T> snapshot(Message<T> message) {
        if (message == null) {
            return null;
        }
        return Message.<T>builder().topic(message.getTopic()).queue(message.getQueue()).tag(message.getTag())
                .headers(new HashMap<>(message.getHeaders())).payload(message.getPayload()).build();
    }

    private record BatchTask(Supplier<BatchSendResult> action, CompletableFuture<BatchSendResult> future)
            implements Runnable {
        @Override
        public void run() {
            if (!future.isDone()) {
                try {
                    future.complete(action.get());
                } catch (Throwable failure) {
                    future.completeExceptionally(failure);
                }
            }
        }
    }

    private record BatchResult(List<SendResult> results, List<SendResult> failures, long elapsed)
            implements BatchSendResult {
        public boolean isAllSuccess() { return failures.isEmpty(); }
        public int getSuccessCount() { return results.size() - failures.size(); }
        public int getFailedCount() { return failures.size(); }
        public int getTotalCount() { return results.size(); }
        public List<SendResult> getResults() { return results; }
        public List<SendResult> getFailedResults() { return failures; }
        public long getElapsedTime() { return elapsed; }
    }

    @Override
    public SendResult sendBroadcast(String topic, T payload) {
        // 广播消息通过fanout类型的交换机实现
        return send(topic, payload);
    }

    @Override
    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    @Override
    public Duration getTimeout() {
        return timeout;
    }

    @Override
    public boolean isAvailable() {
        return connection != null && connection.isOpen() && started;
    }

    @Override
    public synchronized void start() {
        if (orderedPublisher == null) {
            initializePublishers();
        }
        started = true;
        logger.info("RabbitMQ Message Producer started");
    }

    @Override
    public void stop() {
        List<Runnable> pending;
        synchronized (this) {
            started = false;
            OrderedPublisher current = orderedPublisher;
            if (current == null) {
                return;
            }
            orderedPublisher = null;
            pending = batchExecutor.shutdownNow();
            current.close();
        }
        // 完成 Future 可能同步调用业务回调，不能占用生命周期锁。
        for (Runnable runnable : pending) {
            BatchTask task = (BatchTask) runnable;
            task.future().completeExceptionally(new RejectedExecutionException("生产者已停止，未发送"));
        }
        logger.info("RabbitMQ Message Producer stopped");
    }

    /**
     * 关闭生产者
     */
    public void close() {
        stop();
    }

    @Override
    public ProducerStats getStats() {
        return new RabbitMQProducerStats();
    }

    private void recordSend(boolean success, long elapsedTime) {
        sentCount.incrementAndGet();
        totalElapsedTime.addAndGet(elapsedTime);
        if (success) {
            successCount.incrementAndGet();
        } else {
            failedCount.incrementAndGet();
        }
    }

    // 私有方法

    private String generateMessageId() {
        return "MSG_" + UUID.randomUUID();
    }

    private void declareExchangeIfNotExists(Channel channel, String exchangeName) throws IOException {
        channel.exchangeDeclare(exchangeName, "topic", true, false, null);
    }

    private void declareQueueIfNotExists(Channel channel, String queueName) throws IOException {
        channel.queueDeclare(queueName, true, false, false, null);
    }

    private void publishToQueue(Channel channel, String queue, AMQP.BasicProperties properties, byte[] body)
            throws IOException, InterruptedException, TimeoutException {
        boolean confirms = publisher.isPublisherConfirms();
        boolean mandatory = publisher.isPublisherReturns();
        long timeoutMillis = publisher.getConfirmTimeout();
        if (confirms && timeoutMillis <= 0) {
            throw new IllegalArgumentException("发布确认超时必须大于 0 毫秒");
        }
        declareQueueIfNotExists(channel, queue);
        if (confirms) {
            channel.confirmSelect();
        }
        AtomicReference<Return> returned = new AtomicReference<>();
        if (mandatory) {
            channel.addReturnListener(returned::set);
        }
        // 默认交换机按物理队列名寻址，避免主题交换机上的历史绑定和通配订阅误收。
        channel.basicPublish("", queue, mandatory, properties, body);
        if (confirms) {
            awaitConfirm(channel, timeoutMillis);
        }
        checkReturn(returned.get());
    }

    static void awaitConfirm(Channel channel, long timeoutMillis)
            throws IOException, InterruptedException, TimeoutException {
        try {
            if (!channel.waitForConfirms(timeoutMillis)) {
                throw new IOException("RabbitMQ 拒绝确认发布");
            }
        } catch (TimeoutException e) {
            throw new TimeoutException("发布确认超时，发送结果未知");
        }
    }

    static void checkReturn(Return rejection) throws IOException {
        if (rejection != null) {
            throw new IOException("消息被退回: " + rejection.getReplyCode() + " " + rejection.getReplyText());
        }
    }

    private AMQP.BasicProperties buildMessageProperties(String messageId, Map<String, String> headers, String tag) {
        AMQP.BasicProperties.Builder builder = new AMQP.BasicProperties.Builder()
            .messageId(messageId)
            .timestamp(new java.util.Date())
            .deliveryMode(2); // 持久化消息

        Map<String, Object> metadata = headers == null ? new HashMap<>() : new HashMap<>(headers);
        if (tag != null && !tag.isBlank()) {
            metadata.put("x-nebula-tag", tag);
        }
        if (!metadata.isEmpty()) {
            builder.headers(metadata);
        }

        return builder.build();
    }

    // 内部类

    private static class RabbitMQSendResult implements SendResult {
        private final boolean success;
        private final String messageId;
        private final String topic;
        private final String queue;
        private final long timestamp;
        private final long elapsedTime;
        private final String errorMessage;
        private final Throwable exception;

        public RabbitMQSendResult(boolean success, String messageId, String topic, String queue, 
                                 long timestamp, long elapsedTime, String errorMessage, Throwable exception) {
            this.success = success;
            this.messageId = messageId;
            this.topic = topic;
            this.queue = queue;
            this.timestamp = timestamp;
            this.elapsedTime = elapsedTime;
            this.errorMessage = errorMessage;
            this.exception = exception;
        }

        @Override
        public boolean isSuccess() { return success; }
        
        @Override
        public String getMessageId() { return messageId; }
        
        @Override
        public String getTopic() { return topic; }
        
        @Override
        public String getQueue() { return queue; }
        
        @Override
        public long getTimestamp() { return timestamp; }
        
        @Override
        public String getErrorMessage() { return errorMessage; }
        
        @Override
        public Throwable getException() { return exception; }
        
        @Override
        public long getElapsedTime() { return elapsedTime; }
    }

    private class RabbitMQProducerStats implements ProducerStats {
        @Override
        public long getSentCount() { return sentCount.get(); }
        
        @Override
        public long getSuccessCount() { return successCount.get(); }
        
        @Override
        public long getFailedCount() { return failedCount.get(); }
        
        @Override
        public double getSuccessRate() {
            long sent = sentCount.get();
            return sent == 0 ? 0.0 : (double) successCount.get() / sent;
        }
        
        @Override
        public double getAverageElapsedTime() {
            long sent = sentCount.get();
            return sent == 0 ? 0.0 : (double) totalElapsedTime.get() / sent;
        }
        
        @Override
        public long getStartTime() { return statsStartTime.get(); }
        
        @Override
        public void reset() {
            sentCount.set(0);
            successCount.set(0);
            failedCount.set(0);
            totalElapsedTime.set(0);
            statsStartTime.set(System.currentTimeMillis());
        }
    }
}
