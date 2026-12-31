package io.nebula.search.elasticsearch;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.util.ObjectBuilder;
import io.nebula.search.core.model.SearchResult;
import io.nebula.search.core.query.SearchQuery;
import io.nebula.search.core.query.builder.*;
import io.nebula.search.elasticsearch.config.ElasticsearchProperties;
import io.nebula.search.elasticsearch.service.ElasticsearchSearchService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Elasticsearch 搜索操作测试
 * 测试各种查询类型
 */
@ExtendWith(MockitoExtension.class)
class SearchOperationsTest {

    @Mock
    private ElasticsearchClient elasticsearchClient;

    @Test
    void testMatchQueryAndSorting() throws Exception {
        SearchQuery query = SearchQuery.builder().index("test-index")
                .query(new MatchQueryBuilder("name", "bike"))
                .sort(List.of(Map.of("rank", "desc"))).from(0).size(10).build();

        SearchRequest request = search(query, 2, "doc-2", "doc-1");

        assertThat(request.query().match().field()).isEqualTo("name");
        assertThat(request.query().match().query().stringValue()).isEqualTo("bike");
        assertThat(request.sort()).singleElement().satisfies(sort -> {
            assertThat(sort.field().field()).isEqualTo("rank");
            assertThat(sort.field().order()).isEqualTo(SortOrder.Desc);
        });
    }

    @Test
    void testTermQuery() throws Exception {
        SearchQuery query = SearchQuery.builder().index("test-index")
                .query(new TermQueryBuilder("content", "exact match")).build();

        var term = search(query, 1, "doc-1").query().term();

        assertThat(term.field()).isEqualTo("content");
        assertThat(term.value().stringValue()).isEqualTo("exact match");
    }

    @Test
    void testBoolQuery() throws Exception {
        BoolQueryBuilder bool = new BoolQueryBuilder();
        bool.must(new MatchQueryBuilder("content", "bike"));
        bool.should(new TermQueryBuilder("tag", "tag1"));
        bool.mustNot(new TermQueryBuilder("status", "deleted"));
        SearchQuery query = SearchQuery.builder().index("test-index").query(bool).build();

        var clauses = search(query, 1, "doc-1").query().bool();

        assertThat(clauses.must()).singleElement().satisfies(q -> {
            assertThat(q.match().field()).isEqualTo("content");
            assertThat(q.match().query().stringValue()).isEqualTo("bike");
        });
        assertThat(clauses.should()).singleElement().satisfies(q -> {
            assertThat(q.term().field()).isEqualTo("tag");
            assertThat(q.term().value().stringValue()).isEqualTo("tag1");
        });
        assertThat(clauses.mustNot()).singleElement().satisfies(q -> {
            assertThat(q.term().field()).isEqualTo("status");
            assertThat(q.term().value().stringValue()).isEqualTo("deleted");
        });
    }

    @Test
    void testRangeQuery() throws Exception {
        SearchQuery query = SearchQuery.builder().index("test-index")
                .query(new RangeQueryBuilder("price").gte(100).lte(200)).build();

        var range = search(query, 1, "doc-1").query().range().untyped();

        assertThat(range.field()).isEqualTo("price");
        assertThat(range.gte().toString()).isEqualTo("100");
        assertThat(range.lte().toString()).isEqualTo("200");
    }

    @Test
    void testPagination() throws Exception {
        SearchQuery query = SearchQuery.builder().index("test-index")
                .query(new MatchAllQueryBuilder()).from(10).size(10).build();

        SearchRequest request = search(query, 100, "doc-1");

        assertThat(request.query().isMatchAll()).isTrue();
        assertThat(request.from()).isEqualTo(10);
        assertThat(request.size()).isEqualTo(10);
    }

    @SuppressWarnings("unchecked")
    private SearchRequest search(SearchQuery query, long total, String... ids) throws Exception {
        var properties = new ElasticsearchProperties();
        properties.setIndexPrefix("test");
        properties.setDefaultShards(1);
        properties.setDefaultReplicas(0);
        properties.setBulkTimeout(Duration.ofSeconds(30));
        properties.setScrollTimeout(Duration.ofMinutes(1));
        var service = new ElasticsearchSearchService(elasticsearchClient, properties);
        var hits = Arrays.stream(ids).map(id -> Hit.<TestDocument>of(hit -> hit.index("test_test-index")
                .id(id).score(1.0).source(new TestDocument(id, "bike content", "tag1")))).toList();
        SearchResponse<TestDocument> response = SearchResponse.of(r -> r.took(10).timedOut(false)
                .shards(sh -> sh.total(1).successful(1).failed(0))
                .hits(h -> h.maxScore(1.0).total(t -> t.value(total).relation(TotalHitsRelation.Eq)).hits(hits)));
        when(elasticsearchClient.search(any(Function.class), eq(TestDocument.class))).thenReturn(response);

        SearchResult<TestDocument> result = service.search(query, TestDocument.class);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getTotalHits()).isEqualTo(total);
        assertThat(result.getDocuments()).extracting(doc -> doc.getId()).containsExactly(ids);
        ArgumentCaptor<Function<SearchRequest.Builder, ObjectBuilder<SearchRequest>>> captor =
                ArgumentCaptor.forClass(Function.class);
        verify(elasticsearchClient).search(captor.capture(), eq(TestDocument.class));
        return captor.getValue().apply(new SearchRequest.Builder()).build();
    }

    // 测试文档类
    static class TestDocument {
        private String id;
        private String content;
        private String tag;

        public TestDocument() {
        }

        public TestDocument(String id, String content, String tag) {
            this.id = id;
            this.content = content;
            this.tag = tag;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }

        public String getTag() {
            return tag;
        }

        public void setTag(String tag) {
            this.tag = tag;
        }
    }
}
