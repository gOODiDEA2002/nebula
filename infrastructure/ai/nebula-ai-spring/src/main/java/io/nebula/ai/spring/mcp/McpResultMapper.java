package io.nebula.ai.spring.mcp;

import java.util.Map;

/**
 * 远端结果解释器（NB-07）。
 * <p>
 * 映射版本随登记固定，运行期不切换；没有原文直通的默认实现，未登记映射器的工具不会被暴露。
 */
public interface McpResultMapper {

    /** 映射版本；进入来源观测的 sourceVersion，运行期不得变化。 */
    String version();

    /** 把远端文本与结构化结果解释为受控视图；无可解释内容时返回空 Map。 */
    Map<String, Object> map(McpRemoteResult result);
}
