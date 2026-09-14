package io.nebula.ai.agent.event;

import io.nebula.ai.agent.event.AgentEvent.Kind;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.nebula.ai.agent.event.RunEventChannel.*;
import static org.assertj.core.api.Assertions.*;

class RunEventChannelTest {
    private static final Duration WAIT = Duration.ofSeconds(3);

    @Test
    void prepareDoesNotPublishAndConfirmationUsesExactlyTheStoredPosition() throws Exception {
        List<AgentEvent> sent = Collections.synchronizedList(new ArrayList<>());
        try (var channel = new RunEventChannel("run", 8, sent::add, (event, outcome) -> { })) {
            var hint = channel.hint("LOOKUP_STARTED");
            channel.awaitIdle(WAIT);
            var pending = channel.prepareCommit(1, "COMPLETED");
            channel.awaitIdle(WAIT);
            assertThat(sent).containsExactly(hint);
            assertThat(pending.sequence()).isEqualTo(SEQUENCE_BLOCK);
            assertThatThrownBy(() -> channel.hint("LATE")).hasMessage("EVENT_COMMIT_PENDING");
            assertThatThrownBy(() -> channel.confirm(committedEvent("run", 1, "PARTIAL"))).hasMessage("EVENT_COMMIT_NOT_CONFIRMED");
            channel.confirm(pending); channel.confirm(pending); channel.awaitIdle(WAIT);
            assertThat(sent).containsExactly(hint, pending);
            assertThatThrownBy(() -> channel.prepareCommit(2, "FAILED")).hasMessage("EVENT_RUN_TERMINAL");
        }
    }

    @Test
    void newChannelReplaysOriginalCommittedRevisionAndSequence() throws Exception {
        AgentEvent stored;
        try (var original = new RunEventChannel("run", 8, event -> { }, (event, outcome) -> { })) {
            original.hint("START"); stored = original.prepareCommit(1, "PARTIAL"); original.confirm(stored);
            original.awaitIdle(WAIT);
        }
        List<AgentEvent> sent = Collections.synchronizedList(new ArrayList<>());
        try (var restarted = new RunEventChannel("run", 8, sent::add, (event, outcome) -> { })) {
            restarted.restoreAndReplay(stored); restarted.restoreAndReplay(stored); restarted.awaitIdle(WAIT);
            assertThat(sent).containsExactly(stored, stored);
            var cursor = new Cursor("run");
            assertThat(cursor.accept(sent.getFirst())).isEqualTo(Reception.LOAD_SNAPSHOT);
            assertThat(cursor.accept(sent.getLast())).isEqualTo(Reception.IGNORED);
        }
    }

