package io.nebula.examples.agent;

import io.nebula.ai.agent.budget.ExecutionBudget;
import io.nebula.ai.agent.context.AgentModelExecutor;
import io.nebula.ai.agent.context.SourceExecutionPool;
import io.nebula.ai.agent.metrics.NoopAgentMetrics;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.schema.ProtocolCodec;
import io.nebula.ai.agent.schema.ProtocolJson;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.agent.tool.ToolEffectOwnerKey;
import io.nebula.ai.agent.tool.ToolEffectRecord;
import io.nebula.ai.spring.agent.SpringAiAgentRuntime;
import io.nebula.examples.agent.port.*;
import io.nebula.examples.agent.support.*;
import io.nebula.examples.agent.task.DocumentMaintenanceTask;
import io.nebula.examples.agent.tool.DocumentFaults;
import io.nebula.examples.agent.tool.DocumentMaintenanceToolCatalog;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.*;

/** 可重启的真实模型 CLI：init、run、inspect、reconcile 分开执行。 */
public final class DocumentMaintenanceApplication {
    private static final String APPLICATION = "agent-example";
    private static final String PRINCIPAL = "document-maintenance-cli";
    private static final String USER = "local-demo-user";
    private static final String SCOPE_DIGEST = "document-maintenance-scopes-v1";

    private DocumentMaintenanceApplication() { }

    public static void main(String[] arguments) throws Exception {
        try {
            Arguments args = Arguments.parse(arguments);
            switch (args.command()) {
                case "init" -> initialize(args);
                case "run" -> run(args);
                case "inspect" -> inspect(args, false);
                case "reconcile" -> inspect(args, true);
                default -> throw new IllegalArgumentException("COMMAND_REQUIRED: init|run|inspect|reconcile");
            }
        } catch (RuntimeException failure) {
            System.err.println("ERROR " + failure.getMessage());
            System.exit(2);
        }
    }

    private static void initialize(Arguments args) {
        ExampleWorkspace workspace = ExampleWorkspace.initialize(args.root(), args.required("session"));
        System.out.println(ProtocolJson.write(Map.of("status", "INITIALIZED", "session", args.required("session"),
                "document", workspace.document().toString())));
    }

    private static void run(Arguments args) throws Exception {
        String session = args.required("session");
        String mode = args.required("mode");
        String instruction = args.required("instruction");
        if (!Set.of("query", "preview", "apply").contains(mode)) throw new IllegalArgumentException("INVALID_MODE");
        ExampleWorkspace workspace = ExampleWorkspace.open(args.root(), session);
        String runId = "run-" + UUID.randomUUID();
        boolean explicitModification = "apply".equals(mode) && explicitModification(instruction);
        String product = requestedProduct(instruction);
        var identity = identity(runId);
        var budget = executionBudget();
        var effects = new LocalToolEffectStore(workspace.stateDirectory().resolve("effects"));
        var runs = new PersistentRunStore(workspace.stateDirectory());
        String model = requiredEnvironment("DEEPSEEK_MODEL");
        var profile = new AgentModelProfile("deepseek-document-maintenance", model, 512, 128_000,
                Duration.ofSeconds(60), 0);
        var encoder = new OpenAiCompatibleRequestEncoder(model);
        var gateway = new DeepSeekHttpModelGateway(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build(),
                URI.create(requiredEnvironment("DEEPSEEK_API_URL")), requiredEnvironment("DEEPSEEK_API_KEY"),
                Duration.ofSeconds(60), encoder);
        var ledger = new InMemoryAttemptLedger();
        try (var modelPool = new SourceExecutionPool(1, 8); var sourcePool = new SourceExecutionPool(2, 16);
             var context = new AgentExecutionContext(identity, budget, new CancellationSignal(), Clock.systemUTC(), "trace-" + runId)) {
            var models = new AgentModelExecutor(gateway, new HttpModelInputMeter(encoder), modelPool, ledger);
            var binding = DocumentMaintenanceTask.binding(workspace, effects, Clock.systemUTC(), profile, DocumentFaults.NONE);
            var runtime = new SpringAiAgentRuntime((request, ignored) -> binding, models, runs, sourcePool,
                    event -> System.out.println(ProtocolJson.write(Map.of("event", event.type().name(), "status", event.status() == null ? "" : event.status(),
                            "revision", event.revision(), "code", event.code() == null ? "" : event.code()))),
                    (event, delivery) -> { }, 64, Duration.ofSeconds(1), NoopAgentMetrics.INSTANCE, effects);
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("instruction", instruction); input.put("mode", mode); input.put("explicitModification", explicitModification);
            input.put("product", product);
            input.put("path", ExampleWorkspace.DOCUMENT);
            var request = new AgentRunRequest("1.0", runId, session, "message-1", DocumentMaintenanceTask.TASK_ID,
                    DocumentMaintenanceTask.TASK_VERSION, input,
                    AgentRunRequest.hash(DocumentMaintenanceTask.TASK_ID, DocumentMaintenanceTask.TASK_VERSION, input, null), null);
            AgentRunSnapshot visible = null;
            boolean confirmed = false;
            try {
                AgentRunResult result = runtime.execute(request, context);
                visible = result.snapshot();
                try {
                    var reloaded = runs.load(runId, context).orElseThrow();
                    confirmed = ProtocolCodec.fingerprint(visible).equals(ProtocolCodec.fingerprint(reloaded));
                } catch (RuntimeException ignored) { confirmed = false; }
            } catch (AgentStorageException unconfirmed) {
                try { visible = runs.loadUnscopedForInspection(runId); }
                catch (RuntimeException ignored) { /* effect store below remains independently readable */ }
            }
            if (confirmed) runs.markLatest(runId);
            printFacts(runId, visible == null ? "UNCONFIRMED" : visible.status(), confirmed,
                    visible == null ? Map.of() : documentResult(visible),
                    effects.findByRunId(ToolEffectOwnerKey.from(identity), runId));
        }
    }

