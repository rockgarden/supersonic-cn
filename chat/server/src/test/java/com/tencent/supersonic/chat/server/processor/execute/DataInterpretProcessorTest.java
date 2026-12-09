package com.tencent.supersonic.chat.server.processor.execute;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryReviewResult;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryStatus;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryUpdateReq;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.config.ExecuteCorrectionConfig;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.persistence.repository.ChatQueryRepository;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.ChatContextService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.chat.server.util.ResultFormatter;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.headless.api.pojo.AggregateInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.SemanticQueryResp;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataInterpretProcessorTest {

    @AfterEach
    void tearDown() {
        DataInterpretProcessor.clearCacheForTest();
    }

    @Test
    void resolveQuestionPrefersExemplarAndFallsBackToQueryTextNeverTextResult() {
        ChatExecuteReq req = new ChatExecuteReq();
        req.setQueryText("访问过超音数的部门有哪些？");
        ExecuteContext ctx = new ExecuteContext(req);
        QueryResult result = new QueryResult();
        result.setTextResult("| 部门 |\n|:---:|\n| HR |\n");
        ctx.setResponse(result);

        SemanticParseInfo parseInfo = new SemanticParseInfo();
        ctx.setParseInfo(parseInfo);
        assertEquals("访问过超音数的部门有哪些？", DataInterpretHelper.resolveQuestion(ctx));

        Text2SQLExemplar exemplar = Text2SQLExemplar.builder()
                .question("2026年访问过超音数的部门有哪些？")
                .build();
        parseInfo.getProperties().put(Text2SQLExemplar.PROPERTY_KEY, exemplar);
        assertEquals("2026年访问过超音数的部门有哪些？", DataInterpretHelper.resolveQuestion(ctx));
    }

    @Test
    void emptySqlResultShortCircuitsWithRuleWarningAndZeroLlmCalls() {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        TestableDataInterpretProcessor processor =
                new TestableDataInterpretProcessor(mockModel, null, null, null, null);

        ExecuteContext ctx = buildExecuteContext(101L, 10, "2026年华东区利润是多少？",
                "SELECT SUM(profit) FROM sales WHERE region = '华东' AND year = 2026",
                Collections.singletonList(buildColumn("总利润", "total_profit", "元", "NUMBER")),
                Collections.emptyList(), false);

        assertTrue(processor.accept(ctx));
        processor.process(ctx);

        verify(mockModel, never()).generate(any(ChatMessage[].class));
        assertEquals(DataInterpretHelper.STATUS_WARNING, ctx.getResponse().getInterpretStatus());
        assertEquals(DataInterpretHelper.RELEVANCE_PARTIAL,
                ctx.getResponse().getInterpretRelevance());
        assertFalse(Boolean.TRUE.equals(ctx.getResponse().getInterpretStreaming()));
        assertTrue(ctx.getResponse().getInterpretWarning().contains("region = '华东'"));
        assertTrue(ctx.getResponse().getTextSummary().contains("未查询到符合条件的数据"));

        // English empty result
        ExecuteContext enCtx = buildExecuteContext(102L, 10, "What is total profit in 2026?",
                "SELECT SUM(profit) FROM sales WHERE year = 2026",
                Collections.singletonList(buildColumn("total_profit", "total_profit", "USD", "NUMBER")),
                Collections.emptyList(), false);
        processor.process(enCtx);
        assertEquals(DataInterpretHelper.STATUS_WARNING, enCtx.getResponse().getInterpretStatus());
        assertTrue(enCtx.getResponse().getTextSummary().contains("No matching records"));
    }

    @Test
    void formatForInterpretAddsUnitsTruncatesRowsAndBuildsRuleHints() {
        QueryColumn brandCol = buildColumn("品牌名称", "brand", null, "CATEGORY");
        QueryColumn profitCol = buildColumn("总利润", "total_profit", "元", "NUMBER");
        List<QueryColumn> columns = List.of(brandCol, profitCol);

        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            Map<String, Object> row = new HashMap<>();
            row.put("brand", "Brand-" + i);
            row.put("total_profit", null);
            rows.add(row);
        }

        ExecuteContext ctx = buildExecuteContext(103L, 10, "各品牌利润排行",
                "SELECT brand, SUM(profit) FROM sales GROUP BY brand LIMIT 35",
                columns, rows, false);
        ctx.getParseInfo().setLimit(35);

        String formatted = DataInterpretHelper.formatDataForInterpret(
                ctx, ResultFormatter.DEFAULT_INTERPRET_MAX_ROWS);
        assertTrue(formatted.contains("| 品牌名称 | 总利润(元) |"));
        assertTrue(formatted.contains("Brand-30"));
        assertFalse(formatted.contains("Brand-31"));
        assertTrue(formatted.contains("35 rows in total"));
        assertTrue(formatted.contains("LIMIT (35)"));

        String hints = DataInterpretHelper.buildRuleHints(
                ctx, ResultFormatter.DEFAULT_INTERPRET_MAX_ROWS);
        assertTrue(hints.contains("30 of 35"));
        assertTrue(hints.contains("LIMIT (35)"));
        assertTrue(hints.contains("All values are NULL for column(s): 总利润"));
        assertTrue(hints.contains("do NOT report NULL as 0"));
        assertTrue(hints.contains("STATUS: WARNING"));
    }

    @Test
    void parseResponseHandlesStructuredProtocolAndLegacyFallback() {
        String mismatchResp = "STATUS: MISMATCH\n"
                + "RELEVANCE: LOW\n"
                + "WARNING: 提问要求查询利润，但当前结果仅包含访问次数。\n"
                + "SUMMARY:\n"
                + "当前查询返回的是访问次数数据，与您询问的利润指标不符，请确认数据口径。";
        DataInterpretHelper.InterpretOutcome mismatch =
                DataInterpretHelper.parseResponse(mismatchResp);
        assertTrue(mismatch.isStructured());
        assertEquals(DataInterpretHelper.STATUS_MISMATCH, mismatch.getStatus());
        assertEquals(DataInterpretHelper.RELEVANCE_LOW, mismatch.getRelevance());
        assertEquals("提问要求查询利润，但当前结果仅包含访问次数。", mismatch.getWarning());
        assertTrue(mismatch.getSummary().contains("与您询问的利润指标不符"));

        String passResp = "STATUS: PASS\nRELEVANCE: HIGH\nWARNING: NONE\nSUMMARY:\n歌手总数为 6 位。";
        DataInterpretHelper.InterpretOutcome pass = DataInterpretHelper.parseResponse(passResp);
        assertEquals(DataInterpretHelper.STATUS_PASS, pass.getStatus());
        assertEquals(DataInterpretHelper.RELEVANCE_HIGH, pass.getRelevance());
        assertNull(pass.getWarning());
        assertEquals("歌手总数为 6 位。", pass.getSummary());

        // Legacy custom prompt without STATUS header degrades gracefully
        DataInterpretHelper.InterpretOutcome legacy =
                DataInterpretHelper.parseResponse("A100 品牌总利润最高，为 70 亿。");
        assertFalse(legacy.isStructured());
        assertEquals(DataInterpretHelper.STATUS_PASS, legacy.getStatus());
        assertEquals(DataInterpretHelper.RELEVANCE_HIGH, legacy.getRelevance());
        assertNull(legacy.getWarning());
        assertEquals("A100 品牌总利润最高，为 70 亿。", legacy.getSummary());
    }

    @Test
    void syncMismatchDisablesMemoryAndRollsBackChatContext() {
        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(ChatMessage[].class))).thenAnswer(inv -> {
            ChatMessage msg = inv.getArgument(0);
            capturedPrompt.set(msg.text());
            return Response.from(AiMessage.from(
                    "STATUS: MISMATCH\n"
                            + "RELEVANCE: LOW\n"
                            + "WARNING: 提问查销售额，但 SQL 查询的是访问次数。\n"
                            + "SUMMARY:\n"
                            + "当前返回的是访问次数，与您询问的销售额不符。"));
        });

        MemoryService memoryService = mock(MemoryService.class);
        ChatMemory pendingMemory = ChatMemory.builder().id(88L).queryId(201L)
                .status(MemoryStatus.PENDING).build();
        when(memoryService.getMemories(any())).thenReturn(Collections.singletonList(pendingMemory));

        ChatContextService chatContextService = mock(ChatContextService.class);
        SemanticParseInfo previousParse = new SemanticParseInfo();
        previousParse.setId(99);
        ExecuteContext ctx = buildExecuteContext(201L, 20, "各部门销售额是多少？",
                "SELECT dept, SUM(pv) FROM logs GROUP BY dept",
                List.of(buildColumn("部门", "dept", null, "CATEGORY"),
                        buildColumn("访问次数", "pv", "次", "NUMBER")),
                List.of(Map.of("dept", "sales", "pv", 120)),
                false);
        ctx.setPreviousChatContextParseInfo(previousParse);

        ChatContext currentCtx = new ChatContext();
        currentCtx.setChatId(20);
        currentCtx.setParseInfo(ctx.getParseInfo());
        when(chatContextService.getOrCreateContext(20)).thenReturn(currentCtx);

        TestableDataInterpretProcessor processor = new TestableDataInterpretProcessor(
                mockModel, null, memoryService, chatContextService, null);
        processor.process(ctx);

        // Prompt must contain real question, SQL, and unit
        assertNotNull(capturedPrompt.get());
        assertTrue(capturedPrompt.get().contains("#Question: 各部门销售额是多少？"));
        assertTrue(capturedPrompt.get().contains("SELECT dept, SUM(pv) FROM logs GROUP BY dept"));
        assertTrue(capturedPrompt.get().contains("访问次数(次)"));

        // Response status populated
        assertEquals(DataInterpretHelper.STATUS_MISMATCH, ctx.getResponse().getInterpretStatus());
        assertEquals(DataInterpretHelper.RELEVANCE_LOW, ctx.getResponse().getInterpretRelevance());
        assertEquals("提问查销售额，但 SQL 查询的是访问次数。", ctx.getResponse().getInterpretWarning());
        assertEquals("当前返回的是访问次数，与您询问的销售额不符。", ctx.getResponse().getTextSummary());

        // Memory disabled & marked NEGATIVE
        ArgumentCaptor<ChatMemoryUpdateReq> memCaptor =
                ArgumentCaptor.forClass(ChatMemoryUpdateReq.class);
        verify(memoryService).updateMemory(memCaptor.capture(), any(User.class));
        assertEquals(88L, memCaptor.getValue().getId());
        assertEquals(MemoryStatus.DISABLED, memCaptor.getValue().getStatus());
        assertEquals(MemoryReviewResult.NEGATIVE, memCaptor.getValue().getLlmReviewRet());

        // ChatContext rolled back to previousParse
        assertEquals(previousParse, currentCtx.getParseInfo());
        verify(chatContextService).updateContext(currentCtx);
    }

    @Test
    void streamingProcessHidesHeaderWaitsForSaveAndPersistsOutcome() throws Exception {
        CountDownLatch handlerFinished = new CountDownLatch(1);
        StreamingChatLanguageModel streamingModel = mock(StreamingChatLanguageModel.class);
        org.mockito.Mockito.doAnswer(inv -> {
            StreamingResponseHandler<AiMessage> handler = inv.getArgument(1);
            new Thread(() -> {
                handler.onNext("STATUS: WARNING\n");
                handler.onNext("RELEVANCE: PARTIAL\n");
                handler.onNext("WARNING: 仅展示前 3 名。\n");
                handler.onNext("SUMMARY:\n");
                handler.onNext("A100 以 70 亿");
                handler.onNext("领先。");
                handler.onComplete(Response.from(AiMessage.from("")));
                handlerFinished.countDown();
            }).start();
            return null;
        }).when(streamingModel).generate(any(dev.langchain4j.data.message.UserMessage.class), any());

        ChatQueryRepository queryRepo = mock(ChatQueryRepository.class);
        ChatQueryDO queryDO = new ChatQueryDO();
        queryDO.setQuestionId(301L);
        queryDO.setQueryResult("{\"queryMode\":\"LLM_S2SQL\",\"interpretStreaming\":true}");
        when(queryRepo.getChatQueryDO(301L)).thenReturn(queryDO);

        ExecuteContext ctx = buildExecuteContext(301L, 30, "利润最高的品牌 top 3？",
                "SELECT brand, SUM(profit) FROM sales GROUP BY brand ORDER BY 2 DESC LIMIT 3",
                List.of(buildColumn("品牌名称", "brand", null, "CATEGORY"),
                        buildColumn("总利润", "profit", "元", "NUMBER")),
                List.of(Map.of("brand", "A100", "profit", 7000000000L)),
                true);

        TestableDataInterpretProcessor processor = new TestableDataInterpretProcessor(
                null, streamingModel, null, null, queryRepo);
        processor.process(ctx);
        assertTrue(Boolean.TRUE.equals(ctx.getResponse().getInterpretStreaming()));

        // Release save latch (simulating ChatQueryServiceImpl.saveQueryResult completion)
        DataInterpretProcessor.markQuerySaved(301L);
        assertTrue(handlerFinished.await(5, TimeUnit.SECONDS));

        ArgumentCaptor<ChatQueryDO> savedCaptor = ArgumentCaptor.forClass(ChatQueryDO.class);
        verify(queryRepo).updateChatQuery(savedCaptor.capture());
        JSONObject persisted = JSON.parseObject(savedCaptor.getValue().getQueryResult());
        assertEquals("WARNING", persisted.getString("interpretStatus"));
        assertEquals("PARTIAL", persisted.getString("interpretRelevance"));
        assertEquals("仅展示前 3 名。", persisted.getString("interpretWarning"));
        assertEquals("A100 以 70 亿领先。", persisted.getString("textSummary"));
        assertEquals(Boolean.FALSE, persisted.getBoolean("interpretStreaming"));
        assertNull(DataInterpretProcessor.getStreamingSnapshot(301L));
    }

    @Test
    void streamingStateHidesProtocolHeaderUntilSummaryMarkerAppears() {
        DataInterpretHelper.StreamingInterpretState state =
                new DataInterpretHelper.StreamingInterpretState();
        state.appendToken("STATUS: PASS\n");
        assertEquals(DataInterpretHelper.STREAMING_TIP, state.getVisibleText());
        state.appendToken("RELEVANCE: HIGH\nWARNING: NONE\n");
        assertEquals(DataInterpretHelper.STREAMING_TIP, state.getVisibleText());
        state.appendToken("SUMMARY:\n");
        assertEquals(DataInterpretHelper.STREAMING_TIP, state.getVisibleText());
        state.appendToken("当前歌手总数为 6 位。");
        assertEquals("当前歌手总数为 6 位。", state.getVisibleText());
    }

    @Test
    void detectsMissingTimeFilterInRuleHints() {
        String noWhereHint = DataInterpretHelper.detectMissingTimeFilterHint(
                "2023年营收最高的是哪个公司",
                "SELECT `公司名称` FROM `企业数据集` GROUP BY `公司名称` ORDER BY SUM(`营收`) DESC LIMIT 1");
        assertTrue(noWhereHint.contains("CRITICAL"));
        assertTrue(noWhereHint.contains("MISMATCH"));
        assertTrue(noWhereHint.contains("2023年"));

        String noYearInWhereHint = DataInterpretHelper.detectMissingTimeFilterHint(
                "2023年营收最高的是哪个公司",
                "SELECT `公司名称` FROM `企业数据集` WHERE `总部地点` = '美国' GROUP BY `公司名称`");
        assertTrue(noYearInWhereHint.contains("CRITICAL"));

        String validYearHint = DataInterpretHelper.detectMissingTimeFilterHint(
                "2023年营收最高的是哪个公司",
                "SELECT `公司名称` FROM `企业数据集` WHERE `财年` >= '2023' AND `财年` <= '2023' GROUP BY `公司名称`");
        assertEquals("", validYearHint);

        String noTimeQuestionHint = DataInterpretHelper.detectMissingTimeFilterHint(
                "营收最高的是哪个公司",
                "SELECT `公司名称` FROM `企业数据集` GROUP BY `公司名称` ORDER BY SUM(`营收`) DESC LIMIT 1");
        assertEquals("", noTimeQuestionHint);
    }

    @Test
    void buildSchemaContextIncludesCurrentDateAndLatestDataTimeFromExemplar() {
        ExecuteContext ctx = buildExecuteContext(401L, 40, "去年营收最高的是哪个公司",
                "SELECT `公司名称` FROM `企业数据集` WHERE `财年` >= '2024' AND `财年` <= '2024'",
                List.of(buildColumn("公司名称", "company_name", null, "CATEGORY")),
                List.of(Map.of("company_name", "英伟达")),
                false);
        com.tencent.supersonic.common.pojo.Text2SQLExemplar exemplar =
                com.tencent.supersonic.common.pojo.Text2SQLExemplar.builder()
                        .sideInfo("CurrentDate=[2026-12-06],LatestDataTime=[2024]")
                        .build();
        ctx.getParseInfo().getProperties()
                .put(com.tencent.supersonic.common.pojo.Text2SQLExemplar.PROPERTY_KEY, exemplar);

        String schemaContext = DataInterpretHelper.buildSchemaContext(ctx);
        assertTrue(schemaContext.contains("CurrentDate: 2026-12-06"));
        assertTrue(schemaContext.contains("LatestDataTime: 2024"));
    }

    @Test
    void detectsSemanticMetricExpansionHintForWrappedDerivedRatioMetric() {
        QueryColumn pvAvgCol = buildColumn("人均访问次数", "人均访问次数", "次", "NUMBER");
        pvAvgCol.setMetricBizName("pv_avg");
        pvAvgCol.setComment("每个用户平均访问的次数");
        QueryColumn stayCol = buildColumn("总停留时长", "总停留时长", "小时", "NUMBER");
        stayCol.setMetricBizName("stay_hours");

        ExecuteContext ctx = buildExecuteContext(402L, 41,
                "最近14天 sales 部门的人均访问次数和总停留时长",
                "SELECT SUM(`人均访问次数`) AS `人均访问次数`, SUM(`停留时长`) AS `总停留时长` "
                        + "FROM `超音数数据集` WHERE `部门` = 'sales' AND `数据日期` >= '2026-11-23'",
                List.of(pvAvgCol, stayCol),
                List.of(Map.of("人均访问次数", 35, "总停留时长", 52.82)),
                false);
        ctx.getParseInfo().getSqlInfo().setQuerySQL(
                "WITH s2_fact_1 AS (SELECT count(1) / count(DISTINCT user_name) AS _m_1 FROM s2_base_1) "
                        + "SELECT s2_fact_1._m_1 AS `人均访问次数` FROM s2_fact_1");

        String hints = DataInterpretHelper.buildRuleHints(ctx, 20);
        assertTrue(hints.contains("人均访问次数"));
        assertTrue(hints.contains("canonical semantic formula"));
        assertTrue(hints.contains("Do NOT emit a WARNING"));
    }

    @Test
    void syncMismatchAdoptedAfterSecondaryPassClearsAggregateAndSkipsProtection() throws Exception {
        ChatLanguageModel interpretModel = mock(ChatLanguageModel.class);
        when(interpretModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "STATUS: MISMATCH\nRELEVANCE: LOW\n"
                                + "WARNING: 缺少2025年时间过滤条件\nSUMMARY:\n返回了全历史数据。")))
                .thenReturn(Response.from(AiMessage.from(
                        "STATUS: PASS\nRELEVANCE: HIGH\nWARNING: NONE\nSUMMARY:\n2025年销售额为800元。")));

        ChatLanguageModel correctionModel = mock(ChatLanguageModel.class);
        when(correctionModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "SELECT SUM(sales) FROM sales WHERE year = 2025")));

        SemanticLayerService semanticLayer = mock(SemanticLayerService.class);
        SemanticQueryResp retriedResp = new SemanticQueryResp();
        retriedResp.setSql("SELECT SUM(amt) FROM dw_sales WHERE yr = 2025");
        retriedResp.setColumns(Collections.singletonList(buildColumn("销售额", "sales", "元", "NUMBER")));
        retriedResp.setResultList(Collections.singletonList(Collections.singletonMap("sales", 800)));
        when(semanticLayer.queryByReq(any(QuerySqlReq.class), any(User.class)))
                .thenReturn(retriedResp);

        MemoryService memoryService = mock(MemoryService.class);
        ChatContextService chatContextService = mock(ChatContextService.class);
        when(chatContextService.getOrCreateContext(10)).thenReturn(new ChatContext());

        ExecutionFeedbackCorrectorTest.StubExecuteCorrectionConfig config =
                new ExecutionFeedbackCorrectorTest.StubExecuteCorrectionConfig(
                        ExecuteCorrectionConfig.MODE_ON, 1, "EXECUTION_ERROR,EMPTY_RESULT", true);
        ExecutionFeedbackCorrector corrector =
                new ExecutionFeedbackCorrectorTest.TestableExecutionFeedbackCorrector(
                        config, correctionModel, semanticLayer, null,
                        chatContextService, memoryService);

        TestableDataInterpretProcessor processor = new TestableDataInterpretProcessor(
                interpretModel, null, memoryService, chatContextService, null, corrector);

        ExecuteContext ctx = buildExecuteContext(501L, 10, "2025年销售额是多少？",
                "SELECT SUM(sales) FROM sales",
                Collections.singletonList(buildColumn("销售额", "sales", "元", "NUMBER")),
                Collections.singletonList(Collections.singletonMap("sales", 99999)), false);
        ctx.getParseInfo().getDataSet().setName("sales");
        ctx.getResponse().setAggregateInfo(new AggregateInfo());

        processor.process(ctx);

        assertEquals(DataInterpretHelper.STATUS_PASS, ctx.getResponse().getInterpretStatus());
        assertEquals("2025年销售额为800元。", ctx.getResponse().getTextSummary());
        assertNull(ctx.getResponse().getAggregateInfo());
        assertEquals(800, ctx.getResponse().getQueryResults().get(0).get("sales"));
        assertTrue(processor.unitCompletionReapplied);
        // MISMATCH protection must NOT disable memory when healed
        verify(memoryService, never()).updateMemory(
                org.mockito.ArgumentMatchers.argThat(req -> req.getStatus() == MemoryStatus.DISABLED),
                any(User.class));
    }

    @Test
    void syncMismatchRejectedWhenSecondaryVerifyStillMismatchRunsProtection() throws Exception {
        ChatLanguageModel interpretModel = mock(ChatLanguageModel.class);
        when(interpretModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "STATUS: MISMATCH\nRELEVANCE: LOW\n"
                                + "WARNING: 缺少时间过滤\nSUMMARY:\n原结果不匹配。")))
                .thenReturn(Response.from(AiMessage.from(
                        "STATUS: MISMATCH\nRELEVANCE: PARTIAL\n"
                                + "WARNING: 依然缺少维度\nSUMMARY:\n新结果仍不匹配。")));

        ChatLanguageModel correctionModel = mock(ChatLanguageModel.class);
        when(correctionModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "SELECT SUM(sales) FROM sales WHERE year = 2025")));

        SemanticLayerService semanticLayer = mock(SemanticLayerService.class);
        SemanticQueryResp retriedResp = new SemanticQueryResp();
        retriedResp.setSql("SELECT SUM(amt) FROM dw_sales WHERE yr = 2025");
        retriedResp.setColumns(Collections.singletonList(buildColumn("销售额", "sales", "元", "NUMBER")));
        retriedResp.setResultList(Collections.singletonList(Collections.singletonMap("sales", 800)));
        when(semanticLayer.queryByReq(any(QuerySqlReq.class), any(User.class)))
                .thenReturn(retriedResp);

        MemoryService memoryService = mock(MemoryService.class);
        ChatMemory mem = ChatMemory.builder().id(88L).queryId(502L).build();
        when(memoryService.getMemories(any())).thenReturn(Collections.singletonList(mem));

        ExecutionFeedbackCorrectorTest.StubExecuteCorrectionConfig config =
                new ExecutionFeedbackCorrectorTest.StubExecuteCorrectionConfig(
                        ExecuteCorrectionConfig.MODE_ON, 1, "EXECUTION_ERROR,EMPTY_RESULT", true);
        ExecutionFeedbackCorrector corrector =
                new ExecutionFeedbackCorrectorTest.TestableExecutionFeedbackCorrector(
                        config, correctionModel, semanticLayer, null, null, memoryService);

        TestableDataInterpretProcessor processor = new TestableDataInterpretProcessor(
                interpretModel, null, memoryService, null, null, corrector);

        ExecuteContext ctx = buildExecuteContext(502L, 10, "2025年各部门销售额",
                "SELECT SUM(sales) FROM sales",
                Collections.singletonList(buildColumn("销售额", "sales", "元", "NUMBER")),
                Collections.singletonList(Collections.singletonMap("sales", 99999)), false);
        ctx.getParseInfo().getDataSet().setName("sales");

        processor.process(ctx);

        // Kept original result and ran MISMATCH protection
        assertEquals(DataInterpretHelper.STATUS_MISMATCH, ctx.getResponse().getInterpretStatus());
        assertEquals(99999, ctx.getResponse().getQueryResults().get(0).get("sales"));
        assertFalse(processor.unitCompletionReapplied);
        ArgumentCaptor<ChatMemoryUpdateReq> cap = ArgumentCaptor.forClass(ChatMemoryUpdateReq.class);
        verify(memoryService).updateMemory(cap.capture(), any(User.class));
        assertEquals(MemoryStatus.DISABLED, cap.getValue().getStatus());
        assertEquals(MemoryReviewResult.NEGATIVE, cap.getValue().getLlmReviewRet());
    }

    private static ExecuteContext buildExecuteContext(Long queryId, Integer chatId,
            String queryText, String sql, List<QueryColumn> columns,
            List<Map<String, Object>> rows, boolean streaming) {
        ChatExecuteReq req = new ChatExecuteReq();
        req.setQueryId(queryId);
        req.setChatId(chatId);
        req.setParseId(1);
        req.setQueryText(queryText);
        req.setStreamingResult(streaming);
        req.setUser(User.getDefaultUser());

        Agent agent = new Agent();
        agent.setChatAppConfig(Collections.singletonMap(
                DataInterpretProcessor.APP_KEY,
                ChatApp.builder().enable(true).build()));

        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setQueryMode("LLM_S2SQL");
        SchemaElement ds = new SchemaElement();
        ds.setName("销售数据集");
        parseInfo.setDataSet(ds);
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setCorrectedS2SQL(sql);
        parseInfo.setSqlInfo(sqlInfo);

        QueryResult result = new QueryResult();
        result.setQueryId(queryId);
        result.setQueryMode("LLM_S2SQL");
        result.setQueryState(QueryState.SUCCESS);
        result.setQueryColumns(columns);
        result.setQueryResults(rows);
        result.setTextResult(ResultFormatter.transform2TextNew(columns, rows));

        ExecuteContext ctx = new ExecuteContext(req);
        ctx.setAgent(agent);
        ctx.setParseInfo(parseInfo);
        ctx.setResponse(result);
        return ctx;
    }

    private static QueryColumn buildColumn(String name, String bizName, String unit,
            String showType) {
        QueryColumn col = new QueryColumn(name, "METRIC", bizName);
        col.setUnit(unit);
        col.setShowType(showType);
        return col;
    }

    private static class TestableDataInterpretProcessor extends DataInterpretProcessor {
        private final ChatLanguageModel chatModel;
        private final StreamingChatLanguageModel streamingModel;
        private final MemoryService memoryService;
        private final ChatContextService chatContextService;
        private final ChatQueryRepository chatQueryRepository;
        private final ExecutionFeedbackCorrector executionFeedbackCorrector;
        boolean unitCompletionReapplied = false;

        TestableDataInterpretProcessor(ChatLanguageModel chatModel,
                StreamingChatLanguageModel streamingModel,
                MemoryService memoryService,
                ChatContextService chatContextService,
                ChatQueryRepository chatQueryRepository) {
            this(chatModel, streamingModel, memoryService, chatContextService,
                    chatQueryRepository, null);
        }

        TestableDataInterpretProcessor(ChatLanguageModel chatModel,
                StreamingChatLanguageModel streamingModel,
                MemoryService memoryService,
                ChatContextService chatContextService,
                ChatQueryRepository chatQueryRepository,
                ExecutionFeedbackCorrector executionFeedbackCorrector) {
            this.chatModel = chatModel;
            this.streamingModel = streamingModel;
            this.memoryService = memoryService;
            this.chatContextService = chatContextService;
            this.chatQueryRepository = chatQueryRepository;
            this.executionFeedbackCorrector = executionFeedbackCorrector;
        }

        @Override
        protected ChatLanguageModel resolveChatLanguageModel(ChatApp chatApp) {
            return chatModel;
        }

        @Override
        protected StreamingChatLanguageModel resolveStreamingChatLanguageModel(ChatApp chatApp) {
            return streamingModel;
        }

        @Override
        protected MemoryService resolveMemoryService() {
            return memoryService;
        }

        @Override
        protected ChatContextService resolveChatContextService() {
            return chatContextService;
        }

        @Override
        protected ChatQueryRepository resolveChatQueryRepository() {
            return chatQueryRepository;
        }

        @Override
        protected ExecutionFeedbackCorrector resolveExecutionFeedbackCorrector() {
            return executionFeedbackCorrector;
        }

        @Override
        protected void reapplyUnitCompletion(QueryResult queryResult, Agent agent) {
            unitCompletionReapplied = true;
        }
    }
}
