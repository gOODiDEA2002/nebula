package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndexSnapshotPreflightTest {
    @Test
    void allBadFormatsAreReportedBeforeDeletingOrPreparingTargets() {
        var source = mock(DocumentSource.class);
        when(source.name()).thenReturn("docs");
        var repo = spy(new InMemoryIndexStateRepository());
        var a = new ActiveGenerationTest.Store("a");
        a.prepare("live");
        var parser = new MarkdownStructureParser();
        var pipeline = new IndexingPipeline(List.of(parser), null,
                List.of(a.sinkFor("live")), repo, new IndexPlanner(), List.of(), IndexTargetPolicy.legacy("docs"));
        var rebuild = new ReindexPipeline(source, List.of(a.target()), repo, new IndexPlanner(),
                List.of(parser), null, 1, true, IndexTargetPolicy.legacy("docs"));
        var first = new SourceDocument("old", "old", "markdown");
        when(source.snapshot()).thenReturn(List.of(first));
        assertThat(pipeline.run(source).getAdded()).isOne();
        clearInvocations(repo);
        var good = new SourceDocument("good", "ok", "markdown");
        var missing = new SourceDocument("missing", "bad", null);
        var blank = new SourceDocument("blank", "bad", "  ");
        var unknown = new SourceDocument("unknown", "bad", " markdown ");
        when(source.snapshot()).thenReturn(List.of(good, missing, blank, unknown));
        var report = pipeline.run(source);
        assertThat(report.getFailures()).extracting(IndexRunReport.Failure::docId)
                .containsExactly("missing", "blank", "unknown");
        assertThat(report.getFailures().getLast().reason()).contains("4", " markdown ");
        assertThat(report.getAdded() + report.getUpdated() + report.getDeleted()).isZero();
        assertThat(rebuild.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(a.stores).containsOnlyKeys("live");
        assertThat(a.stores.get("live")).containsOnlyKeys("old#0");
        verify(repo, never()).save(any(), any());
        verify(repo, never()).remove(any(), any());
        assertThatThrownBy(() -> new IndexPlanner().plan(List.of(blank), Map.of(), Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        when(source.snapshot()).thenReturn(List.of(good));
        assertThat(pipeline.run(source).getDeleted()).isOne();
        assertThat(a.stores.get("live")).containsOnlyKeys("good#0");
        when(source.snapshot()).thenReturn(List.of());
        assertThat(pipeline.run(source).getDeleted()).isOne();
    }
}