    private static void inspect(Arguments args, boolean reconcile) {
        String session = args.required("session");
        ExampleWorkspace workspace = ExampleWorkspace.open(args.root(), session);
        var runs = new PersistentRunStore(workspace.stateDirectory());
        String runId = args.value("run").orElseGet(() -> runs.latestRunId().orElseThrow(() -> new IllegalStateException("RUN_NOT_FOUND")));
        var identity = identity(runId); var owner = ToolEffectOwnerKey.from(identity);
        var effects = new LocalToolEffectStore(workspace.stateDirectory().resolve("effects"));
        var records = reconcile ? EffectReconciler.reconcile(workspace, effects, owner, runId, Clock.systemUTC())
                : effects.findByRunId(owner, runId);
        AgentRunSnapshot snapshot = null;
        try { snapshot = runs.loadUnscopedForInspection(runId); }
        catch (RuntimeException ignored) { /* 效果事实独立展示。 */ }
        boolean confirmed = snapshot != null && Set.of("COMPLETED", "PARTIAL", "FAILED", "CANCELLED").contains(snapshot.status());
        printFacts(runId, snapshot == null ? "UNCONFIRMED" : snapshot.status(), confirmed,
                snapshot == null ? Map.of() : documentResult(snapshot), records);
    }

    private static void printFacts(String runId, String status, boolean confirmed, Map<String, Object> result,
                                   List<ToolEffectRecord> effects) {
        System.out.println(factsJson(runId, status, confirmed, result, effects));
    }

    static String factsJson(String runId, String status, boolean confirmed, Map<String, Object> result,
                            List<ToolEffectRecord> effects) {
        var references = effects.stream().map(effect -> ProtocolJson.readObject(ProtocolCodec.write(effect.reference()))).toList();
        return ProtocolJson.write(Map.of("runId", runId, "runStatus", status,
                "runConfirmed", confirmed, "result", result, "effects", references));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> documentResult(AgentRunSnapshot snapshot) {
        return snapshot.artifacts().stream().filter(artifact -> "DOCUMENT_RESULT".equals(artifact.type()))
                .map(artifact -> (Map<String, Object>) artifact.payload()).findFirst().orElse(Map.of());
    }

    private static ToolCatalogSnapshot.Identity identity(String runId) {
        return new ToolCatalogSnapshot.Identity(runId, APPLICATION, PRINCIPAL, USER, SCOPE_DIGEST,
                Set.of(DocumentMaintenanceToolCatalog.READ_SCOPE, DocumentMaintenanceToolCatalog.WRITE_SCOPE),
                Set.of(ToolCatalogSnapshot.DataClass.DELEGATED));
    }

    static ExecutionBudget executionBudget() {
        long startedNanos = System.nanoTime();
        return new ExecutionBudget(new ExecutionBudget.Limits(16, 32, 32, 2_000_000, 500_000),
                new ExecutionBudget.Deadlines(90_000, 120_000, 180_000, 1),
                () -> java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }

    static boolean explicitModification(String instruction) {
        String value = instruction.toLowerCase(Locale.ROOT);
        if (value.matches(".*(不要|无需|不修改|不更新|仅查看|仅查询|只查看|只查询|do not|don't).*")) return false;
        boolean explicit = value.matches(".*(请更新|请升级|请修改|请替换|直接更新|直接升级|帮我更新|更新到|升级到|改为|update to|upgrade to|replace .* with|apply update).*" );
        boolean question = value.matches(".*(是否|需不需要|需要吗|查询|查看|多少|什么版本|query|which version|whether|should).*" );
        return explicit && !question;
    }

    static String requestedProduct(String instruction) {
        var matcher = java.util.regex.Pattern.compile("(?i)\\b([A-Za-z][A-Za-z0-9_-]{0,31})\\s+SDK\\b").matcher(instruction);
        if (!matcher.find()) return "Atlas SDK";
        String name = matcher.group(1);
        if (name.equalsIgnoreCase("atlas")) return "Atlas SDK";
        if (name.equalsIgnoreCase("nebula")) return "Nebula SDK";
        return name + " SDK";
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + "_REQUIRED");
        return value;
    }

    private record Arguments(String command, Path root, Map<String, String> values) {
        static Arguments parse(String[] args) {
            if (args.length == 0) throw new IllegalArgumentException("COMMAND_REQUIRED");
            Map<String, String> values = new LinkedHashMap<>();
            for (int i = 1; i < args.length; i += 2) {
                if (!args[i].startsWith("--") || i + 1 >= args.length) throw new IllegalArgumentException("INVALID_ARGUMENTS");
                values.put(args[i].substring(2), args[i + 1]);
            }
            String root = values.getOrDefault("root", "target/demo-workspaces");
            return new Arguments(args[0], Path.of(root), Map.copyOf(values));
        }
        String required(String name) { return value(name).orElseThrow(() -> new IllegalArgumentException(name.toUpperCase(Locale.ROOT) + "_REQUIRED")); }
        Optional<String> value(String name) { return Optional.ofNullable(values.get(name)); }
    }
}
