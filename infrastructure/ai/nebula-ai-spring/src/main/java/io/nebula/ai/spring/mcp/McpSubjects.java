package io.nebula.ai.spring.mcp;

import java.util.List;
import java.util.Map;

/**
 * 调用主体解析（NB-07）。
 * <p>
 * 计划与来源共用同一份主体解析，保证执行器的回执核对（主体集合一致）在远端来源上同样成立。
 */
@FunctionalInterface
public interface McpSubjects {

    List<String> of(Map<String, Object> arguments);
}
