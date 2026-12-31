package io.nebula.search.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.elasticsearch.core.MsearchRequest;
import co.elastic.clients.elasticsearch.core.MsearchResponse;
import io.nebula.search.core.model.SearchResult;
import io.nebula.search.core.query.SearchQuery;
import io.nebula.search.core.query.builder.BoolQueryBuilder;
import io.nebula.search.core.query.builder.QueryType;
import io.nebula.search.core.query.builder.TermQueryBuilder;
import io.nebula.search.elasticsearch.config.ElasticsearchProperties;
import io.nebula.search.elasticsearch.service.ElasticsearchSearchService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class MultiSearchTest {
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchSearchService service =
            new ElasticsearchSearchService(client, new ElasticsearchProperties());

    @Test
    void batchesOnlyValidQueriesAndPreservesPositionsAndResults() throws Exception {
        SearchQuery first = SearchQuery.builder().indices("one", "two")
                .query(new BoolQueryBuilder().should(new TermQueryBuilder("name", "abc")))
                .filter(new TermQueryBuilder("category", "A"))
                .sort(List.of(Map.of("rank", "desc"), Map.of("_score", Map.of("order", "ASC"))))
                .from(4).size(2).build();
        SearchQuery unsupported = SearchQuery.builder().index("one").highlight(Map.of("field", "name")).build();
        Map<String, Object> source = Map.of("a", 1, "nested", Map.of("ok", true));
        when(client.msearch(any(MsearchRequest.class), eq(Map.class))).thenReturn(MsearchResponse.of(b -> b.took(12)
                .responses(r -> r.result(i -> i.status(200).took(7).timedOut(true)
                        .shards(s -> s.total(2).successful(2).failed(0))
                        .hits(h -> h.total(t -> t.value(9).relation(TotalHitsRelation.Eq)).maxScore(4.0)
                                .hits(hit -> hit.index("nebula_one").id("a").source(source).score(4.0)))))
                .responses(r -> r.failure(f -> f.status(404)
                        .error(e -> e.type("index_not_found_exception").reason("missing index"))))
                .responses(r -> r.result(i -> i.status(200).took(1).timedOut(false)
                        .shards(s -> s.total(1).successful(1).failed(0)).hits(h -> h.hits(List.of()))))));

        List<SearchResult<?>> results = service.multiSearch(List.of(first, unsupported, new SearchQuery("absent"),
                new SearchQuery(" "), new SearchQuery("empty")));

        assertThat(results).hasSize(5);
        var matched = results.getFirst();
        assertThat(matched.isSuccess()).isTrue();
        assertThat(matched.isTimedOut()).isTrue();
        assertThat(matched.getTook()).isEqualTo(7);
        assertThat(matched.getTotalHits()).isEqualTo(9);
        assertThat(matched.getMaxScore()).isEqualTo(4.0);
        assertThat(matched.getFirstDocument().getId()).isEqualTo("a");
        assertThat(matched.getFirstDocument().getScore()).isEqualTo(4.0);
        assertThat(matched.getFirstDocument().getSource()).isEqualTo(source);
        assertFailure(results.get(1), "highlight");
        assertFailure(results.get(2), "missing index");
        assertFailure(results.get(3), "索引");
        assertThat(results.get(4).isSuccess()).isTrue();
        assertThat(results.get(4).getDocuments()).isEmpty();
        assertThat(results.get(4).getTotalHits()).isZero();

        ArgumentCaptor<MsearchRequest> request = ArgumentCaptor.forClass(MsearchRequest.class);
        verify(client).msearch(request.capture(), eq(Map.class));
        verifyNoMoreInteractions(client);
        var operations = request.getValue().searches();
        assertThat(operations).hasSize(3);
        assertThat(operations.getFirst().header().index()).containsExactly("nebula_one", "nebula_two");
        var body = operations.getFirst().body();
        assertThat(body.query().bool().must().getFirst().bool().should().getFirst().term().field()).isEqualTo("name");
        assertThat(body.query().bool().filter().getFirst().term().field()).isEqualTo("category");
        assertThat(body.sort().getFirst().field().order()).isEqualTo(SortOrder.Desc);
        assertThat(body.sort().getLast().score().order()).isEqualTo(SortOrder.Asc);
        assertThat(body.from()).isEqualTo(4);
        assertThat(body.size()).isEqualTo(2);
        assertThat(operations.get(1).header().index()).containsExactly("nebula_absent");
        assertThat(operations.getLast().header().index()).containsExactly("nebula_empty");
        assertThat(operations.getLast().body().query().isMatchAll()).isTrue();
    }

    @Test
    void emptyAndInvalidInputsNeverSendARequest() {
        assertThatIllegalArgumentException().isThrownBy(() -> service.multiSearch(null));
        assertThat(service.multiSearch(List.of())).isEmpty();
        List<SearchQuery> queries = Arrays.asList(null, new SearchQuery(),
                SearchQuery.builder().index("one").sort(List.of(Map.of("a", "bad"))).build(),
                SearchQuery.builder().index("one").query(() -> QueryType.PREFIX).build(),
                SearchQuery.builder().index("one").filter(new TermQueryBuilder(" ", "A")).build(),
                SearchQuery.builder().index("one").size(-1).build(),
                SearchQuery.builder().index("one").from(-1).build(),
                SearchQuery.builder().index("one").scroll("1m").build(),
                SearchQuery.builder().index("one").source(false).build(),
                SearchQuery.builder().index("one").routing("tenant").build());

        assertThat(service.multiSearch(queries)).hasSize(queries.size()).allSatisfy(result -> {
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getErrorMessage()).isNotBlank();
            assertThat(result.getDocuments()).isEmpty();
        });
        verifyNoInteractions(client);
    }

    @Test
    void responseCountMismatchDoesNotMisassignEvenTheFirstDocument() throws Exception {
        when(client.msearch(any(MsearchRequest.class), eq(Map.class))).thenReturn(MsearchResponse.of(b -> b.took(1)
                .responses(r -> r.result(i -> i.status(200).took(1).timedOut(false)
                        .shards(s -> s.total(1).successful(1).failed(0)).hits(h -> h.hits(List.of()))))));

        List<SearchResult<?>> results = service.multiSearch(
                List.of(new SearchQuery("one"), new SearchQuery(" "), new SearchQuery("two")));

        assertThat(results).hasSize(3);
        assertFailure(results.get(0), "数量");
        assertFailure(results.get(1), "索引");
        assertFailure(results.get(2), "数量");
    }

    @Test
    void transportFailureOnlyAffectsSubmittedQueries() throws Exception {
        when(client.msearch(any(MsearchRequest.class), eq(Map.class))).thenThrow(new IOException("transport down"));

        List<SearchResult<?>> results = service.multiSearch(
                List.of(new SearchQuery(" "), new SearchQuery("one"), new SearchQuery("two")));

        assertThat(results).hasSize(3);
        assertFailure(results.getFirst(), "索引");
        assertFailure(results.get(1), "transport down");
        assertFailure(results.getLast(), "transport down");
    }

    private void assertFailure(SearchResult<?> result, String message) {
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getDocuments()).isEmpty();
        assertThat(result.getErrorMessage()).contains(message);
    }
}
