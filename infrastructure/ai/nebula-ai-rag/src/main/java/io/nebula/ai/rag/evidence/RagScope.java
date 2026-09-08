package io.nebula.ai.rag.evidence;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/** 服务端必需范围；多个条件为 AND，IN 内的值为 OR，不做字符串化降级。 */
public final class RagScope {
    private RagScope() { }

    public enum Operator { EQ, IN }
    public enum ValueType { STRING, BOOLEAN, NUMBER }

    public record Capability(String key, Operator operator, ValueType valueType) {
        public Capability {
            EvidenceValues.identifier(key);
            Objects.requireNonNull(operator);
            Objects.requireNonNull(valueType);
        }
    }

    public record Constraint(Capability capability, List<Object> values) {
        public Constraint {
            Objects.requireNonNull(capability);
            values = List.copyOf(values);
            if (values.isEmpty() || values.size() > 100
                    || (capability.operator() == Operator.EQ && values.size() != 1)) {
                throw new IllegalArgumentException("INVALID_SCOPE_VALUES");
            }
            for (Object value : values) {
                boolean valid = switch (capability.valueType()) {
                    case STRING -> value instanceof String text && !text.isBlank() && text.length() <= 256;
                    case BOOLEAN -> value instanceof Boolean;
                    case NUMBER -> value instanceof BigDecimal number && number.precision() <= 1_000
                            && Math.abs((long) number.scale()) <= 1_000;
                };
                if (!valid) throw new IllegalArgumentException("INVALID_SCOPE_TYPE");
                if (value instanceof String text) EvidenceValues.text(text, 256, false);
            }
        }
    }
}
