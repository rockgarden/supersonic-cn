package com.tencent.supersonic.headless.core.translator.parser;

import com.google.common.collect.Lists;
import com.tencent.supersonic.headless.api.pojo.FieldParam;
import com.tencent.supersonic.headless.api.pojo.Measure;
import com.tencent.supersonic.headless.api.pojo.MetricDefineByFieldParams;
import com.tencent.supersonic.headless.api.pojo.MetricDefineByMeasureParams;
import com.tencent.supersonic.headless.api.pojo.ModelDetail;
import com.tencent.supersonic.headless.api.pojo.enums.MetricDefineType;
import com.tencent.supersonic.headless.api.pojo.response.MetricSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.api.pojo.response.SemanticSchemaResp;
import com.tencent.supersonic.headless.core.pojo.OntologyQuery;
import com.tencent.supersonic.headless.core.pojo.QueryStatement;
import com.tencent.supersonic.headless.core.pojo.SqlQuery;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricExpressionParserTest {

    @Test
    void expandsMeasureAggEvenWhenModelDetailMeasuresWereCleared() throws Exception {
        MetricExpressionParser parser = new MetricExpressionParser();
        QueryStatement statement = buildSingerStatement(
                "SELECT genre, singer_count, js_play_cnt FROM t_3 GROUP BY genre", false);

        parser.parse(statement);

        String translated = statement.getSqlQuery().getSql();
        assertTrue(translated.toLowerCase().contains("count(distinct singer_name)"),
                "Expected singer_count expanded: " + translated);
        assertTrue(translated.toLowerCase().contains("sum(js_play_cnt)"),
                "Expected js_play_cnt expanded via fallback measure agg: " + translated);
    }

    @Test
    void avoidsDoubleAggregationWhenS2SqlAlreadyWrapsMetricsInSum() throws Exception {
        MetricExpressionParser parser = new MetricExpressionParser();
        QueryStatement statement = buildSingerStatement(
                "SELECT genre, SUM(singer_count), SUM(js_play_cnt) FROM t_3 GROUP BY genre", true);

        parser.parse(statement);

        String translated = statement.getSqlQuery().getSql();
        String lower = translated.toLowerCase();
        assertTrue(lower.contains("count(distinct singer_name)"),
                "Expected singer_count expanded: " + translated);
        assertTrue(lower.contains("sum(js_play_cnt)"),
                "Expected js_play_cnt expanded: " + translated);
        assertFalse(lower.contains("sum(sum("),
                "Must not produce double sum(sum(...)): " + translated);
        assertFalse(lower.contains("sum(count("),
                "Must not wrap count(distinct ...) inside sum(): " + translated);
        assertEquals(
                "SELECT genre, count(DISTINCT singer_name) AS singer_count, sum(js_play_cnt) AS js_play_cnt FROM t_3 GROUP BY genre",
                translated);
    }

    private QueryStatement buildSingerStatement(String sql, boolean includeModelMeasures) {
        ModelDetail modelDetail = new ModelDetail();
        modelDetail.setMeasures(includeModelMeasures
                ? Lists.newArrayList(new Measure("播放量", "js_play_cnt", "sum", 1))
                : Collections.emptyList());

        ModelResp modelResp = new ModelResp();
        modelResp.setId(7L);
        modelResp.setBizName("singer");
        modelResp.setModelDetail(modelDetail);

        MetricSchemaResp singerCount = new MetricSchemaResp();
        singerCount.setBizName("singer_count");
        singerCount.setName("歌手数");
        singerCount.setMetricDefineType(MetricDefineType.FIELD);
        MetricDefineByFieldParams fieldParams = new MetricDefineByFieldParams();
        fieldParams.setExpr("count(distinct singer_name)");
        fieldParams.setFields(Lists.newArrayList(new FieldParam("singer_name")));
        singerCount.setMetricDefineByFieldParams(fieldParams);

        MetricSchemaResp playCount = new MetricSchemaResp();
        playCount.setBizName("js_play_cnt");
        playCount.setName("播放量");
        playCount.setMetricDefineType(MetricDefineType.MEASURE);
        MetricDefineByMeasureParams measureParams = new MetricDefineByMeasureParams();
        measureParams.setExpr("js_play_cnt");
        measureParams.setMeasures(
                Lists.newArrayList(new Measure("播放量", "js_play_cnt", "sum", 1)));
        playCount.setMetricDefineByMeasureParams(measureParams);

        SemanticSchemaResp semanticSchema = new SemanticSchemaResp();
        semanticSchema.setModelResps(List.of(modelResp));
        semanticSchema.setMetrics(List.of(singerCount, playCount));

        OntologyQuery ontologyQuery = new OntologyQuery();
        LinkedHashSet<MetricSchemaResp> queryMetrics = new LinkedHashSet<>();
        queryMetrics.add(singerCount);
        queryMetrics.add(playCount);
        ontologyQuery.getMetricMap().put("singer", queryMetrics);

        SqlQuery sqlQuery = new SqlQuery();
        sqlQuery.setTable("t_3");
        sqlQuery.setSql(sql);

        QueryStatement statement = new QueryStatement();
        statement.setSemanticSchema(semanticSchema);
        statement.setOntologyQuery(ontologyQuery);
        statement.setSqlQuery(sqlQuery);
        return statement;
    }
}