    @Test
    void boundedQueueDropsHintsAndFallsBackToSnapshotWithoutBlockingRuntime() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        List<AgentEvent> sent = Collections.synchronizedList(new ArrayList<>());
        try (var channel = new RunEventChannel("run", 1, event -> {
            entered.countDown(); if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("TEST_RELEASE_MISSING"); sent.add(event);
        }, (event, outcome) -> { })) {
            try {
                channel.hint("FIRST"); assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofMillis(500), () -> {
                    channel.hint("QUEUED"); channel.hint("DROPPED");
                    channel.confirm(channel.prepareCommit(1, "COMPLETED"));
                });
                assertThat(channel.metrics().queued()).isEqualTo(1);
                assertThat(channel.metrics().droppedHints()).isEqualTo(1);
                assertThat(channel.metrics().snapshotRequired()).isTrue();
            } finally { release.countDown(); }
            channel.awaitIdle(WAIT);
            assertThat(sent).extracting(AgentEvent::sequence).containsExactly(1L, 2L);
        }
    }

    @Test
    void deliveryAndAuditFailureDoNotChangeCommittedStateOrReplayWork() throws Exception {
        List<Delivery> audits = Collections.synchronizedList(new ArrayList<>());
        var fail = new AtomicBoolean(true);
        try (var channel = new RunEventChannel("run", 4, event -> { if (fail.get()) throw new java.io.IOException("SEND_FAILED"); },
                (event, outcome) -> { audits.add(outcome); throw new IllegalStateException("AUDIT_FAILED"); })) {
            var committed = channel.prepareCommit(1, "COMPLETED"); channel.confirm(committed); channel.awaitIdle(WAIT);
            assertThat(channel.metrics().failed()).isEqualTo(1);
            assertThat(channel.metrics().snapshotRequired()).isTrue();
            fail.set(false); channel.restoreAndReplay(committed); channel.awaitIdle(WAIT);
            assertThat(audits).containsExactly(Delivery.FAILED, Delivery.DELIVERED);
            assertThat(channel.metrics().auditFailures()).isEqualTo(2);
            assertThatThrownBy(() -> channel.prepareCommit(2, "FAILED")).hasMessage("EVENT_RUN_TERMINAL");
        }
    }

    @Test
    void outOfOrderDuplicateAndOldRevisionCannotOverwriteClientState() {
        var cursor = new Cursor("run");
        var newer = committedEvent("run", 2, "COMPLETED");
        assertThat(cursor.accept(newer)).isEqualTo(Reception.LOAD_SNAPSHOT);
        assertThat(cursor.accept(committedEvent("run", 1, "RUNNING"))).isEqualTo(Reception.IGNORED);
        assertThat(cursor.accept(newer)).isEqualTo(Reception.IGNORED);
        assertThat(cursor.accept(new AgentEvent("1.0", "run", 1, SEQUENCE_BLOCK + 9, Kind.HINT, null, "OLD", null))).isEqualTo(Reception.IGNORED);
        assertThatThrownBy(() -> cursor.accept(committedEvent("other", 2, "COMPLETED")))
                .hasMessage("EVENT_RUN_MISMATCH");
    }

    @Test
    void intermediateCommitAndHintsKeepOneMonotonicSequence() throws Exception {
        List<AgentEvent> sent = Collections.synchronizedList(new ArrayList<>());
        try (var channel = new RunEventChannel("run", 8, sent::add, (event, outcome) -> { })) {
            channel.hint("START"); channel.confirm(channel.prepareCommit(1, "RUNNING"));
            channel.hint("VERIFY"); channel.confirm(channel.prepareCommit(2, "COMPLETED")); channel.awaitIdle(WAIT);
            assertThat(sent).extracting(AgentEvent::sequence).containsExactly(1L, SEQUENCE_BLOCK, SEQUENCE_BLOCK + 1, 2 * SEQUENCE_BLOCK);
            assertThat(sent).extracting(AgentEvent::revision).containsExactly(0L, 1L, 1L, 2L);
        }
    }

    @Test
    void progressHintCodesUseTheExistingSchemaAndSequence() throws Exception {
        List<AgentEvent> sent = Collections.synchronizedList(new ArrayList<>());
        try (var channel = new RunEventChannel("run", 8, sent::add, (event, outcome) -> { })) {
            for (String code : List.of("PHASE_VERIFY", "TOOL_BATCH_STARTED", "TOOL_BATCH_RETURNED", "TOOL_BATCH_ACCEPTED")) {
                channel.hint(code);
            }
            channel.awaitIdle(WAIT);
            assertThat(sent).extracting(AgentEvent::schemaVersion).containsOnly("1.0");
            assertThat(sent).extracting(AgentEvent::sequence).containsExactly(1L, 2L, 3L, 4L);
            assertThat(sent).extracting(AgentEvent::code).containsExactly(
                    "PHASE_VERIFY", "TOOL_BATCH_STARTED", "TOOL_BATCH_RETURNED", "TOOL_BATCH_ACCEPTED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "run", "revision", "sequence", "status", "ref", "hint"})
    void malformedEventsAreRejectedBeforePublication(String invalid) {
        assertThatThrownBy(() -> new AgentEvent(invalid.equals("version") ? "2.0" : "1.0", invalid.equals("run") ? "" : "run",
                invalid.equals("revision") ? -1 : 1, invalid.equals("sequence") ? 0 : SEQUENCE_BLOCK,
                invalid.equals("hint") ? Kind.HINT : Kind.SNAPSHOT_COMMITTED,
                invalid.equals("status") ? "UNKNOWN" : "COMPLETED", null, invalid.equals("ref") ? "other:1" : "run:1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
