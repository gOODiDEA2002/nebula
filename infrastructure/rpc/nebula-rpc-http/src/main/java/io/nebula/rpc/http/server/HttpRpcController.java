package io.nebula.rpc.http.server;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import io.nebula.rpc.core.message.RpcRequest;
import io.nebula.rpc.core.message.RpcResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.BridgeMethodResolver;
import org.springframework.core.ResolvableType;
import org.springframework.util.ClassUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.lang.reflect.Method;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;

/**
 * HTTP RPC 控制器
 * 处理 HTTP RPC 请求,通过反射调用注册的服务
 *
 * @author Nebula Framework
 * @since 2.0.0
 */
@Slf4j
@RestController
@RequestMapping("/rpc")
public class HttpRpcController {

    /** RPC 端点访问 token 的请求头名。 */
    public static final String AUTH_TOKEN_HEADER = "X-Nebula-Rpc-Token";

    private final HttpRpcServer rpcServer;
    private final ObjectMapper objectMapper;
    private final String authToken;

    public HttpRpcController(HttpRpcServer rpcServer, ObjectMapper objectMapper) {
        this(rpcServer, objectMapper, "");
    }

    public HttpRpcController(HttpRpcServer rpcServer, ObjectMapper objectMapper, String authToken) {
        this.rpcServer = rpcServer;
        this.objectMapper = objectMapper;
        this.authToken = authToken == null ? "" : authToken;
    }

    /**
     * 处理RPC请求
     */
    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RpcResponse> handleRpcRequest(@RequestBody RpcRequest request,
                                                        jakarta.servlet.http.HttpServletRequest httpRequest) {
        if (!authToken.isEmpty()) {
            String provided = httpRequest.getHeader(AUTH_TOKEN_HEADER);
            boolean pass = provided != null && java.security.MessageDigest.isEqual(
                    authToken.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    provided.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!pass) {
                log.warn("RPC 请求 token 校验失败: requestId={}, service={}",
                        request.getRequestId(), request.getServiceName());
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(RpcResponse.error(request.getRequestId(), "RPC 鉴权失败"));
            }
        }

        log.debug("收到RPC请求: requestId={}, service={}, method={}",
                request.getRequestId(), request.getServiceName(), request.getMethodName());

        try {
            // 查找服务实现
            Object serviceImpl = rpcServer.getServiceRegistry().get(request.getServiceName());
            if (serviceImpl == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(RpcResponse.error(request.getRequestId(), "服务未找到: " + request.getServiceName()));
            }

            // 通过反射调用方法（支持接口/实现类参数类型兼容匹配）
            int arity = request.getParameters() == null ? 0 : request.getParameters().length;
            if (request.getParameterTypes() != null && request.getParameterTypes().length != arity) {
                return ResponseEntity.badRequest()
                        .body(RpcResponse.error(request.getRequestId(), "参数数量与签名不符"));
            }
            Class<?> target = AopUtils.getTargetClass(serviceImpl);
            Method method = findMethod(serviceImpl.getClass(), target, request.getMethodName(),
                    request.getParameterTypes(), arity);
            if (method == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(RpcResponse.error(request.getRequestId(), "方法未找到: " + request.getMethodName()));
            }

            // 使用方法的泛型参数类型做深度转换（处理 List<Dto> 等嵌套泛型场景）
            Object[] convertedParams;
            try {
                convertedParams = convertParameters(request.getParameters(), businessMethod(method, target), target);
            } catch (RuntimeException invalid) {
                log.warn("RPC 参数转换失败: method={}, error={}", method, invalid.getMessage());
                return ResponseEntity.badRequest()
                        .body(RpcResponse.error(request.getRequestId(), "参数与业务方法声明不符"));
            }

            // 执行方法
            Object result = method.invoke(serviceImpl, convertedParams);

            // 返回响应
            return ResponseEntity.ok(RpcResponse.success(request.getRequestId(), result));

        } catch (Exception e) {
            log.error("RPC调用失败: requestId={}, service={}, method={}",
                    request.getRequestId(), request.getServiceName(), request.getMethodName(), e);
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(RpcResponse.error(request.getRequestId(), "RPC调用失败: " + cause.getMessage()));
        }
    }

    /**
     * 查找方法。
     * <p>
     * 参数类型仅以"全限定类名字符串"参与匹配（比对目标类已声明方法的参数类型名），
     * 不对请求携带的类名做 {@code Class.forName}，杜绝任意类加载。
     * <p>
     * 1. 名称 + 参数数量 + 声明参数类型名精确匹配；
     * 2. 名称 + 参数数量匹配（类型名对不上或缺失时兜底）。
     */
    Method findMethod(Class<?> clazz, String methodName, String[] parameterTypes) {
        return findMethod(clazz, clazz, methodName, parameterTypes, parameterTypes == null ? -1 : parameterTypes.length);
    }

