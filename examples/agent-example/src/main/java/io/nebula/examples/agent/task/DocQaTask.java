package io.nebula.examples.agent.task;

import io.nebula.ai.agent.model.AgentModelProfile;
import io.nebula.ai.agent.model.AgentRunRequest;
import io.nebula.ai.agent.model.AgentTaskBinding;
import io.nebula.ai.agent.model.TaskPolicyVersion;
import io.nebula.ai.agent.model.TaskUpdate;
import io.nebula.ai.agent.model.ValidatedProposal;
import io.nebula.ai.agent.schema.SchemaRegistry;
import io.nebula.ai.agent.tool.ToolBinding;
import io.nebula.ai.agent.tool.ToolDecision;
import io.nebula.ai.agent.tool.ToolResultLimits;
import io.nebula.examples.agent.tool.DocumentExcerptProjector;
import io.nebula.examples.agent.tool.DocumentLookup;
import io.nebula.examples.agent.tool.DocumentLookupSource;
import io.nebula.examples.agent.tool.DocumentScopePlanner;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 任务定义：把策略、工具目录、Schema、模型档案与修复预算装配成一次运行的固定绑定。
 *
 * <p>绑定一旦生成就不可变，并随快照一起持久化版本号。改工具目录、改投影白名单、改状态结构，
 * 都必须同时改 {@link TaskPolicyVersion} 里对应的版本，否则旧快照会被新规则重新解释。</p>
 */
public final class DocQaTask {
    public static final String TASK_ID = "doc_qa";
    public static final String TASK_VERSION = "1";
    /** 状态结构版本：state schema 变更时必须递增。 */
    public static final String STATE_SCHEMA_VERSION = "1";
    /** 业务制品结构版本：EVIDENCE / ANSWER 结构变更时必须递增。 */
    public static final String ARTIFACT_SCHEMA_VERSION = "1";

    /** 取证阶段：允许调用文档检索工具。 */
    public static final String PHASE_GATHER = "GATHER";
    /** 收尾阶段：不再允许工具调用，模型只能依据已接受的证据给出终稿。 */
    public static final String PHASE_ANSWER = "ANSWER";
    /** 失败阶段：策略判定无法继续。 */
    public static final String PHASE_FAILED = "FAILED";
    /** 档案标识与模型名都是示例内的假模型，不指向任何真实服务。 */
    public static final String PROFILE_ID = "example-deterministic";
    public static final String MODEL = "example-fake-model";

    /** 运行输入结构：多一个字段或少一个字段都会在运行开始前被拒。 */
    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("question", "collection", "documentRef"),
            "properties", Map.of(
                    "question", Map.of("type", "string", "minLength", 1, "maxLength", 512),
                    "collection", Map.of("type", "string", "minLength", 1, "maxLength", 64),
                    "documentRef", Map.of("type", "string", "minLength", 1, "maxLength", 128)));

    private static final Map<String, Object> STATE_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("lastToolStatus"),
            "properties", Map.of(
                    "lastToolStatus", Map.of("type", "string", "minLength", 1, "maxLength", 32),
                    "documentRef", Map.of("type", "string", "maxLength", 128),
                    "excerpt", Map.of("type", "string", "maxLength", 4096)));

    private static final Map<String, Object> EVIDENCE_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("documentRef", "title", "fullText"),
            "properties", Map.of(
                    "documentRef", Map.of("type", "string"),
                    "title", Map.of("type", "string"),
                    "fullText", Map.of("type", "string")));

    private static final Map<String, Object> ANSWER_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("answer", "documentRef"),
            "properties", Map.of(
                    "answer", Map.of("type", "string", "minLength", 1),
                    "documentRef", Map.of("type", "string")));

    /** 模型终稿结构：结构不合格时框架按修复预算重试，语义是否达标仍由策略判断。 */
    private static final Map<String, Object> PROPOSAL_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false,
            "required", List.of("answer", "citations"),
            "properties", Map.of(
                    "answer", Map.of("type", "string", "minLength", 1),
                    "citations", Map.of("type", "array", "items", Map.of("type", "string"))));

    private DocQaTask() { }

    public static TaskPolicyVersion version() {
        return new TaskPolicyVersion(TASK_ID, TASK_VERSION, DocumentLookup.CATALOG_REVISION,
                STATE_SCHEMA_VERSION, ARTIFACT_SCHEMA_VERSION, DocumentLookup.PROJECTION_VERSION);
    }

    public static AgentTaskBinding binding(DocumentLookupSource source, Clock clock) {
        var tool = new ToolBinding(DocumentLookup.descriptor(), source, new DocumentScopePlanner(),
                new DocumentExcerptProjector(), new ToolResultLimits(262_144, 16_384), Duration.ofSeconds(5));
        return new AgentTaskBinding(version(), PHASE_GATHER, new DocQaTaskPolicy(clock),
                // 调用级许可：本示例统一放行，真实应用可在这里按用户、阶段或参数再拒一次。
                (run, resolved, invocation) -> ToolDecision.allow(),
                List.of(tool), new DocQaPrompts(), DocQaTask::initialize,
                SchemaRegistry.compile(INPUT_SCHEMA), SchemaRegistry.compile(STATE_SCHEMA),
                Map.of("EVIDENCE:1.0", SchemaRegistry.compile(EVIDENCE_SCHEMA),
                        "ANSWER:1.0", SchemaRegistry.compile(ANSWER_SCHEMA)),
                ValidatedProposal.register("doc_qa_answer", "1", PROPOSAL_SCHEMA),
                new AgentModelProfile(PROFILE_ID, MODEL, 512, 32_768, Duration.ofSeconds(5), 0),
                1, Duration.ofMinutes(10), false);
    }

    private static TaskUpdate initialize(AgentRunRequest request, io.nebula.ai.agent.model.AgentExecutionContext context) {
        return new TaskUpdate("1.0", request.runId(), Map.of("lastToolStatus", "NONE"), List.of(), List.of());
    }
}
