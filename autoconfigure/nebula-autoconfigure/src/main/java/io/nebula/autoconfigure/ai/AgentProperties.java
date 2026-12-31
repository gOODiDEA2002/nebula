package io.nebula.autoconfigure.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** 仅配置进程资源；任务时间、Token、权限和模型档案仍由应用显式提供。 */
@ConfigurationProperties(prefix = "nebula.ai.agent", ignoreUnknownFields = false)
public class AgentProperties {
    private boolean enabled;
    private final Pool modelPool = new Pool(1, 16);
    private final Pool ledgerPool = new Pool(4, 16);
    private final Pool sourcePool = new Pool(4, 16);
    private final RagPool ragPool = new RagPool();
    private final Events events = new Events();
    private final ControlledWrite controlledWrite = new ControlledWrite();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Pool getModelPool() { return modelPool; }
    public Pool getLedgerPool() { return ledgerPool; }
    public Pool getSourcePool() { return sourcePool; }
    public RagPool getRagPool() { return ragPool; }
    public Events getEvents() { return events; }
    public ControlledWrite getControlledWrite() { return controlledWrite; }

    void validate() {
        modelPool.validate(); sourcePool.validate(); ledgerPool.validate();
        if (ragPool.isEnabled()) ragPool.validate();
        if (events.capacity < 1 || events.capacity > 1_024 || events.drainTimeout == null
                || events.drainTimeout.isNegative() || events.drainTimeout.compareTo(Duration.ofSeconds(5)) > 0) {
            throw new IllegalArgumentException("INVALID_AGENT_EVENT_RESOURCES");
        }
    }

    public static class Pool {
        private int concurrency;
        private int queueCapacity;
        public Pool(int concurrency, int queueCapacity) { this.concurrency = concurrency; this.queueCapacity = queueCapacity; }
        public int getConcurrency() { return concurrency; }
        public void setConcurrency(int concurrency) { this.concurrency = concurrency; }
        public int getQueueCapacity() { return queueCapacity; }
        public void setQueueCapacity(int queueCapacity) { this.queueCapacity = queueCapacity; }
        void validate() {
            if (concurrency < 1 || concurrency > 256 || queueCapacity < 0 || queueCapacity > 65_536) {
                throw new IllegalArgumentException("INVALID_AGENT_POOL_RESOURCES");
            }
        }
    }

    public static final class RagPool extends Pool {
        private boolean enabled;
        public RagPool() { super(4, 16); }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    public static final class Events {
        private int capacity = 128;
        private Duration drainTimeout = Duration.ofMillis(100);
        public int getCapacity() { return capacity; }
        public void setCapacity(int capacity) { this.capacity = capacity; }
        public Duration getDrainTimeout() { return drainTimeout; }
        public void setDrainTimeout(Duration drainTimeout) { this.drainTimeout = drainTimeout; }
    }

    public static final class ControlledWrite {
        private boolean enabled;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }
}
