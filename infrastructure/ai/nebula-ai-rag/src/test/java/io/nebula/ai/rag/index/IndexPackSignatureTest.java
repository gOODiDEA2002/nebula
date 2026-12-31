package io.nebula.ai.rag.index;

import io.nebula.ai.rag.chunking.pack.PackOptions;
import io.nebula.ai.rag.chunking.pack.SeparatorHierarchy;
import io.nebula.ai.rag.chunking.parse.DocElement;
import io.nebula.ai.rag.chunking.parse.DocElementType;
import io.nebula.ai.rag.chunking.parse.MarkdownStructureParser;
import io.nebula.ai.rag.chunking.parse.ParseOptions;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IndexPackSignatureTest {
    private final InMemoryIndexStateRepository repo = new InMemoryIndexStateRepository();
    private final ActiveGenerationTest.Store a = new ActiveGenerationTest.Store("a");
    private final ActiveGenerationTest.Store b = new ActiveGenerationTest.Store("b");
    private final DocumentSource source = mock(DocumentSource.class);
    private final PackOptions options = PackOptions.defaults();
    private int parses;
    private final MarkdownStructureParser parser = new MarkdownStructureParser() {
        @Override public List<DocElement> parse(String content, ParseOptions parseOptions) {
            parses++;
            return super.parse(content, parseOptions);
        }
    };

    IndexPackSignatureTest() {
        a.prepare("docs");
        b.prepare("docs");
        options.setOverlap(0);
        options.setMaxChunkSize(100);
        var doc = new SourceDocument("d", "one two three four five six ".repeat(80), "markdown");
        doc.setContentHash("supplied");
        when(source.name()).thenReturn("src");
        when(source.snapshot()).thenReturn(List.of(doc));
    }

    private IndexRunReport run() {
        return new IndexingPipeline(List.of(parser), options, List.of(a.sinkFor("docs"), b.sinkFor("docs")),
                repo, new IndexPlanner()).run(source);
    }

    @Test
    void completedDocumentConvergesToFreshIndexAndThenSkipsParsing() {
        assertThat(run().getAdded()).isOne();
        assertThat(a.stores.get("docs")).hasSize(23);
        options.setMaxChunkSize(700);
        assertThat(run().getUpdated()).isOne();
        assertThat(run().getUpdated()).isZero();
        assertThat(parses).isEqualTo(2);
        a.prepare("fresh");
        var fresh = new IndexingPipeline(List.of(parser), options, List.of(a.sinkFor("fresh")),
                new InMemoryIndexStateRepository(), new IndexPlanner());
        assertThat(fresh.run(source).getAdded()).isOne();
        assertThat(a.stores.get("docs")).hasSize(4).isEqualTo(a.stores.get("fresh")).isEqualTo(b.stores.get("docs"));
        assertThat(repo.load("src").get("d").getContentHash()).isEqualTo("supplied");
    }

    @Test
    void compareActualSettingsIncludingSeparatorBoundaries() {
        run();
        options.setPreserveTypes(new LinkedHashSet<>(List.of(DocElementType.CODE, DocElementType.TABLE)));
        assertThat(run().getUpdated()).isZero();
        options.setPreserveTypes(null);
        assertThat(run().getUpdated()).isOne();
        options.setOverlap(1);
        assertThat(run().getUpdated()).isOne();
        options.setBreadcrumbToContent(true);
        assertThat(run().getUpdated()).isOne();
        options.setCodeSummaryToContent(true);
        assertThat(run().getUpdated()).isOne();
        for (var level : List.of(List.of("a", "b"), List.of("b", "a"), List.of("b, a"))) {
            options.setSeparators(new SeparatorHierarchy(List.of(level, List.of(""))));
            assertThat(run().getUpdated()).isOne();
        }
    }

    @Test
    void unversionedMeasureRechecksOutputOncePerRun() {
        int[] factor = {1};
        options.setLengthMeasure(text -> text == null ? 0 : factor[0] * text.length());
        assertThat(run().getAdded()).isOne();
        assertThat(run().getUpdated()).isZero();
        assertThat(parses).isEqualTo(2);
        assertThat(a.writes).isOne();
        factor[0] = 2;
        assertThat(run().getUpdated()).isOne();
        assertThat(parses).isEqualTo(3);
        assertThat(a.stores.get("docs").size()).isGreaterThan(23);
    }

    @Test
    void customVersionAndLegacyMissingSignatureEachTriggerOneWrite() {
        options.setLengthMeasure(String::length);
        options.setLengthMeasureVersion("v1");
        assertThat(run().getAdded()).isOne();
        var state = repo.load("src").get("d");
        assertThat(state.getIndexedPackSignature()).isNotBlank();
        state.setIndexedPackSignature(null);
        repo.save("src", state);
        assertThat(run().getUpdated()).isOne();
        assertThat(run().getUpdated()).isZero();
        options.setLengthMeasureVersion("v2");
        assertThat(run().getUpdated()).isOne();
        assertThat(run().getUpdated()).isZero();
        assertThat(parses).isEqualTo(3);
        assertThat(a.writes).isEqualTo(3);
    }

    @Test
    void signatureLossStopsBeforeWritingBusinessData() {
        var losing = new InMemoryIndexStateRepository() {
            @Override public void save(String partition, DocIndexState state) {
                state.setIndexedPackSignature(null);
                super.save(partition, state);
            }
        };
        var pipeline = new IndexingPipeline(List.of(parser), options, List.of(a.sinkFor("docs")),
                losing, new IndexPlanner());
        assertThatThrownBy(() -> pipeline.run(source))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("indexedPackSignature");
        assertThat(a.writes).isZero();
        var rebuild = new ReindexPipeline(source, List.of(a.target()), losing, new IndexPlanner(),
                List.of(parser), options, 1, true, new IndexTargetPolicy("src", IndexTargetPolicy.SOURCE_V2));
        assertThat(rebuild.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(a.stores).containsOnlyKeys("docs");
    }

    @Test
    void resumesOnlyMatchingBackendsAndRecomputesAfterConfigChange() {
        run();
        options.setMaxChunkSize(700);
        b.failIngest = true;
        assertThat(run().getFailed()).isOne();
        assertThat(run().getFailed()).isOne();
        assertThat(a.writes).isEqualTo(2);
        b.failIngest = false;
        options.setMaxChunkSize(300);
        assertThat(run().getUpdated()).isOne();
        assertThat(a.writes).isEqualTo(3);
        assertThat(a.stores.get("docs")).isEqualTo(b.stores.get("docs"));
        assertThat(repo.load("src").get("d").getProgress()).isNull();
    }

    @Test
    void customPlanKeepsItsUpdatesWhileConfigOnlyChangesAreAdded() {
        var second = new SourceDocument("other", "content", "markdown");
        var first = source.snapshot().getFirst();
        when(source.snapshot()).thenReturn(List.of(first, second));
        assertThat(run().getAdded()).isEqualTo(2);
        var custom = new IndexPlanner() {
            @Override public IndexPlan plan(List<SourceDocument> docs, Map<String, DocIndexState> states,
                                            Set<String> required) {
                return new IndexPlan(List.of(), List.of(docs.getFirst()), List.of());
            }
        };
        options.setMaxChunkSize(700);
        var pipeline = new IndexingPipeline(List.of(parser), options, List.of(a.sinkFor("docs"), b.sinkFor("docs")),
                repo, custom);
        assertThat(pipeline.run(source).getUpdated()).isEqualTo(2);
        assertThat(a.writes).isEqualTo(4);
        assertThat(pipeline.run(source).getUpdated()).isOne();
        assertThat(a.writes).isEqualTo(5);
    }

    @Test
    void removingParserBlocksAnOtherwiseCompleteDocument() {
        run();
        var different = new MarkdownStructureParser() {
            @Override public String format() { return "other"; }
        };
        var pipeline = new IndexingPipeline(List.of(different), options,
                List.of(a.sinkFor("docs"), b.sinkFor("docs")), repo, new IndexPlanner());
        assertThat(pipeline.run(source).getFailed()).isOne();
        assertThat(a.writes).isOne();
        assertThat(repo.load("src").get("d").getIndexedFormat()).isEqualTo("markdown");
    }

    @Test
    void invalidSnapshotCannotDisturbBuildAndNewOptionsApplyToActiveOnly() {
        var rebuild = new ReindexPipeline(source, List.of(a.target(), b.target()), repo, new IndexPlanner(),
                List.of(parser), options, 2, true, new IndexTargetPolicy("src", IndexTargetPolicy.SOURCE_V2));
        assertThat(rebuild.reindex().isSuccessful()).isTrue();
        b.failIngest = true;
        assertThat(rebuild.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_INDEX);
        var doc = source.snapshot().getFirst();
        doc.setFormat("unknown");
        b.failIngest = false;
        assertThat(rebuild.reindex().getFailureStage()).isEqualTo(ReindexReport.STAGE_PREPARE);
        assertThat(a.current).isEqualTo("a-g1");
        assertThat(b.data(2)).isEmpty();
        doc.setFormat("markdown");
        options.setMaxChunkSize(700);
        assertThat(rebuild.reindex().isSuccessful()).isTrue();
        assertThat(a.data(2)).hasSize(4).isEqualTo(b.data(2));
        options.setMaxChunkSize(300);
        var active = new IndexingPipeline(List.of(parser), options, List.of(a, b), repo, new IndexPlanner(), List.of(),
                new IndexTargetPolicy("src", IndexTargetPolicy.SOURCE_V2));
        assertThat(active.run(source).getUpdated()).isOne();
        assertThat(a.data(1)).hasSize(23);
        assertThat(a.data(2)).hasSize(8).isEqualTo(b.data(2));
    }
}
