package io.nebula.search.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.CountRequest;
import co.elastic.clients.elasticsearch.core.CountResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.util.ObjectBuilder;
import io.nebula.search.core.query.SearchQuery;
import io.nebula.search.core.query.builder.BoolQueryBuilder;
import io.nebula.search.core.query.builder.QueryType;
import io.nebula.search.core.query.builder.TermQueryBuilder;
import io.nebula.search.elasticsearch.config.ElasticsearchProperties;
import io.nebula.search.elasticsearch.service.ElasticsearchSearchService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class SearchRequestContractTest {
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchProperties properties = new ElasticsearchProperties();
    private final ElasticsearchSearchService service = new ElasticsearchSearchService(client, properties);

    @Test
    void searchScrollAndCountUseTheSameSearchSpace() throws Exception {
        properties.setIndexPrefix("tenant");
        SearchQuery query = SearchQuery.builder().indices("first", "second")
                .query(new BoolQueryBuilder().should(new TermQueryBuilder("name", "abc")))
                .filter(new TermQueryBuilder("category", "A"))
                .sort(List.of(Map.of("rank", "desc"), Map.of("created", Map.of("order", "ASC"))))
                .from(4).size(2).build();
        stubSearch();
        CountResponse response = mock(CountResponse.class);
        when(response.count()).thenReturn(5L);
        when(client.count(any(Function.class))).thenReturn(response);
        assertThat(service.search(query, String.class).isSuccess()).isTrue();
        assertThat(service.scrollSearch(query, String.class).isSuccess()).isTrue();
        assertThat(service.count(query)).isEqualTo(5L);

        var requests = capturedSearchRequests(2);
        for (SearchRequest request : requests) {
            assertThat(request.index()).containsExactly("tenant_first", "tenant_second");
            assertThat(request.query().bool().filter().getFirst().term().field()).isEqualTo("category");
            assertThat(request.query().bool().must().getFirst().bool().should().getFirst().term().field())
                    .isEqualTo("name");
            assertThat(request.from()).isEqualTo(4);
            assertThat(request.size()).isEqualTo(2);
            assertThat(request.sort()).extracting(s -> s.field().field()).containsExactly("rank", "created");
            assertThat(request.sort()).extracting(s -> s.field().order()).containsExactly(SortOrder.Desc, SortOrder.Asc);
        }
        assertThat(requests.getFirst().scroll()).isNull();
        assertThat(requests.getLast().scroll().time()).isEqualTo("60000ms");

        ArgumentCaptor<Function<CountRequest.Builder, ObjectBuilder<CountRequest>>> count =
                ArgumentCaptor.forClass(Function.class);
        verify(client).count(count.capture());
        CountRequest request = count.getValue().apply(new CountRequest.Builder()).build();
        assertThat(request.index()).isEqualTo(requests.getFirst().index());
        assertThat(request.query().toString()).isEqualTo(requests.getFirst().query().toString());
    }

    @Test
    void filterOnlyIsNotDiscardedAndUnfilteredSearchStillMatchesAll() throws Exception {
        properties.setIndexPrefix("");
        stubSearch();
        SearchQuery query = SearchQuery.builder().indices("first", "second")
                .filter(new TermQueryBuilder("category", "A")).sort(List.of(Map.of("rank", "desc")))
                .from(4).size(2).build();
        service.search(query, String.class);
        service.search(new SearchQuery("first"), String.class);
        var requests = capturedSearchRequests(2);
        SearchRequest request = requests.getFirst();
        assertThat(request.toString()).contains("/first,second/_search", "\"filter\"", "\"category\"", "\"A\"")
                .doesNotContain("match_all");
        assertThat(request.query().bool().must()).isEmpty();
        assertThat(requests.getLast().query().isMatchAll()).isTrue();
    }

    @Test
    void scoreSortAndMainQueryArePreservedWithoutAFilter() throws Exception {
        stubSearch();
        service.search(SearchQuery.builder().index("only").query(new TermQueryBuilder("category", "A"))
                .sort(List.of(Map.of("_score", Map.of("order", "desc")))).build(), String.class);
        SearchRequest request = capturedSearchRequests(1).getFirst();
        assertThat(request.query().term().field()).isEqualTo("category");
        assertThat(request.sort().getFirst().score().order()).isEqualTo(SortOrder.Desc);
    }

    @Test
    void invalidOrUnsupportedClausesCannotWidenTheSearch() {
        for (SearchQuery invalid : List.of(
                new SearchQuery(), new SearchQuery(new String[0]), new SearchQuery(new String[]{"x", " "}),
                SearchQuery.builder().index("x").query(() -> QueryType.PREFIX).build(),
                SearchQuery.builder().index("x").filter(new BoolQueryBuilder().mustNot(() -> QueryType.EXISTS)).build(),
                SearchQuery.builder().index("x").query(new BoolQueryBuilder().should(null)).build(),
                SearchQuery.builder().index("x").filter(new TermQueryBuilder(" ", "value")).build())) {
            assertThatIllegalArgumentException().isThrownBy(() -> service.search(invalid, String.class));
            assertThatIllegalArgumentException().isThrownBy(() -> service.count(invalid));
            assertThatIllegalArgumentException().isThrownBy(() -> service.scrollSearch(invalid, String.class));
        }
        verifyNoInteractions(client);
    }

    @Test
    void rejectsMalformedSortBeforeSearchOrScrollAndDoesNotApplySortToCount() throws Exception {
        for (Map<String, Object> sort : List.<Map<String, Object>>of(Map.of(), Map.of("", "desc"),
                Map.of("rank", "reverse"), Map.of("rank", Map.of("missing", "last")),
                Map.of("rank", "asc", "tie", "desc"))) {
            SearchQuery query = SearchQuery.builder().index("x").sort(List.of(sort)).build();
            assertThatIllegalArgumentException().isThrownBy(() -> service.search(query, String.class));
            assertThatIllegalArgumentException().isThrownBy(() -> service.scrollSearch(query, String.class));
        }
        verifyNoInteractions(client);
        CountResponse response = mock(CountResponse.class);
        when(response.count()).thenReturn(2L);
        when(client.count(any(Function.class))).thenReturn(response);
        assertThat(service.count(SearchQuery.builder().index("x").sort(List.of(Map.of("invalid", "bad"))).build()))
                .isEqualTo(2L);
    }

    private void stubSearch() throws Exception {
        SearchResponse<String> response = SearchResponse.of(s -> s.took(1).timedOut(false)
                .shards(sh -> sh.total(1).successful(1).failed(0)).hits(h -> h.hits(List.of())));
        when(client.search(any(Function.class), eq(String.class))).thenReturn(response);
    }

    private List<SearchRequest> capturedSearchRequests(int n) throws Exception {
        ArgumentCaptor<Function<SearchRequest.Builder, ObjectBuilder<SearchRequest>>> captor =
                ArgumentCaptor.forClass(Function.class);
        verify(client, times(n)).search(captor.capture(), eq(String.class));
        return captor.getAllValues().stream().map(fn -> fn.apply(new SearchRequest.Builder()).build()).toList();
    }
}
