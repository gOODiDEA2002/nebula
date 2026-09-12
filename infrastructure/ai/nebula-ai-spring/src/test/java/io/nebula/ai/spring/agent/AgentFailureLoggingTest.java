package io.nebula.ai.spring.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.nebula.ai.agent.model.*;
import io.nebula.ai.agent.tool.ToolCatalogSnapshot;
import io.nebula.ai.agent.tool.ToolExecutor;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class AgentFailureLoggingTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"model", "tool", "source", "storage"})
    void failureCarriesRunIdWithoutPrivateBodies(String kind) {
        try (var logs = new CapturedLogs(); var f = new SpringAiAgentRuntimeTest.Fixture()) {
            switch (kind) {
                case "model" -> {
                    f.failModel = true;
                    assertThat(f.execute().snapshot().reasonCode()).isEqualTo("MODEL_FAILED");
                    assertThat(logs.messages()).anyMatch(text -> text.contains("run") && text.contains("MODEL_FAILED"));
                }
                case "tool" -> {
                    f.responses.add(SpringAiAgentRuntimeTest.tool("denied", "unknown", "{}"));
                    SpringAiAgentRuntimeTest.happy(f); f.execute();
                    assertThat(logs.messages()).anyMatch(text -> text.contains("run") && text.contains("UNKNOWN_WIRE_NAME"));
                }
                case "source" -> {
                    f.failSource = true; f.repairs = 0; SpringAiAgentRuntimeTest.happy(f); f.execute();
                    assertThat(logs.messages()).anyMatch(text -> text.contains("run") && text.contains("TOOL_EXECUTION_FAILED") && text.contains("dispatched=true"));
                }
                case "storage" -> {
                    f.store.failBegin = true;
                    assertThatThrownBy(f::execute).isInstanceOf(AgentStorageException.class);
                    assertThat(logs.messages()).anyMatch(text -> text.contains("run") && text.contains("storage"));
                }
                default -> throw new AssertionError(kind);
            }
            assertThat(logs.messages()).noneMatch(text -> text.contains("private transport body")
                    || text.contains("private provider details") || text.contains("unreachable database")
                    || text.contains("Use only registered evidence."));
            assertThat(logs.appender.list).allMatch(event -> event.getThrowableProxy() == null);
        }
    }

    @Test void concurrentFailuresKeepTheirOwnRunIdentity() throws Exception {
        try (var logs = new CapturedLogs(); var workers = Executors.newFixedThreadPool(2)) {
            var jobs = new ArrayList<Future<?>>();
            for (String runId : List.of("parallel-a", "parallel-b")) jobs.add(workers.submit(() -> {
                try (var f = new SpringAiAgentRuntimeTest.Fixture(); var context = new AgentExecutionContext(
                        new ToolCatalogSnapshot.Identity(runId, "app", "service", "user", "scope", Set.of("read"),
                                Set.of(ToolCatalogSnapshot.DataClass.PUBLIC)), f.budget, new CancellationSignal(), Clock.systemUTC(), "trace")) {
                    f.failModel = true;
                    var request = new AgentRunRequest("1.0", runId, "session", "message", "task", "v1", Map.of(),
                            AgentRunRequest.hash("task", "v1", Map.of(), null), null);
                    assertThat(f.runtime().execute(request, context).snapshot().reasonCode()).isEqualTo("MODEL_FAILED");
                }
            }));
            for (var job : jobs) job.get(5, TimeUnit.SECONDS);
            assertThat(logs.messages().stream().filter(text -> text.contains("stopped")).toList())
                    .hasSize(2).anyMatch(text -> text.contains("parallel-a")).anyMatch(text -> text.contains("parallel-b"))
                    .noneMatch(text -> text.contains("parallel-a") && text.contains("parallel-b"));
        }
    }

    private static final class CapturedLogs implements AutoCloseable {
        final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        final List<Logger> loggers = List.of((Logger) LoggerFactory.getLogger(AgentRunSession.class),
                (Logger) LoggerFactory.getLogger(ToolExecutor.class), (Logger) LoggerFactory.getLogger(SpringAiAgentRuntime.class));
        CapturedLogs() {
            appender.list = new CopyOnWriteArrayList<>(); appender.start(); loggers.forEach(logger -> logger.addAppender(appender));
        }
        List<String> messages() { return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList(); }
        public void close() { loggers.forEach(logger -> logger.detachAppender(appender)); appender.stop(); }
    }
}
