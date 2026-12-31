package io.nebula.messaging.redis.support;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import io.nebula.messaging.core.exception.MessageSerializationException;
import io.nebula.messaging.core.message.Message;
import lombok.extern.slf4j.Slf4j;

/**
 * Redis 消息序列化器
 * <p>
 * 使用 Jackson 进行 JSON 序列化/反序列化
 * </p>
 */
@Slf4j
public class RedisMessageSerializer {

    private final ObjectMapper objectMapper;

    public RedisMessageSerializer() {
        this.objectMapper = JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
                .build();
    }

    public RedisMessageSerializer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 序列化消息为 JSON 字符串
     *
     * @param message 消息对象
     * @return JSON 字符串
     */
    public String serialize(Message<?> message) {
        try {
            return objectMapper.writeValueAsString(message);
        } catch (JacksonException e) {
            throw new MessageSerializationException("消息序列化失败", e);
        }
    }

    /**
     * 反序列化 JSON 字符串为消息对象
     *
     * @param json JSON 字符串
     * @param <T>  载荷类型
     * @return 消息对象
     */
    @SuppressWarnings("unchecked")
    public <T> Message<T> deserialize(String json) {
        try {
            return objectMapper.readValue(json, Message.class);
        } catch (JacksonException e) {
            throw new MessageSerializationException("消息反序列化失败", e);
        }
    }

    /**
     * 反序列化 JSON 字符串为指定类型的消息对象
     *
     * @param json        JSON 字符串
     * @param payloadType 载荷类型
     * @param <T>         载荷泛型
     * @return 消息对象
     */
    public <T> Message<T> deserialize(String json, Class<T> payloadType) {
        if (payloadType == null || payloadType == Object.class) {
            return deserialize(json);
        }
        try {
            return objectMapper.readValue(json,
                    objectMapper.getTypeFactory().constructParametricType(Message.class, payloadType));
        } catch (JacksonException e) {
            throw new MessageSerializationException("消息反序列化失败: payloadType=" + payloadType.getName(), e);
        }
    }

    /**
     * 仅标签订阅使用。先读取消息信封，匹配后才转换业务载荷。
     * 返回 null 表示本订阅明确过滤，信封或业务载荷损坏则抛出异常。
     */
    public <T> Message<T> deserializeTagged(String json, Class<T> payloadType, String tag) {
        Message<JsonNode> envelope = deserialize(json, JsonNode.class);
        if (envelope == null || envelope.getTopic() == null || envelope.getTopic().isBlank()) {
            throw new IllegalArgumentException("标签订阅消息缺少主题");
        }
        String actual = envelope.getTag();
        if (actual == null || actual.isBlank()) {
            actual = envelope.getHeaders().get("tag");
        }
        if (!"*".equals(tag) && !tag.equals(actual)) {
            return null;
        }

        // 此信封仅在本方法中持有，替换唯一的泛型字段后再交给订阅者。
        @SuppressWarnings("unchecked")
        Message<T> message = (Message<T>) (Message<?>) envelope;
        var type = objectMapper.getTypeFactory().constructType(payloadType == null ? Object.class : payloadType);
        message.setPayload(objectMapper.convertValue(envelope.getPayload(), type));
        return message;
    }

    /**
     * 序列化普通对象。
     */
    public String serializeObject(Object object) {
        try {
            return objectMapper.writeValueAsString(object);
        } catch (JacksonException e) {
            throw new MessageSerializationException("对象序列化失败", e);
        }
    }

    /**
     * 反序列化普通对象。
     */
    public <T> T deserializeObject(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JacksonException e) {
            throw new MessageSerializationException("对象反序列化失败", e);
        }
    }

    /**
     * 获取内部 ObjectMapper
     */
    public ObjectMapper getObjectMapper() {
        return objectMapper;
    }
}
