package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import io.nebula.core.common.util.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GenerationCleanupTest {
    final ActiveGenerationTest.Source source = new ActiveGenerationTest.Source();
    final ActiveGenerationTest.Repository repo = new ActiveGenerationTest.Repository();
    final ActiveGenerationTest.Store a = new ActiveGenerationTest.Store("a");
    final ActiveGenerationTest.Store b = new ActiveGenerationTest.Store("b");

    private ReindexReport rebuild(int keep) {
        return rebuild(keep, true);
    }

    private ReindexReport rebuild(int keep, boolean autoCleanup) {
        return new ReindexPipeline(source, List.of(a.target(), b.target()), repo, new IndexPlanner(),
                List.of(new MarkdownStructureParser()), null, keep, autoCleanup, IndexTargetPolicy.legacy("src")).reindex();
    }

    private IndexGenerationHistory history() {
        return repo.load("src#generation").get("src").getGenerationHistory();
    }

    @Test
    void legacyGapDoesNotAuthorizeCleanupOfEarlierPhysicalNamesOrPartitions() {
        var legacy = new DocIndexState("src");
        legacy.setGeneration(1);
        legacy.setContentHash("3");
        repo.save("src#generation", legacy);
        for (var store : List.of(a, b)) {
            store.current = store.name + "-g1";
            store.prepare(store.current);
            store.prepare(store.name + "-g2");
            store.data(2).put("foreign", "untouched");
        }
        repo.save("src@g2", new DocIndexState("foreign"));
        var report = rebuild(0);
        assertThat(report.isSuccessful()).isTrue();
        assertThat(report.getManualInterventionHint()).contains("g1", "g2");
        assertThat(rebuild(0).isSuccessful()).isTrue();
        for (var store : List.of(a, b)) {
            assertThat(store.data(1)).isNotNull();
            assertThat(store.data(2)).containsEntry("foreign", "untouched");
            assertThat(store.data(3)).isNull();
        }
        assertThat(repo.load("src@g2")).containsKey("foreign");
    }

    @Test
    void cleanupCostDependsOnOutstandingWorkInsteadOfGenerationNumber() {
        source.text = null;
        int baseline = 0;
        for (int i = 1; i <= 100; i++) {
            repo.reads = a.checks = 0;
            assertThat(rebuild(0).isSuccessful()).isTrue();
            if (i == 10) baseline = repo.reads;
            if (i == 100) {
                assertThat(repo.reads).isEqualTo(baseline);
                assertThat(a.checks).isLessThan(12);
            }
        }
        assertThat(a.stores).containsOnlyKeys("a-g100");
    }

    @Test
    void versionThreeCanResumeOneConfirmedBackendAndThenManageTheCompletedGeneration() {
        var legacy = new DocIndexState("src");
        legacy.setSchemaVersion(3);
        legacy.setContentHash("1");
        legacy.setBinding(new IndexGenerationBinding(false, Map.of(
                "a", new IndexGenerationBinding.Destination("a", null, "a-g1"),
                "b", new IndexGenerationBinding.Destination("b", null, "b-g1")), Map.of("a", "a-g1")));
        repo.save("src#generation", legacy);
        a.prepare("a-g1");
        a.failCreation = true;
        assertThat(rebuild(0).isSuccessful()).isTrue();
        a.failCreation = false;
        assertThat(history().managed()).containsOnlyKeys(1L);
        assertThat(history().managed().get(1L).targets()).containsOnlyKeys("a", "b");
        assertThat(rebuild(0).isSuccessful()).isTrue();
        assertThat(history().managed()).containsOnlyKeys(2L);
        assertThat(a.data(1)).isNull();
    }

    @Test
    void disabledCleanupRetainsDataAndReevaluatesRetentionWhenReenabled() {
        rebuild(0, false);
        rebuild(0, false);
        var paused = rebuild(0, false);
        assertThat(paused.isSuccessful()).isTrue();
        assertThat(paused.getManualInterventionHint()).contains("src@g1", "src@g2");
        assertThat(a.drops).isZero();
        assertThat(repo.load("src@g1")).containsKey("d");
        assertThat(rebuild(2).isSuccessful()).isTrue();
        assertThat(history().managed()).containsOnlyKeys(2L, 3L, 4L);
        assertThat(a.drops).isOne();
        assertThat(b.data(2)).isNotEmpty();
        assertThat(repo.load("src@g2")).containsKey("d");
    }

    @Test
    void reappearingConfirmedTargetBlocksFurtherDeletionOfThisGenerationOnly() {
        rebuild(0);
        b.failDrop = true;
        assertThat(rebuild(0).getManualInterventionHint()).contains("b-g1");
        assertThat(history().managed().get(1L).removed()).containsExactly("a");
        a.prepare("a-g1");
        a.data(1).put("foreign", "untouched");
        b.failDrop = false;
        var report = rebuild(0);
        assertThat(report.isSuccessful()).isTrue();
        assertThat(report.getManualInterventionHint()).contains("a-g1", "重新出现");
        assertThat(a.data(1)).containsEntry("foreign", "untouched");
        assertThat(b.data(1)).isNotEmpty();
        assertThat(repo.load("src@g1")).containsKey("d");
        assertThat(history().managed()).containsOnlyKeys(1L, 3L);
    }

    @Test
    void lostCleanupCheckpointStopsEveryDeleteAndRestartFinishesPartialEvenWithMoreRetention() {
        rebuild(2);
        rebuild(2);
        repo.failRemovalCheckpoint = true;
        var result = rebuild(0);
        assertThat(result.isSuccessful()).isTrue();
        assertThat(result.getManualInterventionHint()).contains("清理进度未确认");
        assertThat(a.drops).isOne();
        assertThat(b.drops).isZero();
        assertThat(a.data(1)).isNull();
        assertThat(repo.load("src@g1")).isNotEmpty();
        assertThat(history().managed().get(1L).phase()).isEqualTo(IndexGenerationHistory.Phase.DELETING);
        repo.failRemovalCheckpoint = false;
        assertThat(rebuild(5).isSuccessful()).isTrue();
        assertThat(a.drops).isOne();
        assertThat(b.drops).isOne();
        assertThat(repo.load("src@g1")).isEmpty();
        assertThat(history().managed()).containsOnlyKeys(2L, 3L, 4L);
    }

    @Test
    void stillAliasedTargetCannotBeDroppedAndSurvivesAnIncreaseInRetention() {
        rebuild(0);
        a.protectedName = "a-g1";
        assertThat(rebuild(0).getManualInterventionHint()).contains("a-g1");
        assertThat(b.drops).isZero();
        a.protectedName = null;
        assertThat(rebuild(2).isSuccessful()).isTrue();
        assertThat(a.data(1)).isNotEmpty();
        assertThat(repo.load("src@g1")).isNotEmpty();
        assertThat(rebuild(2).isSuccessful()).isTrue();
        assertThat(a.data(1)).isNull();
    }

    @Test
    void incompleteRepositoryCannotCreateAndMalformedHistoryCannotAuthorizeDeletion() {
        repo.stripHistory = true;
        assertThat(rebuild(0).getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(a.stores).isEmpty();
        assertThat(repo.load("src#generation")).isEmpty();
        repo.stripHistory = false;
        assertThat(rebuild(0).isSuccessful()).isTrue();
        var broken = repo.load("src#generation").get("src");
        broken.setGenerationHistory(new IndexGenerationHistory(0, Map.of()));
        repo.save("src#generation", broken);
        assertThatThrownBy(() -> rebuild(0)).isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少");
        assertThat(a.stores).containsOnlyKeys("a-g1");
    }

    @Test
    void incrementalRepairAfterRollbackPreservesAllManagedTargets() {
        assertThat(rebuild(2).isSuccessful()).isTrue();
        b.throwAfterSwitch = true;
        assertThat(rebuild(2).isSuccessful()).isFalse();
        var before = history();
        assertThat(before.managed()).containsOnlyKeys(1L);
        assertThat(repo.load("src#generation").get("src").getBinding().switching()).isTrue();
        source.text = "incremental";
        var increment = new IndexingPipeline(List.of(new MarkdownStructureParser()), null, List.of(a, b),
                repo, new IndexPlanner(), List.of(), IndexTargetPolicy.legacy("src"));
        assertThat(increment.run(source).getUpdated()).isOne();
        assertThat(repo.load("src#generation").get("src").getBinding().switching()).isFalse();
        assertThat(history()).isEqualTo(before);
        assertThat(rebuild(0).isSuccessful()).isTrue();
        assertThat(history().managed()).containsOnlyKeys(2L);
    }

    @Test
    void pendingPartitionSurvivesJsonRoundTripWithoutChangingDocumentFormat() {
        rebuild(0);
        repo.failCleanup = true;
        assertThat(rebuild(0).isSuccessful()).isTrue();
        var current = repo.load("src#generation").get("src");
        var restored = JsonUtils.fromJson(JsonUtils.toJson(current), DocIndexState.class);
        assertThat(restored.getGenerationHistory()).isEqualTo(history());
        assertThat(restored.getGenerationHistory().managed().get(1L).phase())
                .isEqualTo(IndexGenerationHistory.Phase.PARTITION_PENDING);
        var document = repo.load("src@g1").get("d");
        assertThat(document.getSchemaVersion()).isEqualTo(2);
        assertThat(JsonUtils.toJson(document)).doesNotContain("generationHistory");
        repo.save("src#generation", restored);
        repo.failCleanup = false;
        assertThat(rebuild(3).isSuccessful()).isTrue();
        assertThat(a.drops).isOne();
        assertThat(b.drops).isOne();
        assertThat(repo.load("src@g1")).isEmpty();
        assertThat(history().managed()).containsOnlyKeys(2L, 3L);
    }

    @Test
    void malformedLegacyBoundaryIsRejectedBeforeCreatingAnything() {
        rebuild(0);
        var current = repo.load("src#generation").get("src");
        current.setGenerationHistory(new IndexGenerationHistory(99, Map.of()));
        repo.save("src#generation", current);
        assertThatThrownBy(() -> rebuild(0)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("旧版历史范围");
        assertThat(a.stores).containsOnlyKeys("a-g1");
        assertThat(b.stores).containsOnlyKeys("b-g1");
    }
}
