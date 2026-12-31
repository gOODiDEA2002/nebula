package io.nebula.messaging.rabbitmq.producer;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.Return;

import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 同一目标和分片键在同一串行区受理，直到本次发布确认后才允许下一条进入。
 * 通道数固定，物理通道按需创建，连接由外部管理。
 */
final class OrderedPublisher implements AutoCloseable {
    private final Connection connection;
    private final Lane[] lanes;
    private volatile boolean closed;

    OrderedPublisher(Connection connection, int count) {
        this.connection = connection;
        lanes = new Lane[count];
        Arrays.setAll(lanes, i -> new Lane());
    }

    void publish(String topic, String queue, String shardKey, AMQP.BasicProperties properties,
                 byte[] body, long timeout) throws IOException, InterruptedException, TimeoutException {
        if (timeout <= 0) {
            throw new IllegalArgumentException("发布确认超时必须大于 0 毫秒");
        }
        String destination = queue == null ? topic : queue;
        Lane lane = lanes[Math.floorMod(Objects.hash(destination, shardKey), lanes.length)];
        lane.lock.lockInterruptibly();
        try {
            if (closed) {
                throw new IllegalStateException("生产者已停止，未发送");
            }
            if (lane.session == null || !lane.session.usable()) {
                lane.release();
                lane.session = new Session(connection.createChannel());
                lane.session.initialize();
            }
            lane.session.publish(topic, queue, properties, body, timeout);
        } catch (IOException | InterruptedException | TimeoutException | RuntimeException failure) {
            // 超时或断线后旧确认不能用于判断下一次发布，不重发本条消息。
            lane.release();
            throw failure;
        } finally {
            lane.lock.unlock();
        }
    }

    @Override
    public void close() {
        closed = true;
        for (Lane lane : lanes) {
            lane.lock.lock();
            try {
                lane.release();
            } finally {
                lane.lock.unlock();
            }
        }
    }

    private static final class Lane {
        final ReentrantLock lock = new ReentrantLock(true);
        Session session;

        void release() {
            if (session != null) {
                RabbitMQMessageProducer.closeChannel(session.channel);
                session = null;
            }
        }
    }

    private static final class Session {
        private final Channel channel;
        private volatile boolean disconnected;
        private volatile Pending pending;

        Session(Channel channel) throws IOException {
            if (channel == null) {
                throw new IOException("RabbitMQ 没有可用的发布通道");
            }
            this.channel = channel;
        }

        void initialize() throws IOException {
            // 自动恢复后同一个 Channel 对象可能已切换底层通道，旧会话永久失效。
            channel.addShutdownListener(cause -> disconnected = true);
            channel.confirmSelect();
            channel.addReturnListener(this::onReturn);
        }

        boolean usable() {
            return !disconnected && channel.isOpen();
        }

        void onReturn(Return rejection) {
            // 回调在连接的 I/O 线程中执行，不能等待发布者持有的锁。
            Pending current = pending;
            if (current != null && rejection.getProperties() != null
                    && current.messageId.equals(rejection.getProperties().getMessageId())) {
                current.rejection = rejection;
            }
        }

        void publish(String topic, String queue, AMQP.BasicProperties properties, byte[] body, long timeout)
                throws IOException, InterruptedException, TimeoutException {
            if (queue == null) {
                channel.exchangeDeclare(topic, "topic", true, false, null);
            } else {
                channel.queueDeclare(queue, true, false, false, null);
            }
            Pending current = new Pending(properties.getMessageId());
            pending = current;
            try {
                channel.basicPublish(queue == null ? topic : "", queue == null ? topic : queue, true, properties, body);
                RabbitMQMessageProducer.awaitConfirm(channel, timeout);
                if (disconnected) {
                    throw new IOException("发布通道已断开，发送结果未知");
                }
                RabbitMQMessageProducer.checkReturn(current.rejection);
            } finally {
                pending = null;
            }
        }
    }

    private static final class Pending {
        final String messageId;
        volatile Return rejection;

        Pending(String messageId) {
            this.messageId = messageId;
        }
    }
}
