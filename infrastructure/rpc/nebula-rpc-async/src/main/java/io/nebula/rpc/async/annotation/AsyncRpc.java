package io.nebula.rpc.async.annotation;

import java.lang.annotation.*;

/**
 * 标记RPC方法为异步执行
 * 
 * <p>使用示例：
 * <pre>{@code
 * @RpcClient
 * public interface DataProcessRpcClient {
 *     @AsyncRpc(timeout = 600)  // 异步执行，超时10分钟
 *     AsyncRpcResult<ProcessResult> processData(ProcessRequest request);
 * }
 * }</pre>
 * 
 * @author Nebula Framework
 * @since 2.1.0
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AsyncRpc {
    
    /**
     * 从执行开始计算的总时限（秒），含重试与等待。0 表示不限制，超时不能保证远端已撤销。
     */
    long timeout() default 0;
    
    /**
     * 仅自动重试能确认请求尚未发出的瞬时故障
     */
    boolean retry() default false;
    
    /**
     * 首次尝试之外的最大重试次数，不得为负数
     */
    int maxRetries() default 3;
}
