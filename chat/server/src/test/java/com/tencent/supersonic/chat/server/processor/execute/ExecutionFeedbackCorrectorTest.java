package com.tencent.supersonic.chat.server.processor.execute;

import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryFilter;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryUpdateReq;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.config.ExecuteCorrectionConfig;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.ChatContextService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.chat.server.util.ResultFormatter;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.Parameter;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.User;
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
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

class ExecutionFeedbackCorrectorTest {

    @Test
    void threeStateModeMatrixControlsBothP0AndP1Precisely() {
        Agent followGlobal = buildAgentWithSwitch(null);
        Agent forceOn = buildAgentWithSwitch(true);
        Agent forceOff = buildAgentWithSwitch(false);

        // 1. MODE_OFF: global kill switch overrides ALL agents (even forceOn)
        StubExecuteCorrectionConfig offCfg = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_OFF, 1, "EXECUTION_ERROR,EMPTY_RESULT", true);
        assertFalse(offCfg.isEffectiveEnabled(followGlobal));
        assertFalse(offCfg.isEffectiveEnabled(forceOn));
        assertFalse(offCfg.isEffectiveEnabled(forceOff));
        assertFalse(offCfg.isEffectiveMismatchEnabled(forceOn));

        // 2. MODE_AGENT_OPT_IN: canary mode, ONLY agent=true is enabled
        StubExecuteCorrectionConfig optInCfg = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_AGENT_OPT_IN, 1, "EXECUTION_ERROR,EMPTY_RESULT", true);
        assertFalse(optInCfg.isEffectiveEnabled(followGlobal));
        assertTrue(optInCfg.isEffectiveEnabled(forceOn));
        assertFalse(optInCfg.isEffectiveEnabled(forceOff));
        assertFalse(optInCfg.isEffectiveMismatchEnabled(followGlobal));
        assertTrue(optInCfg.isEffectiveMismatchEnabled(forceOn));
        assertFalse(optInCfg.isEffectiveMismatchEnabled(forceOff));

        // 3. MODE_ON: global rollout, enabled for null/true, excluded for false
        StubExecuteCorrectionConfig onCfg = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EXECUTION_ERROR,EMPTY_RESULT", true);
        assertTrue(onCfg.isEffectiveEnabled(followGlobal));
        assertTrue(onCfg.isEffectiveEnabled(forceOn));
        assertFalse(onCfg.isEffectiveEnabled(forceOff));
        assertTrue(onCfg.isEffectiveMismatchEnabled(followGlobal));
        assertTrue(onCfg.isEffectiveMismatchEnabled(forceOn));
        assertFalse(onCfg.isEffectiveMismatchEnabled(forceOff));

        // 4. P1 mismatch switch off disables only P1 while keeping P0 active
        StubExecuteCorrectionConfig p0OnlyCfg = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_AGENT_OPT_IN, 1, "EXECUTION_ERROR,EMPTY_RESULT", false);
        assertTrue(p0OnlyCfg.isEffectiveEnabled(forceOn));
        assertFalse(p0OnlyCfg.isEffectiveMismatchEnabled(forceOn));
    }

    @Test
    void globalKillSwitchOffBypassesEvenWhenAgentExplicitlyEnabled() throws Exception {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        SemanticLayerService mockSemantic = mock(SemanticLayerService.class);
        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_OFF, 1, "EXECUTION_ERROR,EMPTY_RESULT", true);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, mockModel, mockSemantic, buildSalesSchema(), null, null);

        ExecuteContext ctx = buildContext(1L, 10, "2025年华东区销售额",
                "SELECT SUM(sales) FROM sales WHERE region = '华东'",
                "SELECT SUM(s) FROM t_1 WHERE r = '华东'",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, true);

        ExecutionFeedbackCorrector.CorrectionResult result = corrector.tryHealPreInterpret(ctx);
        assertFalse(result.isTriggered());
        assertFalse(result.isAdopted());
        assertEquals("SWITCH_DISABLED", result.getRejectReason());
        verify(mockModel, never()).generate(any(ChatMessage[].class));
        verify(mockSemantic, never()).queryByReq(any(), any());
    }

    @Test
    void agentOptInCanaryModeHealsOnlyOptedInAgentAndSkipsFollowGlobalAgents() throws Exception {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "SELECT SUM(sales) FROM sales WHERE region = '华东区'")));

        SemanticLayerService mockSemantic = mock(SemanticLayerService.class);
        SemanticQueryResp healedResp = new SemanticQueryResp();
        healedResp.setSql("SELECT SUM(amt) FROM dw_sales WHERE area = '华东区'");
        healedResp.setColumns(Collections.singletonList(buildMetricCol("销售额", "sales")));
        healedResp.setResultList(Collections.singletonList(Collections.singletonMap("sales", 666)));
        when(mockSemantic.queryByReq(any(QuerySqlReq.class), any(User.class)))
                .thenReturn(healedResp);

        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_AGENT_OPT_IN, 1, "EMPTY_RESULT", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, mockModel, mockSemantic, buildSalesSchema(), null, null);

        // Agent with null (FOLLOW_GLOBAL) must be skipped under AGENT_OPT_IN
        ExecuteContext nonCanaryCtx = buildContext(21L, 10, "华东销售额",
                "SELECT SUM(sales) FROM sales WHERE region = '华东'",
                "SELECT SUM(amt) FROM dw_sales WHERE area = '华东'",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, null);
        assertEquals("SWITCH_DISABLED",
                corrector.tryHealPreInterpret(nonCanaryCtx).getRejectReason());
        verify(mockModel, never()).generate(any(ChatMessage[].class));

        // Agent with explicit true (ENABLED) heals under AGENT_OPT_IN
        ExecuteContext canaryCtx = buildContext(22L, 10, "华东销售额",
                "SELECT SUM(sales) FROM sales WHERE region = '华东'",
                "SELECT SUM(amt) FROM dw_sales WHERE area = '华东'",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, true);
        ExecutionFeedbackCorrector.CorrectionResult canaryRes =
                corrector.tryHealPreInterpret(canaryCtx);
        assertTrue(canaryRes.isAdopted());
        assertEquals(666, canaryCtx.getResponse().getQueryResults().get(0).get("sales"));
    }

    @Test
    void agentLevelSwitchFalseDisablesCorrectionEvenWhenGlobalModeOn() throws Exception {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        SemanticLayerService mockSemantic = mock(SemanticLayerService.class);
        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EXECUTION_ERROR,EMPTY_RESULT", true);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, mockModel, mockSemantic, buildSalesSchema(), null, null);

        ExecuteContext ctx = buildContext(2L, 10, "2025年华东区销售额",
                "SELECT SUM(sales) FROM sales WHERE region = '华东'",
                "SELECT SUM(s) FROM t_1 WHERE r = '华东'",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, false);

        ExecutionFeedbackCorrector.CorrectionResult result = corrector.tryHealPreInterpret(ctx);
        assertFalse(result.isTriggered());
        assertEquals("SWITCH_DISABLED", result.getRejectReason());
        verify(mockModel, never()).generate(any(ChatMessage[].class));
        verify(mockSemantic, never()).queryByReq(any(), any());
    }

    @Test
    void executionErrorHealsWithIsolatedSqlInfoAndSyncsAllStateIncludingChatMemory()
            throws Exception {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "```sql\nSELECT SUM(sales) FROM sales WHERE region = '华东区'\n```")));

        SemanticLayerService mockSemantic = mock(SemanticLayerService.class);
        SemanticQueryResp healedResp = new SemanticQueryResp();
        healedResp.setSql("SELECT SUM(amt) FROM dw_sales WHERE area = '华东区'");
        healedResp.setColumns(Collections.singletonList(buildMetricCol("销售额", "sales")));
        healedResp.setResultList(Collections.singletonList(Collections.singletonMap("sales", 12800)));
        when(mockSemantic.queryByReq(any(QuerySqlReq.class), any(User.class)))
                .thenReturn(healedResp);

        ChatContextService mockChatCtxService = mock(ChatContextService.class);
        ChatContext existingCtx = new ChatContext();
        when(mockChatCtxService.getOrCreateContext(10)).thenReturn(existingCtx);

        MemoryService mockMemoryService = mock(MemoryService.class);
        ChatMemory pendingMemory = ChatMemory.builder()
                .id(99L).queryId(3L).s2sql("SELECT SUM(sales) FROM sales WHERE bad_col = 1").build();
        when(mockMemoryService.getMemories(any(ChatMemoryFilter.class)))
                .thenReturn(Collections.singletonList(pendingMemory));

        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EXECUTION_ERROR,EMPTY_RESULT", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, mockModel, mockSemantic, buildSalesSchema(),
                mockChatCtxService, mockMemoryService);

        // Matches real JdbcExecutor/SqlExecutor behavior: QueryState.SUCCESS with non-blank errorMsg
        ExecuteContext ctx = buildContext(3L, 10, "华东区销售额",
                "SELECT SUM(sales) FROM sales WHERE region = '华东'",
                "SELECT SUM(amt) FROM dw_sales WHERE bad_col = '华东'",
                Collections.emptyList(), Collections.emptyList(),
                QueryState.SUCCESS, "Unknown column 'bad_col'", null);

        ExecutionFeedbackCorrector.CorrectionResult result = corrector.tryHealPreInterpret(ctx);

        assertTrue(result.isTriggered());
        assertTrue(result.isAdopted());
        assertEquals(ExecutionFeedbackCorrector.TRIGGER_EXECUTION_ERROR, result.getTriggerType());

        // Verify isolated re-execution cleared querySQL so S2SemanticLayerService re-translates
        ArgumentCaptor<QuerySqlReq> reqCaptor = ArgumentCaptor.forClass(QuerySqlReq.class);
        verify(mockSemantic).queryByReq(reqCaptor.capture(), any(User.class));
        QuerySqlReq capturedReq = reqCaptor.getValue();
        assertEquals("SELECT SUM(sales) FROM sales WHERE region = '华东区'", capturedReq.getSql());
        assertNotNull(capturedReq.getSqlInfo());
        assertNull(capturedReq.getSqlInfo().getQuerySQL());
        assertNull(capturedReq.getSqlInfo().getTranslatedQuerySQL());
        assertNull(capturedReq.getSqlInfo().getCorrectedQuerySQL());

        // Verify QueryResult & SqlInfo & Exemplar updated
        assertEquals(QueryState.SUCCESS, ctx.getResponse().getQueryState());
        assertNull(ctx.getResponse().getErrorMsg());
        assertEquals(1, ctx.getResponse().getQueryResults().size());
        assertEquals("SELECT SUM(amt) FROM dw_sales WHERE area = '华东区'",
                ctx.getResponse().getQuerySql());
        assertTrue(ctx.getResponse().getTextResult().contains("12800"));
        assertEquals("SELECT SUM(sales) FROM sales WHERE region = '华东区'",
                ctx.getParseInfo().getSqlInfo().getCorrectedS2SQL());
        assertEquals("SELECT SUM(amt) FROM dw_sales WHERE area = '华东区'",
                ctx.getParseInfo().getSqlInfo().getQuerySQL());
        Text2SQLExemplar syncedExemplar = (Text2SQLExemplar) ctx.getParseInfo()
                .getProperties().get(Text2SQLExemplar.PROPERTY_KEY);
        assertEquals("SELECT SUM(sales) FROM sales WHERE region = '华东区'",
                syncedExemplar.getSql());

        // Verify ChatContext and ChatMemory updated
        verify(mockChatCtxService).updateContext(existingCtx);
        assertEquals(ctx.getParseInfo(), existingCtx.getParseInfo());
        ArgumentCaptor<ChatMemoryUpdateReq> memCaptor =
                ArgumentCaptor.forClass(ChatMemoryUpdateReq.class);
        verify(mockMemoryService).updateMemory(memCaptor.capture(), any(User.class));
        assertEquals(99L, memCaptor.getValue().getId());
        assertEquals("SELECT SUM(sales) FROM sales WHERE region = '华东区'",
                memCaptor.getValue().getS2sql());
    }

    @Test
    void rejectedEmptyRetryDoesNotMutateOriginalParseInfoOrSqlInfo() throws Exception {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "SELECT SUM(sales) FROM sales WHERE region = '华南'")));

        SemanticLayerService mockSemantic = mock(SemanticLayerService.class);
        SemanticQueryResp stillEmpty = new SemanticQueryResp();
        stillEmpty.setColumns(Collections.singletonList(buildMetricCol("销售额", "sales")));
        stillEmpty.setResultList(Collections.emptyList());
        when(mockSemantic.queryByReq(any(QuerySqlReq.class), any(User.class)))
                .thenReturn(stillEmpty);

        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EMPTY_RESULT", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, mockModel, mockSemantic, buildSalesSchema(), null, null);

        String originalS2 = "SELECT SUM(sales) FROM sales WHERE region = '华东'";
        String originalPhysical = "SELECT SUM(amt) FROM dw_sales WHERE area = '华东'";
        ExecuteContext ctx = buildContext(4L, 10, "华东销售额", originalS2, originalPhysical,
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, null);

        ExecutionFeedbackCorrector.CorrectionResult result = corrector.tryHealPreInterpret(ctx);

        assertTrue(result.isTriggered());
        assertFalse(result.isAdopted());
        assertEquals("RETRIED_EMPTY_RESULT", result.getRejectReason());
        // Original SqlInfo remains completely intact
        assertEquals(originalS2, ctx.getParseInfo().getSqlInfo().getCorrectedS2SQL());
        assertEquals(originalPhysical, ctx.getParseInfo().getSqlInfo().getQuerySQL());
    }

    @Test
    void missingTimeFilterAndAllNullMetricsTriggersWorkConservatively() throws Exception {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from(
                        "SELECT SUM(sales) FROM sales WHERE year = 2025")));

        SemanticLayerService mockSemantic = mock(SemanticLayerService.class);
        SemanticQueryResp healedResp = new SemanticQueryResp();
        healedResp.setSql("SELECT SUM(amt) FROM dw_sales WHERE yr = 2025");
        healedResp.setColumns(Collections.singletonList(buildMetricCol("销售额", "sales")));
        healedResp.setResultList(Collections.singletonList(Collections.singletonMap("sales", 500)));
        when(mockSemantic.queryByReq(any(QuerySqlReq.class), any(User.class)))
                .thenReturn(healedResp);

        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "ALL_NULL_METRICS,MISSING_TIME_FILTER", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, mockModel, mockSemantic, buildSalesSchema(), null, null);

        // 1. MISSING_TIME_FILTER trigger
        ExecuteContext missingTimeCtx = buildContext(5L, 10, "2025年销售额是多少？",
                "SELECT SUM(sales) FROM sales",
                "SELECT SUM(amt) FROM dw_sales",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.singletonList(Collections.singletonMap("sales", 99999)),
                QueryState.SUCCESS, null, null);
        ExecutionFeedbackCorrector.CorrectionResult timeRes =
                corrector.tryHealPreInterpret(missingTimeCtx);
        assertTrue(timeRes.isAdopted());
        assertEquals(ExecutionFeedbackCorrector.TRIGGER_MISSING_TIME_FILTER,
                timeRes.getTriggerType());

        // 2. ALL_NULL_METRICS trigger
        Map<String, Object> nullRow = new HashMap<>();
        nullRow.put("sales", null);
        ExecuteContext allNullCtx = buildContext(6L, 10, "2025年销售额",
                "SELECT SUM(sales) FROM sales WHERE year = 2024",
                "SELECT SUM(amt) FROM dw_sales WHERE yr = 2024",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.singletonList(nullRow),
                QueryState.SUCCESS, null, null);
        ExecutionFeedbackCorrector.CorrectionResult nullRes =
                corrector.tryHealPreInterpret(allNullCtx);
        assertTrue(nullRes.isAdopted());
        assertEquals(ExecutionFeedbackCorrector.TRIGGER_ALL_NULL_METRICS, nullRes.getTriggerType());
    }

    @Test
    void guardrailsBlockUnsafeSqlAndAllowLimitOrGroupByFixes() {
        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EMPTY_RESULT", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, null, null, buildSalesSchema(), null, null);

        SemanticParseInfo parseInfo = buildParseInfo("SELECT region, SUM(sales) FROM sales GROUP BY region",
                "SELECT area, SUM(amt) FROM dw_sales GROUP BY area");
        DataSetSchema schema = buildSalesSchema();
        String original = "SELECT region, SUM(sales) FROM sales GROUP BY region";

        // 1. Non-SELECT statement rejected
        assertEquals("INVALID_OR_NON_SELECT_SQL",
                corrector.validateGuardrails("DELETE FROM sales WHERE region = '华东'",
                        original, parseInfo, schema));

        // 2. Equivalent SQL rejected
        assertEquals("EQUIVALENT_SQL",
                corrector.validateGuardrails("select  region, sum(sales)  from sales group by region;",
                        original, parseInfo, schema));

        // 3. Changing LIMIT / ORDER BY DESC is NOT falsely treated as equivalent
        assertNull(corrector.validateGuardrails(
                "SELECT region, SUM(sales) FROM sales GROUP BY region ORDER BY SUM(sales) DESC LIMIT 5",
                original, parseInfo, schema));

        // 4. Hallucinated table rejected
        String tableReject = corrector.validateGuardrails(
                "SELECT region, SUM(sales) FROM other_table GROUP BY region",
                original, parseInfo, schema);
        assertNotNull(tableReject);
        assertTrue(tableReject.startsWith("INVALID_TABLE:"));

        // 5. Hallucinated column rejected
        String colReject = corrector.validateGuardrails(
                "SELECT fake_col, SUM(sales) FROM sales GROUP BY fake_col",
                original, parseInfo, schema);
        assertNotNull(colReject);
        assertTrue(colReject.startsWith("INVALID_COLUMNS:"));

        // 6. Aggregate in WHERE rejected
        String semReject = corrector.validateGuardrails(
                "SELECT region, SUM(sales) FROM sales WHERE SUM(sales) > 100 GROUP BY region",
                original, parseInfo, schema);
        assertNotNull(semReject);
        assertTrue(semReject.startsWith("SEMANTIC_VIOLATIONS:"));
    }

    @Test
    void skipsFutureTimeEmptyAndAllNullQueriesWithZeroLlmCalls() throws Exception {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        SemanticLayerService mockSemantic = mock(SemanticLayerService.class);
        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EMPTY_RESULT,ALL_NULL_METRICS", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, mockModel, mockSemantic, buildSalesSchema(), null, null);

        // 1. Future year 2099 empty result -> skipped immediately
        ExecuteContext futureEmptyCtx = buildContext(31L, 10, "2099年华东销售额",
                "SELECT DISTINCT region FROM sales WHERE year >= '2099-01-01' AND year <= '2099-12-31'",
                "SELECT DISTINCT area FROM dw_sales WHERE dt >= '2099-01-01' AND dt <= '2099-12-31'",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, true);
        ExecutionFeedbackCorrector.CorrectionResult emptyRes =
                corrector.tryHealPreInterpret(futureEmptyCtx);
        assertFalse(emptyRes.isTriggered());
        assertFalse(emptyRes.isAdopted());

        // 2. Future year 2099 all-NULL metric -> skipped immediately
        Map<String, Object> nullRow = new HashMap<>();
        nullRow.put("sales", null);
        ExecuteContext futureNullCtx = buildContext(32L, 10, "2099年华东销售额",
                "SELECT SUM(sales) FROM sales WHERE year = 2099",
                "SELECT SUM(amt) FROM dw_sales WHERE yr = 2099",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.singletonList(nullRow), QueryState.SUCCESS, null, true);
        ExecutionFeedbackCorrector.CorrectionResult nullRes =
                corrector.tryHealPreInterpret(futureNullCtx);
        assertFalse(nullRes.isTriggered());
        assertFalse(nullRes.isAdopted());

        verify(mockModel, never()).generate(any(ChatMessage[].class));
        verify(mockSemantic, never()).queryByReq(any(), any());
    }

    @Test
    void intentPreservationGuardrailsBlockAlteredYearDroppedWhereAndDateFunctionRewrite() {
        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EMPTY_RESULT,ALL_NULL_METRICS", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, null, null, buildSalesSchema(), null, null);

        DataSetSchema schema = buildSalesSchema();
        String original2099 = "SELECT DISTINCT region FROM sales WHERE year >= '2099-01-01' "
                + "AND year <= '2099-12-31'";
        SemanticParseInfo parseInfo = buildParseInfo(original2099, original2099);

        // 1. Altering explicit year 2099 -> 2026 blocked
        assertEquals("ALTERED_EXPLICIT_YEAR:[2099]",
                corrector.validateGuardrails(
                        "SELECT DISTINCT region FROM sales WHERE year >= '2026-01-01' "
                                + "AND year <= '2026-12-09'",
                        original2099, parseInfo, schema, "2099年访问过的区域有哪些？",
                        ExecutionFeedbackCorrector.TRIGGER_EMPTY_RESULT));

        // 2. Dropping WHERE clause completely blocked on EMPTY_RESULT
        String originalRegion = "SELECT SUM(sales) FROM sales WHERE region = '火星分部'";
        assertEquals("DROPPED_WHERE_CLAUSE",
                corrector.validateGuardrails(
                        "SELECT SUM(sales) FROM sales",
                        originalRegion, buildParseInfo(originalRegion, originalRegion), schema,
                        "查询火星分部的销售额", ExecutionFeedbackCorrector.TRIGGER_EMPTY_RESULT));

        // 3. Rewriting range comparison into YEAR(...) blocked on ALL_NULL_METRICS
        String original2026 = "SELECT SUM(sales) FROM sales WHERE region = '火星分部' "
                + "AND year >= '2026-01-01' AND year <= '2026-12-31'";
        assertEquals("DATE_FUNCTION_REWRITE",
                corrector.validateGuardrails(
                        "SELECT SUM(sales) FROM sales WHERE region = '火星分部' AND YEAR(year) = 2026",
                        original2026, buildParseInfo(original2026, original2026), schema,
                        "查询火星分部2026年的销售额", ExecutionFeedbackCorrector.TRIGGER_ALL_NULL_METRICS));

        // 4. Legitimate date/value format fix preserving year 2026 & WHERE passes guardrails
        assertNull(corrector.validateGuardrails(
                "SELECT SUM(sales) FROM sales WHERE region = '华东区' "
                        + "AND year >= '20260101' AND year <= '20261231'",
                original2026, buildParseInfo(original2026, original2026), schema,
                "查询华东2026年的销售额", ExecutionFeedbackCorrector.TRIGGER_EMPTY_RESULT));
    }

    @Test
    void skipsDecompositionChildNonPrimaryParseIdAndMaxRoundsReached() {
        StubExecuteCorrectionConfig config = new StubExecuteCorrectionConfig(
                ExecuteCorrectionConfig.MODE_ON, 1, "EMPTY_RESULT", false);
        TestableExecutionFeedbackCorrector corrector = new TestableExecutionFeedbackCorrector(
                config, null, null, buildSalesSchema(), null, null);

        ExecuteContext childCtx = buildContext(7L, 10, "华东销售额",
                "SELECT SUM(sales) FROM sales", "SELECT SUM(amt) FROM dw_sales",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, null);
        childCtx.getRequest().setDecompositionChild(true);
        assertEquals("DECOMPOSITION_CHILD", corrector.tryHealPreInterpret(childCtx).getRejectReason());

        ExecuteContext secondaryParseCtx = buildContext(8L, 10, "华东销售额",
                "SELECT SUM(sales) FROM sales", "SELECT SUM(amt) FROM dw_sales",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, null);
        secondaryParseCtx.getRequest().setParseId(2);
        assertEquals("NON_PRIMARY_PARSE_ID",
                corrector.tryHealPreInterpret(secondaryParseCtx).getRejectReason());

        ExecuteContext maxedCtx = buildContext(9L, 10, "华东销售额",
                "SELECT SUM(sales) FROM sales", "SELECT SUM(amt) FROM dw_sales",
                Collections.singletonList(buildMetricCol("销售额", "sales")),
                Collections.emptyList(), QueryState.SUCCESS, null, null);
        maxedCtx.setResultCorrectionRounds(1);
        assertEquals("MAX_ROUNDS_REACHED", corrector.tryHealPreInterpret(maxedCtx).getRejectReason());
    }

    private static ExecuteContext buildContext(Long queryId, Integer chatId, String queryText,
            String s2sql, String physicalSql, List<QueryColumn> columns,
            List<Map<String, Object>> rows, QueryState state, String errorMsg,
            Boolean agentResultCorrectionEnabled) {
        ChatExecuteReq req = new ChatExecuteReq();
        req.setQueryId(queryId);
        req.setChatId(chatId);
        req.setParseId(1);
        req.setQueryText(queryText);
        req.setUser(User.getDefaultUser());

        Agent agent = new Agent();
        agent.setChatAppConfig(Collections.singletonMap(
                DataInterpretProcessor.APP_KEY,
                ChatApp.builder()
                        .enable(true)
                        .resultCorrectionEnabled(agentResultCorrectionEnabled)
                        .build()));

        SemanticParseInfo parseInfo = buildParseInfo(s2sql, physicalSql);
        Text2SQLExemplar exemplar = Text2SQLExemplar.builder()
                .question(queryText)
                .sql(s2sql)
                .dbSchema("Table=[sales], Metrics=[<sales>], Dimensions=[<region>,<year>]")
                .build();
        parseInfo.getProperties().put(Text2SQLExemplar.PROPERTY_KEY, exemplar);

        QueryResult result = new QueryResult();
        result.setQueryId(queryId);
        result.setQueryMode("LLM_S2SQL");
        result.setQueryState(state);
        result.setErrorMsg(errorMsg);
        result.setQueryColumns(columns);
        result.setQueryResults(rows);
        result.setQuerySql(physicalSql);
        result.setTextResult(ResultFormatter.transform2TextNew(columns, rows));

        ExecuteContext ctx = new ExecuteContext(req);
        ctx.setAgent(agent);
        ctx.setParseInfo(parseInfo);
        ctx.setResponse(result);
        return ctx;
    }

    private static SemanticParseInfo buildParseInfo(String s2sql, String physicalSql) {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setQueryMode("LLM_S2SQL");
        SchemaElement ds = new SchemaElement();
        ds.setId(1L);
        ds.setName("sales");
        ds.setBizName("sales");
        parseInfo.setDataSet(ds);
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setParsedS2SQL(s2sql);
        sqlInfo.setCorrectedS2SQL(s2sql);
        sqlInfo.setQuerySQL(physicalSql);
        sqlInfo.setTranslatedQuerySQL(physicalSql);
        parseInfo.setSqlInfo(sqlInfo);
        return parseInfo;
    }

    private static DataSetSchema buildSalesSchema() {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement ds = new SchemaElement();
        ds.setId(1L);
        ds.setName("sales");
        ds.setBizName("sales");
        schema.setDataSet(ds);

        SchemaElement salesMetric = new SchemaElement();
        salesMetric.setName("sales");
        salesMetric.setBizName("sales");
        Set<SchemaElement> metrics = new LinkedHashSet<>();
        metrics.add(salesMetric);
        schema.setMetrics(metrics);

        SchemaElement regionDim = new SchemaElement();
        regionDim.setName("region");
        regionDim.setBizName("region");
        SchemaElement yearDim = new SchemaElement();
        yearDim.setName("year");
        yearDim.setBizName("year");
        Set<SchemaElement> dims = new LinkedHashSet<>();
        dims.add(regionDim);
        dims.add(yearDim);
        schema.setDimensions(dims);
        return schema;
    }

    private static QueryColumn buildMetricCol(String name, String bizName) {
        QueryColumn col = new QueryColumn(name, "METRIC", bizName);
        col.setShowType("NUMBER");
        return col;
    }

    private static Agent buildAgentWithSwitch(Boolean resultCorrectionEnabled) {
        Agent agent = new Agent();
        agent.setChatAppConfig(Collections.singletonMap(
                DataInterpretProcessor.APP_KEY,
                ChatApp.builder()
                        .enable(true)
                        .resultCorrectionEnabled(resultCorrectionEnabled)
                        .build()));
        return agent;
    }

    static class StubExecuteCorrectionConfig extends ExecuteCorrectionConfig {
        private final String mode;
        private final int maxRounds;
        private final String triggers;
        private final boolean mismatchEnabled;

        StubExecuteCorrectionConfig(String mode, int maxRounds, String triggers,
                boolean mismatchEnabled) {
            this.mode = mode;
            this.maxRounds = maxRounds;
            this.triggers = triggers;
            this.mismatchEnabled = mismatchEnabled;
        }

        @Override
        public String getParameterValue(Parameter parameter) {
            if (EXECUTE_RESULT_CORRECTION_MODE.equals(parameter)) {
                return mode;
            }
            if (EXECUTE_RESULT_CORRECTION_MAX_ROUNDS.equals(parameter)) {
                return String.valueOf(maxRounds);
            }
            if (EXECUTE_RESULT_CORRECTION_TRIGGERS.equals(parameter)) {
                return triggers;
            }
            if (EXECUTE_RESULT_CORRECTION_MISMATCH_ENABLED.equals(parameter)) {
                return String.valueOf(mismatchEnabled);
            }
            return parameter.getDefaultValue();
        }
    }

    static class TestableExecutionFeedbackCorrector extends ExecutionFeedbackCorrector {
        private final ExecuteCorrectionConfig config;
        private final ChatLanguageModel model;
        private final SemanticLayerService semanticLayerService;
        private final DataSetSchema dataSetSchema;
        private final ChatContextService chatContextService;
        private final MemoryService memoryService;

        TestableExecutionFeedbackCorrector(ExecuteCorrectionConfig config,
                ChatLanguageModel model, SemanticLayerService semanticLayerService,
                DataSetSchema dataSetSchema, ChatContextService chatContextService,
                MemoryService memoryService) {
            this.config = config;
            this.model = model;
            this.semanticLayerService = semanticLayerService;
            this.dataSetSchema = dataSetSchema;
            this.chatContextService = chatContextService;
            this.memoryService = memoryService;
        }

        @Override
        protected ExecuteCorrectionConfig resolveConfig() {
            return config;
        }

        @Override
        protected ChatLanguageModel resolveCorrectionModel(Agent agent) {
            return model;
        }

        @Override
        protected SemanticLayerService resolveSemanticLayerService() {
            return semanticLayerService;
        }

        @Override
        protected DataSetSchema resolveDataSetSchema(Long dataSetId) {
            return dataSetSchema;
        }

        @Override
        protected ChatContextService resolveChatContextService() {
            return chatContextService;
        }

        @Override
        protected MemoryService resolveMemoryService() {
            return memoryService;
        }

        @Override
        protected boolean isRuleCorrectorEnabled() {
            return false;
        }
    }
}
