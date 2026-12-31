package io.nebula.search.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Suggestion;
import co.elastic.clients.util.ObjectBuilder;
import io.nebula.search.core.model.SuggestResult;
import io.nebula.search.core.query.SuggestQuery;
import io.nebula.search.core.suggestion.CompletionSuggester;
import io.nebula.search.core.suggestion.PhraseSuggester;
import io.nebula.search.core.suggestion.TermSuggester;
import io.nebula.search.elasticsearch.config.ElasticsearchProperties;
import io.nebula.search.elasticsearch.service.ElasticsearchSearchService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class SuggestTest {
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchSearchService service =
            new ElasticsearchSearchService(client, new ElasticsearchProperties());

    @Test
    void testTermSuggester() throws Exception {
        SuggestQuery query = SuggestQuery.builder().indices("first", "second")
                .addSuggester(new TermSuggester("fix", "frok fork", "message")).build();
        Suggestion<Void> first = Suggestion.of(s -> s.term(t -> t.text("frok").offset(0).length(4)
                .options(o -> o.text("fork").freq(4).score(0.9))
                .options(o -> o.text("frog").freq(3).score(0.8))));
        Suggestion<Void> second = Suggestion.of(s -> s.term(t -> t.text("fork").offset(5).length(4)
                .options(o -> o.text("fork").freq(2).score(0.8))));
        stubSuggestions(Map.of("fix", List.of(first, second)));

        SuggestResult result = service.suggest(query);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getSuggestions().get("fix")).containsExactly("fork", "frog", "fork");
        ArgumentCaptor<Function<SearchRequest.Builder, ObjectBuilder<SearchRequest>>> captor =
                ArgumentCaptor.forClass(Function.class);
        verify(client).search(captor.capture(), eq(Void.class));
        SearchRequest request = captor.getValue().apply(new SearchRequest.Builder()).build();
        assertThat(request.index()).containsExactly("nebula_first", "nebula_second");
        assertThat(request.size()).isZero();
        assertThat(request.suggest().suggesters().get("fix").term().field()).isEqualTo("message");
    }

    @Test
    void testPhraseSuggester() throws Exception {
        PhraseSuggester phrase = new PhraseSuggester("phrase", "noble prize", "title");
        phrase.confidence(0.5f).highlight("<em>", "</em>");
        SuggestQuery query = SuggestQuery.builder().index("first").addSuggester(phrase).build();
        Suggestion<Void> suggestion = Suggestion.of(s -> s.phrase(p -> p.text("noble prize").offset(0).length(11)
                .options(o -> o.text("nobel prize").highlighted("<em>nobel</em> prize").score(1.0))));
        stubSuggestions(Map.of("phrase", List.of(suggestion)));

        SuggestResult result = service.suggest(query);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getSuggestions().get("phrase")).containsExactly("nobel prize");
    }

    @Test
    void testCompletionSuggester() throws Exception {
        SuggestQuery query = SuggestQuery.builder().index("first")
                .addSuggester(new CompletionSuggester("complete", "sea", "suggest").skipDuplicates(true))
                .addSuggester(new CompletionSuggester("empty", "x", "suggest")).build();
        Suggestion<Void> completion = Suggestion.of(s -> s.completion(c -> c.text("sea").length(3).offset(0)
                .options(o -> o.text("search").id("1").index("nebula_first").score(3.0))));
        Suggestion<Void> empty = Suggestion.of(s -> s.completion(c -> c.text("x").length(1).offset(0)
                .options(List.of())));
        stubSuggestions(Map.of("complete", List.of(completion), "empty", List.of(empty)));

        SuggestResult result = service.suggest(query);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getSuggestions()).containsOnlyKeys("complete", "empty");
        assertThat(result.getSuggestions().get("complete")).containsExactly("search");
        assertThat(result.getSuggestions().get("empty")).isEmpty();
    }

    @Test
    void testSuggestWithEmptySuggesters() {
        SuggestResult result = service.suggest(new SuggestQuery());

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getSuggestions()).isEmpty();
        verifyNoInteractions(client);
    }

    @Test
    void testSuggestWithException() throws Exception {
        when(client.search(any(Function.class), eq(Void.class))).thenThrow(new RuntimeException("Search failed"));

        SuggestResult result = service.suggest(termQuery("first"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getErrorMessage()).contains("Search failed");
    }

    @Test
    void emptyResponseIsDistinctFromMalformedResponse() throws Exception {
        SearchResponse<Void> empty = mock(SearchResponse.class);
        when(empty.suggest()).thenReturn(Map.of());
        SearchResponse<Void> malformed = mock(SearchResponse.class);
        when(malformed.suggest()).thenReturn(null);
        when(client.search(any(Function.class), eq(Void.class))).thenReturn(empty).thenReturn(malformed);

        SuggestResult noMatches = service.suggest(termQuery("first"));
        SuggestResult failure = service.suggest(termQuery("first"));

        assertThat(noMatches.isSuccess()).isTrue();
        assertThat(noMatches.getSuggestions()).isEmpty();
        assertThat(failure.isSuccess()).isFalse();
        assertThat(failure.getSuggestions()).isEmpty();
        assertThat(failure.getErrorMessage()).isNotBlank();
    }

    @Test
    void rejectsInvalidSecondIndexBeforeSending() {
        assertThat(service.suggest(termQuery("first", " ")).isSuccess()).isFalse();
        verifyNoInteractions(client);
    }

    private SuggestQuery termQuery(String... indices) {
        return SuggestQuery.builder().indices(indices).addSuggester(new TermSuggester("fix", "frok", "word")).build();
    }

    private void stubSuggestions(Map<String, List<Suggestion<Void>>> suggestions) throws Exception {
        SearchResponse<Void> response = SearchResponse.of(s -> s.took(1).timedOut(false)
                .shards(sh -> sh.total(1).successful(1).failed(0)).hits(h -> h.hits(List.of()))
                .suggest(suggestions));
        when(client.search(any(Function.class), eq(Void.class))).thenReturn(response);
    }
}
