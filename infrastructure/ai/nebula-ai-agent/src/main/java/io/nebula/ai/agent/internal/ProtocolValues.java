package io.nebula.ai.agent.internal;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 公共值类型共用的内部不变量，不属于业务策略。 */
public final class ProtocolValues {
    private ProtocolValues() { }

    public static void version(String value) {
        if (!"1.0".equals(value)) throw invalid("VERSION");
    }

    public static void id(String value) {
        if (value == null || value.isBlank() || value.length() > 128) throw invalid("ID");
    }

    public static void ids(String... values) {
        for (String value : values) id(value);
    }

    public static List<String> uniqueIds(List<String> values, int maximum) {
        values = List.copyOf(values);
        values.forEach(ProtocolValues::id);
        if (values.size() > maximum || Set.copyOf(values).size() != values.size()) throw invalid("DUPLICATE_OR_LIMIT");
        return values;
    }

    public static void utc(String value) {
        if (value == null || value.length() > 40 || !value.endsWith("Z")) throw invalid("UTC");
        Instant.parse(value);
    }

    public static IllegalArgumentException invalid(String code) {
        return new IllegalArgumentException("RUN_PROTOCOL_" + code);
    }
}
