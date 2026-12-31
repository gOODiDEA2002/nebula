package io.nebula.messaging.redis.annotation;

import io.nebula.messaging.core.consumer.MessageHandler;
import io.nebula.messaging.core.message.Message;
import io.nebula.messaging.redis.consumer.RedisMessageConsumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.util.StringUtils;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * RedisMessageHandler 注解处理器
 * <p>
 * 扫描 Bean 中标注了 @RedisMessageHandler 的方法，并自动注册为消息监听器。
 * </p>
 */
@Slf4j
public class RedisMessageHandlerProcessor implements BeanPostProcessor {

    private final ObjectFactory<RedisMessageConsumer<?>> messageConsumerFactory;
    private final ObjectFactory<Executor> asyncExecutorFactory;

    public RedisMessageHandlerProcessor(ObjectFactory<RedisMessageConsumer<?>> messageConsumerFactory,
                                        ObjectFactory<Executor> asyncExecutorFactory) {
        this.messageConsumerFactory = messageConsumerFactory;
        this.asyncExecutorFactory = asyncExecutorFactory;
    }

    /**
     * 兼容直接构造处理器的旧用法。
     */
    public RedisMessageHandlerProcessor(RedisMessageConsumer<?> messageConsumer, Executor asyncExecutor) {
        this(() -> messageConsumer, () -> asyncExecutor);
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        Class<?> targetClass = bean.getClass();

        ReflectionUtils.doWithMethods(targetClass, method -> {
            RedisMessageHandler annotation = AnnotationUtils.findAnnotation(method, RedisMessageHandler.class);
            if (annotation != null) {
                processHandler(bean, method, annotation);
            }
        });

        return bean;
    }

    /**
     * 处理单个消息处理器方法
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void processHandler(Object bean, Method method, RedisMessageHandler annotation) {
        String channel = annotation.channel();
        String pattern = annotation.pattern();

        if (!StringUtils.hasText(channel) && !StringUtils.hasText(pattern)) {
            log.warn("@RedisMessageHandler 注解必须指定 channel 或 pattern: {}.{}", 
                    bean.getClass().getSimpleName(), method.getName());
            return;
        }

        if (StringUtils.hasText(channel) && StringUtils.hasText(pattern)) {
            log.warn("@RedisMessageHandler 注解不能同时指定 channel 和 pattern: {}.{}", 
                    bean.getClass().getSimpleName(), method.getName());
            return;
        }

        RedisMessageConsumer<?> messageConsumer = messageConsumerFactory.getObject();
        Executor asyncExecutor = annotation.async() ? asyncExecutorFactory.getObject() : null;
        MessageHandler<?> handler = createHandler(bean, method, annotation, asyncExecutor);

        // 注册订阅
        if (StringUtils.hasText(channel)) {
            log.info("注册 Redis 消息处理器: channel={}, method={}.{}", 
                    channel, bean.getClass().getSimpleName(), method.getName());
            ((RedisMessageConsumer) messageConsumer).subscribe(channel, handler);
        } else {
            log.info("注册 Redis 消息处理器: pattern={}, method={}.{}", 
                    pattern, bean.getClass().getSimpleName(), method.getName());
            ((RedisMessageConsumer) messageConsumer).subscribePattern(pattern, handler);
        }
    }

    private static Class<?> resolvePayloadType(Method method, Class<?> explicit) {
        if (method.getParameterCount() == 0) {
            return explicit;
        }
        Type payload = method.getGenericParameterTypes()[0];
        if (Message.class.isAssignableFrom(method.getParameterTypes()[0])) {
            payload = payload instanceof ParameterizedType wrapper && wrapper.getRawType() == Message.class
                    ? wrapper.getActualTypeArguments()[0] : Object.class;
        }
        // 嵌套泛型无法由 Class 表示，保留无类型读取，只在显式声明时校验外层类型。
        if (explicit == Object.class) {
            return payload instanceof Class<?> type ? type : Object.class;
        }
        Type expected = payload instanceof ParameterizedType nested ? nested.getRawType() : payload;
        if (expected instanceof Class<?> type && !ClassUtils.isAssignable(type, explicit)) {
            throw new IllegalArgumentException("Redis 消息载荷类型 " + explicit.getName() + " 与方法参数不兼容: " + method);
        }
        return explicit;
    }

    /**
     * 创建消息处理器
     */
    @SuppressWarnings("unchecked")
    private <T> MessageHandler<T> createHandler(Object bean, Method method, RedisMessageHandler annotation,
                                                Executor asyncExecutor) {
        boolean async = annotation.async();
        boolean throwOnError = annotation.throwOnError();
        Class<?> payloadType = resolvePayloadType(method, annotation.payloadType());

        return new RedisMessageConsumer.ScopedHandler<T>() {
            @Override
            public void handle(Message<T> message, BooleanSupplier active) {
                Runnable task = () -> {
                    if (!active.getAsBoolean()) return;
                    try {
                        method.setAccessible(true);
                        
                        // 根据方法参数类型决定传递什么
                        if (method.getParameterCount() == 0) {
                            method.invoke(bean);
                        } else if (method.getParameterCount() == 1) {
                            Class<?> paramType = method.getParameterTypes()[0];
                            if (Message.class.isAssignableFrom(paramType)) {
                                method.invoke(bean, message);
                            } else {
                                // 直接传递载荷
                                method.invoke(bean, message.getPayload());
                            }
                        } else {
                            log.warn("消息处理方法参数数量不正确: {}.{}", 
                                    bean.getClass().getSimpleName(), method.getName());
                        }
                    } catch (Exception e) {
                        log.error("消息处理失败: method={}.{}, error={}", 
                                bean.getClass().getSimpleName(), method.getName(), e.getMessage(), e);
                        if (throwOnError) {
                            throw new RuntimeException("消息处理失败", e);
                        }
                    }
                };

                if (async && asyncExecutor != null) {
                    asyncExecutor.execute(task);
                } else {
                    task.run();
                }
            }

            @Override
            @SuppressWarnings("unchecked")
            public Class<T> getMessageType() {
                return (Class<T>) payloadType;
            }
        };
    }
}