    private Method findMethod(Class<?> clazz, Class<?> target, String methodName, String[] parameterTypes, int paramCount) {

        // 策略1: 方法名 + 参数数量 + 声明参数类型名逐一精确匹配（仅按名字比对，不加载类）
        if (parameterTypes != null) {
            for (Method m : clazz.getMethods()) {
                if (!m.getName().equals(methodName)) continue;
                Class<?>[] declaredTypes = m.getParameterTypes();
                if (declaredTypes.length != paramCount) continue;

                boolean allMatch = true;
                for (int i = 0; i < declaredTypes.length; i++) {
                    if (!declaredTypes[i].getName().equals(parameterTypes[i])) {
                        allMatch = false;
                        break;
                    }
                }
                if (allMatch) {
                    log.debug("类型名精确匹配: method={}", methodName);
                    return m;
                }
            }
        }

        // JDK 代理可能只暴露擦除签名。按目标类绑定后的参数类型区分重载，
        // 仅返回原代理可见的方法；没有具体签名时仍要求业务方法唯一。
        Method candidate = null;
        Method business = null;
        boolean ambiguous = false;
        boolean matched = false;
        for (Method exposed : clazz.getMethods()) {
            if (!exposed.getName().equals(methodName)) continue;
            if (paramCount >= 0 && exposed.getParameterCount() != paramCount) continue;
            Method actual = businessMethod(exposed, target);
            boolean exact = parameterTypes != null && matchesBoundSignature(actual, target, parameterTypes);
            if (matched && !exact) continue;
            if (exact && !matched) {
                matched = true;
                ambiguous = false;
            } else if (business != null && !business.equals(actual)) {
                ambiguous = true;
            }
            business = actual;
            candidate = exposed;
        }
        if (ambiguous) {
            log.warn("RPC 请求签名无法区分重载: method={}", methodName);
            return null;
        }
        return candidate;
    }

    private static boolean matchesBoundSignature(Method method, Class<?> target, String[] signature) {
        if (method.isBridge()) return false;
        var owner = ResolvableType.forClass(target).as(method.getDeclaringClass());
        Type[] types = method.getGenericParameterTypes();
        for (int i = 0; i < types.length; i++) {
            Class<?> resolved = ResolvableType.forType(types[i], owner).resolve();
            if (resolved == null || !resolved.getName().equals(signature[i])) return false;
        }
        return true;
    }

    // 只借用实现类的参数声明，实际调用始终使用原代理上的可见方法。
    private static Method businessMethod(Method exposed, Class<?> target) {
        Method method = ClassUtils.getMostSpecificMethod(exposed, target);
        if (java.lang.reflect.Proxy.isProxyClass(method.getDeclaringClass())) {
            method = ClassUtils.getInterfaceMethodIfPossible(method);
        }
        return BridgeMethodResolver.findBridgedMethod(method);
    }

    private Object[] convertParameters(Object[] parameters, Method method, Class<?> target) {
        if (parameters == null || parameters.length == 0) return parameters;
        if (method.isBridge()) throw new IllegalArgumentException("无法解析桥接方法");
        var factory = objectMapper.getTypeFactory();
        var owner = factory.constructType(target).findSuperType(method.getDeclaringClass());
        if (owner == null) throw new IllegalArgumentException("无法确定业务类型");
        Type[] types = method.getGenericParameterTypes();
        Object[] converted = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            requireBound(types[i], target);
            JavaType type = factory.resolveMemberType(types[i], owner.getBindings());
            if (parameters[i] == null && type.isPrimitive()) {
                throw new IllegalArgumentException("基本类型参数不能为空");
            }
            converted[i] = parameters[i] == null ? null : objectMapper.convertValue(parameters[i], type);
        }
        return converted;
    }

    // 未绑定的 T 不能按 Object 接收，否则可能把 Map 传入期望业务对象的代码。
    private static void requireBound(Type type, Class<?> target) {
        if (type instanceof TypeVariable<?> variable) {
            if (!(variable.getGenericDeclaration() instanceof Class<?> owner)
                    || ResolvableType.forType(variable, ResolvableType.forClass(target).as(owner)).resolve() == null) {
                throw new IllegalArgumentException("泛型参数未绑定: " + variable);
            }
        } else if (type instanceof ParameterizedType parameterized) {
            for (Type argument : parameterized.getActualTypeArguments()) requireBound(argument, target);
        } else if (type instanceof GenericArrayType array) {
            requireBound(array.getGenericComponentType(), target);
        } else if (type instanceof WildcardType wildcard) {
            for (Type bound : wildcard.getUpperBounds()) requireBound(bound, target);
        }
    }
}
