package com.tencent.supersonic.headless.server.utils;

import com.google.common.collect.Lists;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.PipelineTraceContext;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.enums.ChatWorkflowState;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.request.SemanticQueryReq;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.SemanticTranslateResp;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.corrector.LLMPhysicalSqlCorrector;
import com.tencent.supersonic.headless.chat.corrector.SemanticCorrector;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.SemanticQuery;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatWorkflowEngineTest {

    @Test
    void testLazyFallback_top1Succeeds_skipsOtherCandidatesAndPreservesCompletedState() {
        List<String> semanticCorrected = new CopyOnWriteArrayList<>();
        List<String> translated = new CopyOnWriteArrayList<>();
        List<String> physicalCorrected = new CopyOnWriteArrayList<>();

        SemanticQuery q1 = stubQuery("SQL_1");
        SemanticQuery q2 = stubQuery("SQL_2");
        SemanticQuery q3 = stubQuery("SQL_3");

        ChatWorkflowEngine engine = newEngine(
                ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK,
                Lists.newArrayList(
                        recordingSemanticCorrector(semanticCorrected),
                        recordingPhysicalCorrector(physicalCorrected)),
                Runnable::run,
                sql -> {
                    translated.add(sql);
                    if (sql.contains("SQL_1")) {
                        return SemanticTranslateResp.builder()
                                .isOk(true).querySQL("SELECT 1 FROM physical_t1").build();
                    }
                    return SemanticTranslateResp.builder()
                            .isOk(false).errMsg("bad sql: " + sql).build();
                });

        ChatQueryContext ctx = buildContext(Lists.newArrayList(q1, q2, q3));
        engine.start(ChatWorkflowState.S2SQL_CORRECTING, ctx);

        ParseResp resp = ctx.getParseResp();
        assertEquals(ParseResp.ParseState.COMPLETED, resp.getState());
        assertNull(resp.getErrorMsg());
        assertEquals(1, resp.getSelectedParses().size());
        assertSame(q1.getParseInfo(), resp.getSelectedParses().get(0));
        assertEquals(1, resp.getSelectedParses().get(0).getId());
        assertEquals(1, ctx.getCandidateQueries().size());

        assertEquals(Collections.singletonList("SQL_1"), semanticCorrected);
        assertEquals(Collections.singletonList("SQL_1_CORRECTED"), translated);
        assertEquals(Collections.singletonList("SELECT 1 FROM physical_t1"), physicalCorrected);
        assertEquals("SELECT 1 FROM physical_t1 /* phys */",
                q1.getParseInfo().getSqlInfo().getQuerySQL());
    }

    @Test
    void testLazyFallback_top1Fails_promotesSecondCandidateOnDemand() {
        List<String> semanticCorrected = new CopyOnWriteArrayList<>();
        List<String> translated = new CopyOnWriteArrayList<>();
        List<String> physicalCorrected = new CopyOnWriteArrayList<>();

        SemanticQuery q1 = stubQuery("SQL_1");
        SemanticQuery q2 = stubQuery("SQL_2");
        SemanticQuery q3 = stubQuery("SQL_3");

        ChatWorkflowEngine engine = newEngine(
                ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK,
                Lists.newArrayList(
                        recordingSemanticCorrector(semanticCorrected),
                        recordingPhysicalCorrector(physicalCorrected)),
                Runnable::run,
                sql -> {
                    translated.add(sql);
                    if (sql.contains("SQL_2")) {
                        return SemanticTranslateResp.builder()
                                .isOk(true).querySQL("SELECT 2 FROM physical_t2").build();
                    }
                    return SemanticTranslateResp.builder()
                            .isOk(false).errMsg("translate failed: " + sql).build();
                });

        ChatQueryContext ctx = buildContext(Lists.newArrayList(q1, q2, q3));
        TraceNode root;
        try (PipelineTraceContext.SessionScope scope =
                     PipelineTrace.open("PARSE", "LazyFallbackTest", true)) {
            engine.start(ChatWorkflowState.S2SQL_CORRECTING, ctx);
            root = scope.finish();
        }

        ParseResp resp = ctx.getParseResp();
        assertEquals(ParseResp.ParseState.COMPLETED, resp.getState());
        assertNull(resp.getErrorMsg());
        assertEquals(1, resp.getSelectedParses().size());
        assertSame(q2.getParseInfo(), resp.getSelectedParses().get(0));
        assertEquals(1, resp.getSelectedParses().get(0).getId());
        assertEquals(1, ctx.getCandidateQueries().size());
        assertSame(q2, ctx.getCandidateQueries().get(0));

        assertEquals(Lists.newArrayList("SQL_1", "SQL_2"), semanticCorrected);
        assertEquals(Lists.newArrayList("SQL_1_CORRECTED", "SQL_2_CORRECTED"), translated);
        assertEquals(Collections.singletonList("SELECT 2 FROM physical_t2"), physicalCorrected);
        assertEquals("SELECT 2 FROM physical_t2 /* phys */",
                q2.getParseInfo().getSqlInfo().getQuerySQL());

        TraceNode fallbackNode = findNodeByName(root, "FallbackCandidate#2");
        assertNotNull(fallbackNode);
        Map<String, Object> attrs = fallbackNode.getAttrs();
        assertNotNull(attrs);
        assertEquals(Boolean.TRUE, attrs.get("fallbackPromoted"));
        assertEquals(2, attrs.get("originalRank"));
    }

    @Test
    void testLazyFallback_allFail_setsFailedAndSkipsPhysicalCorrector() {
        List<String> physicalCorrected = new CopyOnWriteArrayList<>();

        SemanticQuery q1 = stubQuery("SQL_1");
        SemanticQuery q2 = stubQuery("SQL_2");

        ChatWorkflowEngine engine = newEngine(
                ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK,
                Lists.newArrayList(
                        recordingSemanticCorrector(new CopyOnWriteArrayList<>()),
                        recordingPhysicalCorrector(physicalCorrected)),
                Runnable::run,
                sql -> SemanticTranslateResp.builder()
                        .isOk(false).errMsg("err:" + sql).build());

        ChatQueryContext ctx = buildContext(Lists.newArrayList(q1, q2));
        engine.start(ChatWorkflowState.S2SQL_CORRECTING, ctx);

        ParseResp resp = ctx.getParseResp();
        assertEquals(ParseResp.ParseState.FAILED, resp.getState());
        assertNotNull(resp.getErrorMsg());
        assertTrue(resp.getErrorMsg().contains("err:SQL_1_CORRECTED"));
        assertTrue(resp.getErrorMsg().contains("err:SQL_2_CORRECTED"));
        assertTrue(physicalCorrected.isEmpty());
    }

    @Test
    void testAllParallel_partialSuccess_keepsSucceededInOrderWithoutStatePollution() {
        List<String> semanticCorrected = new CopyOnWriteArrayList<>();
        List<String> physicalCorrected = new CopyOnWriteArrayList<>();

        SemanticQuery q1 = stubQuery("SQL_1");
        SemanticQuery q2 = stubQuery("SQL_2");
        SemanticQuery q3 = stubQuery("SQL_3");

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            ChatWorkflowEngine engine = newEngine(
                    ParserConfig.CANDIDATE_STRATEGY_ALL_PARALLEL,
                    Lists.newArrayList(
                            recordingSemanticCorrector(semanticCorrected),
                            recordingPhysicalCorrector(physicalCorrected)),
                    pool,
                    sql -> {
                        if (sql.contains("SQL_2")) {
                            return SemanticTranslateResp.builder()
                                    .isOk(false).errMsg("candidate 2 invalid").build();
                        }
                        return SemanticTranslateResp.builder()
                                .isOk(true).querySQL("PHYS_" + sql).build();
                    });

            ChatQueryContext ctx = buildContext(Lists.newArrayList(q1, q2, q3));
            TraceNode root;
            try (PipelineTraceContext.SessionScope scope =
                         PipelineTrace.open("PARSE", "AllParallelTest", true)) {
                engine.start(ChatWorkflowState.S2SQL_CORRECTING, ctx);
                root = scope.finish();
            }

            ParseResp resp = ctx.getParseResp();
            assertEquals(ParseResp.ParseState.COMPLETED, resp.getState());
            assertNull(resp.getErrorMsg());
            assertEquals(2, resp.getSelectedParses().size());
            assertSame(q1.getParseInfo(), resp.getSelectedParses().get(0));
            assertSame(q3.getParseInfo(), resp.getSelectedParses().get(1));
            assertEquals(1, resp.getSelectedParses().get(0).getId());
            assertEquals(2, resp.getSelectedParses().get(1).getId());

            assertEquals(3, semanticCorrected.size());
            assertEquals(2, physicalCorrected.size());
            assertEquals("PHYS_SQL_1_CORRECTED /* phys */",
                    q1.getParseInfo().getSqlInfo().getQuerySQL());
            assertEquals("PHYS_SQL_3_CORRECTED /* phys */",
                    q3.getParseInfo().getSqlInfo().getQuerySQL());

            TraceNode translatingNode = findNodeByName(root, "SemanticTranslating");
            assertNotNull(translatingNode);
            assertEquals(3, translatingNode.getChildren().size());
        } finally {
            pool.shutdownNow();
        }
    }

    private ChatWorkflowEngine newEngine(String strategy,
            List<SemanticCorrector> correctors,
            Executor executor,
            Function<String, SemanticTranslateResp> translator) {
        return new ChatWorkflowEngine(Collections.emptyList(), Collections.emptyList(),
                correctors, executor) {
            @Override
            protected String resolveCandidateStrategy() {
                return strategy;
            }

            @Override
            protected SemanticQuery createSemanticQuery(SemanticParseInfo parseInfo) {
                return stubQuery(parseInfo.getSqlInfo().getParsedS2SQL());
            }

            @Override
            protected SemanticTranslateResp translateSemanticQuery(SemanticQueryReq req, User user) {
                QuerySqlReq sqlReq = (QuerySqlReq) req;
                return translator.apply(sqlReq.getSql());
            }
        };
    }

    private ChatQueryContext buildContext(List<SemanticQuery> candidateQueries) {
        QueryNLReq req = new QueryNLReq();
        req.setQueryText("test question");
        req.setUser(User.getDefaultUser());
        ChatQueryContext ctx = new ChatQueryContext(req);
        ctx.setCandidateQueries(candidateQueries);
        ParseResp parseResp = new ParseResp("test question");
        parseResp.setState(ParseResp.ParseState.PENDING);
        ctx.setParseResp(parseResp);
        return ctx;
    }

    private SemanticCorrector recordingSemanticCorrector(List<String> sink) {
        return (chatQueryContext, semanticParseInfo) -> {
            String parsed = semanticParseInfo.getSqlInfo().getParsedS2SQL();
            sink.add(parsed);
            semanticParseInfo.getSqlInfo().setCorrectedS2SQL(parsed + "_CORRECTED");
        };
    }

    private LLMPhysicalSqlCorrector recordingPhysicalCorrector(List<String> sink) {
        return new LLMPhysicalSqlCorrector() {
            @Override
            public void correct(ChatQueryContext chatQueryContext,
                    SemanticParseInfo semanticParseInfo) {
                String before = semanticParseInfo.getSqlInfo().getQuerySQL();
                sink.add(before);
                semanticParseInfo.getSqlInfo().setCorrectedQuerySQL(before + " /* phys */");
            }
        };
    }

    private SemanticQuery stubQuery(String parsedSql) {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setQueryMode("LLM_S2SQL");
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setParsedS2SQL(parsedSql);
        parseInfo.setSqlInfo(sqlInfo);
        return new SemanticQuery() {
            private SemanticParseInfo info = parseInfo;

            @Override
            public String getQueryMode() {
                return "LLM_S2SQL";
            }

            @Override
            public SemanticQueryReq buildSemanticQueryReq() {
                QuerySqlReq req = new QuerySqlReq();
                String activeSql = info.getSqlInfo().getCorrectedS2SQL() != null
                        ? info.getSqlInfo().getCorrectedS2SQL()
                        : info.getSqlInfo().getParsedS2SQL();
                req.setSql(activeSql);
                return req;
            }

            @Override
            public void buildS2Sql(DataSetSchema dataSetSchema) {
            }

            @Override
            public SemanticParseInfo getParseInfo() {
                return info;
            }

            @Override
            public void setParseInfo(SemanticParseInfo semanticParseInfo) {
                this.info = semanticParseInfo;
            }
        };
    }

    private TraceNode findNodeByName(TraceNode node, String name) {
        if (node == null) {
            return null;
        }
        if (name.equals(node.getName())) {
            return node;
        }
        if (node.getChildren() != null) {
            for (TraceNode child : node.getChildren()) {
                TraceNode found = findNodeByName(child, name);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
