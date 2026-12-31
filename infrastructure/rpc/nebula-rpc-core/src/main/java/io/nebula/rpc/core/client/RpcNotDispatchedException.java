package io.nebula.rpc.core.client;

import java.net.ConnectException;

/** 发现或传输层确认尚未发出请求的瞬时故障。 */
public final class RpcNotDispatchedException extends RuntimeException {

    public RpcNotDispatchedException(String message, Throwable cause) {
        super(message, cause);
    }

    /** Netty 等可能包装建连失败。仅接受明确的 ConnectException，排除其建连超时子类。 */
    public static boolean isConnectionRefused(Throwable cause) {
        return cause instanceof ConnectException
                && (cause.getClass() == ConnectException.class
                || (cause.getCause() != null && cause.getCause().getClass() == ConnectException.class));
    }
}
