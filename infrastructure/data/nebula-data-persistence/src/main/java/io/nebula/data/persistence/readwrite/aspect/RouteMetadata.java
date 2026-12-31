package io.nebula.data.persistence.readwrite.aspect;

import io.nebula.data.persistence.readwrite.DataSourceType;
import io.nebula.data.persistence.readwrite.annotation.ReadDataSource;
import io.nebula.data.persistence.readwrite.annotation.WriteDataSource;
import org.springframework.aop.support.AopUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按目标类解析路由。匹配和调用共用同一批声明，冲突在调用时报告，不影响其他方法。 */
final class RouteMetadata {
    record Selection(String cluster, DataSourceType type, int priority) {}

    private static final ClassValue<RouteMetadata> CACHE = new ClassValue<>() {
        @Override
        protected RouteMetadata computeValue(Class<?> target) {
            return new RouteMetadata(target);
        }
    };

    static RouteMetadata of(Class<?> target) {
        return CACHE.get(target);
    }

    private final Class<?> target;
    private final Map<Method, List<AnnotatedElement>> methods = new HashMap<>();
    private final List<AnnotatedElement> types = new ArrayList<>();

    private RouteMetadata(Class<?> target) {
        this.target = target;
        // 实现类及父类优先。其余按接口继承距离分层，同一层的所有声明都要检查。
        for (Class<?> type = target; type != null && type != Object.class; type = type.getSuperclass()) {
            collect(Set.of(type));
        }
        Set<Class<?>> visited = new LinkedHashSet<>();
        Set<Class<?>> level = new LinkedHashSet<>();
        Class<?> owner = target;
        while (owner != null || !level.isEmpty()) {
            Set<Class<?>> parents = new LinkedHashSet<>();
            if (owner != null) {
                parents.addAll(List.of(owner.getInterfaces()));
                owner = owner.getSuperclass();
            }
            for (Class<?> type : level) {
                parents.addAll(List.of(type.getInterfaces()));
            }
            parents.removeAll(visited);
            if (!parents.isEmpty()) {
                collect(parents);
                visited.addAll(parents);
            }
            level = parents;
        }
    }

    private void collect(Set<Class<?>> level) {
        boolean includeType = types.isEmpty();
        Map<Method, List<AnnotatedElement>> local = new HashMap<>();
        for (Class<?> type : level) {
            if (type.getName().startsWith("java.")) {
                continue;
            }
            if (includeType && declared(type)) {
                types.add(type);
            }
            for (Method method : type.getDeclaredMethods()) {
                if (method.isBridge() || Modifier.isStatic(method.getModifiers())
                        || Modifier.isPrivate(method.getModifiers()) || !declared(method)) {
                    continue;
                }
                Method specific = AopUtils.getMostSpecificMethod(method, target);
                if (!methods.containsKey(specific)) {
                    local.computeIfAbsent(specific, ignored -> new ArrayList<>()).add(method);
                }
            }
        }
        methods.putAll(local);
    }

    private static boolean declared(AnnotatedElement element) {
        return element.isAnnotationPresent(ReadDataSource.class) || element.isAnnotationPresent(WriteDataSource.class);
    }

    boolean hasDeclarations() {
        return !types.isEmpty() || !methods.isEmpty();
    }

    boolean matches(Method method) {
        return !types.isEmpty() || (!methods.isEmpty()
                && methods.containsKey(AopUtils.getMostSpecificMethod(method, target)));
    }

    Selection select(Method method) {
        Selection type = resolve(method, types);
        if (methods.isEmpty()) {
            return type;
        }
        Selection specific = resolve(method, methods.get(AopUtils.getMostSpecificMethod(method, target)));
        return specific == null || type != null && type.priority() > specific.priority() ? type : specific;
    }

    private static Selection resolve(Method invoked, List<AnnotatedElement> elements) {
        if (elements == null || elements.isEmpty()) {
            return null;
        }
        Annotation declaration = null;
        for (AnnotatedElement element : elements) {
            ReadDataSource read = element.getDeclaredAnnotation(ReadDataSource.class);
            WriteDataSource write = element.getDeclaredAnnotation(WriteDataSource.class);
            if (read != null && write != null) {
                throw new IllegalStateException("同一位置不能同时声明读库和写库: " + element);
            }
            var next = read != null ? read : write;
            if (declaration != null && !declaration.equals(next)) {
                throw new IllegalStateException("方法 " + invoked + " 的路由声明冲突: " + elements);
            }
            declaration = next;
        }
        if (declaration instanceof ReadDataSource read) {
            return new Selection(read.cluster(), DataSourceType.READ, read.priority());
        }
        var write = (WriteDataSource) declaration;
        return new Selection(write.cluster(), DataSourceType.WRITE, write.priority());
    }
}
