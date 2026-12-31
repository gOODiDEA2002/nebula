package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.pack.PackOptions;
import io.nebula.ai.rag.chunking.parse.HtmlStructureParser;
import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import io.nebula.ai.rag.chunking.parse.StructureParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndexFormatTest {
    private final List<StructureParser> parsers = List.of(new MarkdownStructureParser(), new HtmlStructureParser());
    private final SourceDocument doc = new SourceDocument("d", "<nav>" + "noise ".repeat(40) + "</nav><p>main</p>", "markdown");
    private final DocumentSource source = mock(DocumentSource.class);
    private final ActiveGenerationTest.Store a = new ActiveGenerationTest.Store("a");
    private final ActiveGenerationTest.Store b = new ActiveGenerationTest.Store("b");
    private final InMemoryIndexStateRepository repo = new InMemoryIndexStateRepository();

    IndexFormatTest() {
        doc.setContentHash("supplied");
        when(source.name()).thenReturn("src");
        when(source.snapshot()).thenReturn(List.of(doc));
        a.prepare("docs");
        b.prepare("docs");
    }

    private IndexingPipeline pipeline(IndexStateRepository repository) {
        var options = PackOptions.defaults();
        options.setMaxChunkSize(48);
        options.setOverlap(0);
        return new IndexingPipeline(parsers, options, List.of(a.sinkFor("docs"), b.sinkFor("docs")),
                repository, new IndexPlanner(), List.of(), IndexTargetPolicy.legacy("src"));
    }

    @Test
    void sameHashNewParserRemovesOldChunksAndResumesOnlyTheFailedBackend() {
        assertThat(pipeline(repo).run(source).getAdded()).isOne();
        assertThat(a.stores.get("docs")).hasSizeGreaterThan(1);
        doc.setFormat("unknown");
        assertThat(pipeline(repo).run(source).getFailed()).isOne();
        assertThat(repo.load("src").get("d").getIndexedFormat()).isEqualTo("markdown");
        assertThat(a.writes).isOne();

        doc.setFormat("html");
        b.failIngest = true;
        assertThat(pipeline(repo).run(source).getFailed()).isOne();
        var partial = repo.load("src").get("d");
        assertThat(partial.getIndexedFormat()).isEqualTo("markdown");
        assertThat(partial.getProgress()).isNotNull();
        b.failIngest = false;
        assertThat(pipeline(repo).run(source).getUpdated()).isOne();
        assertThat(pipeline(repo).run(source).getUpdated()).isZero();
        assertThat(a.writes).isEqualTo(2);
        assertThat(b.writes).isEqualTo(3);
        assertThat(a.stores.get("docs")).isEqualTo(Map.of("d#0", "main"));
        assertThat(b.stores.get("docs")).isEqualTo(a.stores.get("docs"));
        var complete = repo.load("src").get("d");
        assertThat(complete.getIndexedFormat()).isEqualTo("html");
        assertThat(complete.getContentHash()).isEqualTo("supplied");
        assertThat(complete.getProgress()).isNull();
    }

    @Test
    void stateWithoutFormatIsReparsedOnlyOnce() {
        assertThat(pipeline(repo).run(source).getAdded()).isOne();
        var legacy = repo.load("src").get("d");
        legacy.setIndexedFormat(null);
        repo.save("src", legacy);
        assertThat(pipeline(repo).run(source).getUpdated()).isOne();
        assertThat(pipeline(repo).run(source).getUpdated()).isZero();
        assertThat(a.writes).isEqualTo(2);
        assertThat(repo.load("src").get("d").getSchemaVersion()).isEqualTo(2);
    }

    @Test
    void repositoryLosingFormatStopsBeforeDeletionOrRebuild() {
        var losing = new InMemoryIndexStateRepository() {
            @Override public void save(String partition, DocIndexState state) {
                state.setIndexedFormat(null);
                super.save(partition, state);
            }
        };
        assertThat(pipeline(repo).run(source).getAdded()).isOne();
        losing.save("src", repo.load("src").get("d"));
        when(source.snapshot()).thenReturn(List.of());
        assertThatThrownBy(() -> pipeline(losing).run(source))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("indexedFormat");
        assertThat(a.stores.get("docs")).isNotEmpty();
        assertThat(losing.load("src")).containsKey("d");
        var rebuild = new ReindexPipeline(source, List.of(a.target(), b.target()), losing, new IndexPlanner(),
                parsers, null, 1, true, IndexTargetPolicy.legacy("src"));
        assertThat(rebuild.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(a.stores).containsOnlyKeys("docs");
    }

    @Test
    void incrementalFormatChangeAfterRebuildOnlyUpdatesActiveGeneration() {
        var rebuild = new ReindexPipeline(source, List.of(a.target(), b.target()), repo, new IndexPlanner(),
                parsers, null, 1, true, IndexTargetPolicy.legacy("src"));
        assertThat(rebuild.reindex().isSuccessful()).isTrue();
        assertThat(rebuild.reindex().isSuccessful()).isTrue();
        var active = new IndexingPipeline(parsers, null, List.of(a, b), repo, new IndexPlanner(), List.of(),
                IndexTargetPolicy.legacy("src"));
        assertThat(active.run(source).getUpdated()).isZero();
        doc.setFormat("html");
        assertThat(active.run(source).getUpdated()).isOne();
        assertThat(a.data(2)).isEqualTo(Map.of("d#0", "main"));
        assertThat(repo.load("src@g1").get("d").getIndexedFormat()).isEqualTo("markdown");
        assertThat(repo.load("src@g2").get("d").getIndexedFormat()).isEqualTo("html");
        assertThat(repo.load("src#generation").get("src").getIndexedFormat()).isNull();
    }
}
