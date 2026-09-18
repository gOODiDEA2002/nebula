package io.nebula.ai.agent.tool;

import java.time.Instant;

import static io.nebula.ai.agent.internal.ProtocolValues.id;

/** 来源无副作用检查得到的写计划；身份、run、tool 和 operationId 由执行器补齐。 */
public record ToolEffectPreparation(String targetRef, String beforeHash,
                                    String intendedAfterHash, String preparedAt) {
    public ToolEffectPreparation {
        id(targetRef);
        ToolEffectIntent.requireHash(beforeHash);
        ToolEffectIntent.requireHash(intendedAfterHash);
        if (preparedAt == null || preparedAt.length() > 40 || !preparedAt.endsWith("Z")) {
            throw new IllegalArgumentException("INVALID_EFFECT_TIME");
        }
        Instant.parse(preparedAt);
    }
}
