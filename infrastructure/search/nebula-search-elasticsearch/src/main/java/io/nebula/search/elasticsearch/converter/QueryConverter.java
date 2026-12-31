package io.nebula.search.elasticsearch.converter;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.*;
import io.nebula.search.core.query.builder.BoolQueryBuilder;
import io.nebula.search.core.query.builder.MatchQueryBuilder;
import io.nebula.search.core.query.builder.QueryBuilder;
import io.nebula.search.core.query.builder.RangeQueryBuilder;
import io.nebula.search.core.query.builder.TermQueryBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 查询转换器
 * 将 nebula 的 QueryBuilder 转换为 Elasticsearch Query
 * 
 * @author nebula
 */
public class QueryConverter {
    
    private static final Logger logger = LoggerFactory.getLogger(QueryConverter.class);
    
    /**
     * 转换查询
     * 
     * @param nebulaQueryBuilder nebula 查询构建器
     * @return Elasticsearch Query
     */
    public static Query convert(QueryBuilder nebulaQueryBuilder) {
        return convert(nebulaQueryBuilder, false);
    }

    /** 检索与计数不允许把无法表达的条件降级为 match_all，包含所有嵌套子句。 */
    public static Query convertStrict(QueryBuilder builder) {
        try {
            return convert(builder, true);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("查询条件转换失败", e);
        }
    }

    private static Query convert(QueryBuilder nebulaQueryBuilder, boolean strict) {
        if (nebulaQueryBuilder == null) {
            if (strict) throw new IllegalArgumentException("查询子句不能为空");
            return MatchAllQuery.of(m -> m)._toQuery();
        }

        switch (nebulaQueryBuilder.getQueryType()) {
            case MATCH:
                MatchQueryBuilder match = (MatchQueryBuilder) nebulaQueryBuilder;
                if (strict) requireFieldAndValue(match.getField(), match.getQuery());
                return convertMatchQuery(match);
            case TERM:
                TermQueryBuilder term = (TermQueryBuilder) nebulaQueryBuilder;
                if (strict) requireFieldAndValue(term.getField(), term.getValue());
                return convertTermQuery(term);
            case RANGE:
                RangeQueryBuilder range = (RangeQueryBuilder) nebulaQueryBuilder;
                if (strict && (range.getField() == null || range.getField().isBlank())) {
                    throw new IllegalArgumentException("范围查询字段不能为空");
                }
                return convertRangeQuery(range);
            case BOOL:
                return convertBoolQuery((BoolQueryBuilder) nebulaQueryBuilder, strict);
            case MATCH_ALL:
                return MatchAllQuery.of(m -> m)._toQuery();
            default:
                if (strict) throw new IllegalArgumentException("不支持的查询类型: " + nebulaQueryBuilder.getQueryType());
                logger.warn("Unsupported query type: {}, using match_all", nebulaQueryBuilder.getQueryType());
                return MatchAllQuery.of(m -> m)._toQuery();
        }
    }
    
    private static void requireFieldAndValue(String field, Object value) {
        if (field == null || field.isBlank() || value == null) {
            throw new IllegalArgumentException("查询字段和查询值不能为空");
        }
    }

    /**
     * 转换 Match 查询
     */
    private static Query convertMatchQuery(MatchQueryBuilder matchBuilder) {
        return MatchQuery.of(m -> {
            m.field(matchBuilder.getField())
             .query(String.valueOf(matchBuilder.getQuery()));
            
            if (matchBuilder.getOperator() != null) {
                String operator = matchBuilder.getOperator();
                m.operator(Operator.valueOf(operator.substring(0, 1).toUpperCase() + operator.substring(1).toLowerCase()));
            }
            
            if (matchBuilder.getMinimumShouldMatch() != null) {
                m.minimumShouldMatch(matchBuilder.getMinimumShouldMatch());
            }
            
            if (matchBuilder.getFuzziness() != null) {
                m.fuzziness(matchBuilder.getFuzziness());
            }
            
            if (matchBuilder.getPrefixLength() != null) {
                m.prefixLength(matchBuilder.getPrefixLength());
            }
            
            if (matchBuilder.getMaxExpansions() != null) {
                m.maxExpansions(matchBuilder.getMaxExpansions());
            }
            
            return m;
        })._toQuery();
    }
    
    /**
     * 转换 Term 查询
     */
    private static Query convertTermQuery(TermQueryBuilder termBuilder) {
        return TermQuery.of(t -> {
            t.field(termBuilder.getField())
             .value(FieldValue.of(String.valueOf(termBuilder.getValue())));
            
            if (termBuilder.getBoost() != null) {
                t.boost(termBuilder.getBoost());
            }
            
            return t;
        })._toQuery();
    }
    
    /**
     * 转换 Range 查询
     * ES Java Client 9.x 将 RangeQuery 拆为类型化变体，此处使用 UntypedRangeQuery 保持通用兼容。
     */
    private static Query convertRangeQuery(RangeQueryBuilder rangeBuilder) {
        return RangeQuery.of(r -> r.untyped(u -> {
            u.field(rangeBuilder.getField());

            if (rangeBuilder.getGt() != null) {
                u.gt(co.elastic.clients.json.JsonData.of(rangeBuilder.getGt()));
            }
            if (rangeBuilder.getGte() != null) {
                u.gte(co.elastic.clients.json.JsonData.of(rangeBuilder.getGte()));
            }
            if (rangeBuilder.getLt() != null) {
                u.lt(co.elastic.clients.json.JsonData.of(rangeBuilder.getLt()));
            }
            if (rangeBuilder.getLte() != null) {
                u.lte(co.elastic.clients.json.JsonData.of(rangeBuilder.getLte()));
            }
            if (rangeBuilder.getFormat() != null) {
                u.format(rangeBuilder.getFormat());
            }
            if (rangeBuilder.getTimeZone() != null) {
                u.timeZone(rangeBuilder.getTimeZone());
            }
            if (rangeBuilder.getBoost() != null) {
                u.boost(rangeBuilder.getBoost());
            }

            return u;
        }))._toQuery();
    }
    
    /**
     * 转换 Bool 查询
     */
    private static Query convertBoolQuery(BoolQueryBuilder boolBuilder, boolean strict) {
        return BoolQuery.of(b -> {
            // 处理 must 子句
            for (QueryBuilder mustQuery : boolBuilder.getMust()) {
                b.must(convert(mustQuery, strict));
            }
            
            // 处理 should 子句
            for (QueryBuilder shouldQuery : boolBuilder.getShould()) {
                b.should(convert(shouldQuery, strict));
            }
            
            // 处理 mustNot 子句
            for (QueryBuilder mustNotQuery : boolBuilder.getMustNot()) {
                b.mustNot(convert(mustNotQuery, strict));
            }
            
            // 处理 filter 子句
            for (QueryBuilder filterQuery : boolBuilder.getFilter()) {
                b.filter(convert(filterQuery, strict));
            }
            
            // 处理 minimumShouldMatch
            if (boolBuilder.getMinimumShouldMatch() != null) {
                b.minimumShouldMatch(boolBuilder.getMinimumShouldMatch());
            }
            
            // 处理 boost
            if (boolBuilder.getBoost() != null) {
                b.boost(boolBuilder.getBoost());
            }
            
            return b;
        })._toQuery();
    }
}
