package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.calcite.SqlParseUtils;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.DimensionConstants;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.common.prompt.PromptOverrideContext;
import com.tencent.supersonic.common.prompt.PromptProperties;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptTraceContext;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.PipelineTraceContext;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.enums.DimensionType;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.service.AiServices;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.lang.reflect.Method;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LLMSqlCorrectorTest {

    @Test
    void registersWithDefaultEnableFalse() {
        new LLMSqlCorrector();
        Optional<ChatApp> app = ChatAppManager.getApp(LLMSqlCorrector.APP_KEY);
        assertTrue(app.isPresent());
        assertFalse(app.get().isEnable());
    }

    @Test
    void skipsSafelyWhenChatAppConfigIsNull() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatQueryContext ctx = new ChatQueryContext();
        SemanticParseInfo parseInfo = buildParseInfo("SELECT `营收` FROM `企业数据集`");

        assertDoesNotThrow(() -> corrector.doCorrect(ctx, parseInfo));
        assertEquals("SELECT `营收` FROM `企业数据集`", parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void skipsSafelyWithoutCallingModelProviderWhenModelConfigIncomplete() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = ChatApp.builder()
                .enable(true)
                .chatModelConfig(ChatModelConfig.builder().provider("OPEN_AI").build())
                .build();
        ChatQueryContext ctx = buildContext("去年营收最高的公司", chatApp, buildDataSetSchema());
        SemanticParseInfo parseInfo = buildParseInfo("SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` GROUP BY `公司名称`");

        try (MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class)) {
            assertDoesNotThrow(() -> corrector.doCorrect(ctx, parseInfo));
            modelProvider.verifyNoInteractions();
        }
    }

    @Test
    void keepsOriginalSqlWhenOpinionIsNotNegative() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` GROUP BY `公司名称`";
        SemanticParseInfo parseInfo = buildParseInfo(original);

        LLMSqlCorrector.SemanticSql ambiguousResp = new LLMSqlCorrector.SemanticSql();
        ambiguousResp.setOpinion("OK");
        ambiguousResp.setSql("SELECT `公司名称` FROM `企业数据集`");

        runWithMockedExtractor(corrector, ctx, parseInfo, ambiguousResp);
        assertEquals(original, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void correctsValidSqlAndSyncsMapExemplar() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("2025年各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE YEAR(`数据日期`) = 2025 GROUP BY `公司名称`";
        String corrected = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE `数据日期` >= '2025-01-01' AND `数据日期` <= '2025-12-31' GROUP BY `公司名称`";

        SemanticParseInfo parseInfo = buildParseInfo(original);
        // Simulate JSON-deserialized Map exemplar
        Map<String, Object> mapExemplar = new HashMap<>();
        mapExemplar.put("question", "2025年各公司营收");
        mapExemplar.put("dbSchema", "Table=[企业数据集], Metrics=[<营收>], Dimensions=[<公司名称>,<数据日期>]");
        mapExemplar.put("sideInfo", "CurrentDate=[2026-12-07]");
        mapExemplar.put("sql", original);
        parseInfo.getProperties().put(Text2SQLExemplar.PROPERTY_KEY, mapExemplar);

        LLMSqlCorrector.SemanticSql resp = new LLMSqlCorrector.SemanticSql();
        resp.setOpinion("NEGATIVE");
        resp.setSql(corrected);

        runWithMockedExtractor(corrector, ctx, parseInfo, resp);

        assertEquals(corrected, parseInfo.getSqlInfo().getCorrectedS2SQL());
        Object updatedExemplar = parseInfo.getProperties().get(Text2SQLExemplar.PROPERTY_KEY);
        assertTrue(updatedExemplar instanceof Text2SQLExemplar);
        assertEquals(corrected, ((Text2SQLExemplar) updatedExemplar).getSql());
    }

    @Test
    void rejectsCandidateCopiedVerbatimFromStaticTemplateExample() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        String exampleSql = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE `数据日期` >= '2024-01-01' GROUP BY `公司名称`";
        String customTemplate = "# 示例\n输出: " + exampleSql
                + "\n#Question:{{question}}\n#Schema:{{schema}}\n#InputSQL:{{sql}}";
        ChatApp chatApp = enabledChatApp(customTemplate);
        ChatQueryContext ctx = buildContext("2025年各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` GROUP BY `公司名称`";
        SemanticParseInfo parseInfo = buildParseInfo(original);

        LLMSqlCorrector.SemanticSql copiedResp = new LLMSqlCorrector.SemanticSql();
        copiedResp.setOpinion("NEGATIVE");
        copiedResp.setSql(exampleSql);

        runWithMockedExtractor(corrector, ctx, parseInfo, copiedResp);

        assertEquals(original, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void rejectsJoinOrUnionReferencingInvalidTableAndAllowsValidCte() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` GROUP BY `公司名称`";

        // 1. JOIN hallucinated table -> rejected
        SemanticParseInfo joinParse = buildParseInfo(original);
        LLMSqlCorrector.SemanticSql joinResp = new LLMSqlCorrector.SemanticSql();
        joinResp.setOpinion("NEGATIVE");
        joinResp.setSql("SELECT a.`公司名称`, SUM(a.`营收`) FROM `企业数据集` a JOIN `不存在的表` b ON a.`公司名称` = b.`公司名称` GROUP BY a.`公司名称`");
        runWithMockedExtractor(corrector, ctx, joinParse, joinResp);
        assertEquals(original, joinParse.getSqlInfo().getCorrectedS2SQL());

        // 2. Non-SELECT DML -> rejected
        SemanticParseInfo deleteParse = buildParseInfo(original);
        LLMSqlCorrector.SemanticSql deleteResp = new LLMSqlCorrector.SemanticSql();
        deleteResp.setOpinion("NEGATIVE");
        deleteResp.setSql("DELETE FROM `企业数据集`");
        runWithMockedExtractor(corrector, ctx, deleteParse, deleteResp);
        assertEquals(original, deleteParse.getSqlInfo().getCorrectedS2SQL());

        // 3. Valid CTE referencing same dataset -> allowed
        SemanticParseInfo cteParse = buildParseInfo(original);
        String validCteSql = "WITH base AS (SELECT `公司名称`, `营收` FROM `企业数据集` WHERE `数据日期` >= '2025-01-01') "
                + "SELECT `公司名称`, SUM(`营收`) AS total_rev FROM base GROUP BY `公司名称`";
        LLMSqlCorrector.SemanticSql cteResp = new LLMSqlCorrector.SemanticSql();
        cteResp.setOpinion("NEGATIVE");
        cteResp.setSql(validCteSql);
        runWithMockedExtractor(corrector, ctx, cteParse, cteResp);
        assertEquals(validCteSql, cteParse.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void rejectsCandidateIntroducingHallucinatedColumn() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` GROUP BY `公司名称`";
        SemanticParseInfo parseInfo = buildParseInfo(original);

        LLMSqlCorrector.SemanticSql hallucinatedResp = new LLMSqlCorrector.SemanticSql();
        hallucinatedResp.setOpinion("NEGATIVE");
        hallucinatedResp.setSql("SELECT `corp_title`, SUM(`total_sales`) FROM `企业数据集` GROUP BY `corp_title`");

        runWithMockedExtractor(corrector, ctx, parseInfo, hallucinatedResp);

        assertEquals(original, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void fallbackParsesJsonAndRecordsPipelineTrace() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("2025年各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE YEAR(`数据日期`) = 2025 GROUP BY `公司名称`";
        String corrected = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE `数据日期` >= '2025-01-01' AND `数据日期` <= '2025-12-31' GROUP BY `公司名称`";
        SemanticParseInfo parseInfo = buildParseInfo(original);

        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        LLMSqlCorrector.SemanticSqlExtractor mockExtractor =
                mock(LLMSqlCorrector.SemanticSqlExtractor.class);
        when(mockExtractor.generateSemanticSql(anyString()))
                .thenThrow(new RuntimeException("JSON parse failed"));
        when(mockModel.generate(anyString())).thenReturn(
                "<think>checking</think>\n```json\n{\"opinion\":\"NEGATIVE\",\"sql\":\""
                        + corrected + "\"}\n```");

        TraceNode root;
        try (PipelineTraceContext.SessionScope scope =
                        PipelineTraceContext.open("CORRECTING", "test", true);
                MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class);
                MockedStatic<AiServices> aiServices = mockStatic(AiServices.class)) {
            modelProvider.when(() -> ModelProvider.getChatModel(any())).thenReturn(mockModel);
            aiServices.when(() -> AiServices.create(
                    eq(LLMSqlCorrector.SemanticSqlExtractor.class), eq(mockModel)))
                    .thenReturn(mockExtractor);

            PipelineTrace.span("CORRECTING", "LLMSqlCorrector", "RULE",
                    () -> corrector.doCorrect(ctx, parseInfo));
            root = scope.finish();
        }

        assertEquals(corrected, parseInfo.getSqlInfo().getCorrectedS2SQL());
        assertNotNull(root);
        assertFalse(root.getChildren().isEmpty());
        TraceNode correctorNode = root.getChildren().get(0);
        assertTrue(correctorNode.getChildren().stream()
                .anyMatch(n -> "LLMSqlCorrectorFallback".equals(n.getName())));
    }

    @Test
    void parseRawResponseHandlesPositiveJsonBareSqlAndRejectsProseTail() {
        LLMSqlCorrector.SemanticSql positive = LLMSqlCorrector.parseRawResponse("opinion: POSITIVE");
        assertNotNull(positive);
        assertEquals("POSITIVE", positive.getOpinion());

        LLMSqlCorrector.SemanticSql bareSql = LLMSqlCorrector.parseRawResponse(
                "```sql\nSELECT `公司名称` FROM `企业数据集`;\n```");
        assertNotNull(bareSql);
        assertEquals("NEGATIVE", bareSql.getOpinion());
        assertEquals("SELECT `公司名称` FROM `企业数据集`", bareSql.getSql());

        LLMSqlCorrector.SemanticSql proseTail = LLMSqlCorrector.parseRawResponse(
                "SELECT `公司名称` FROM `企业数据集`\n说明：已修正日期条件");
        assertNull(proseTail);

        LLMSqlCorrector.SemanticSql leadingBracesJson = LLMSqlCorrector.parseRawResponse(
                "已核查 {InputSQL} 与 {Schema}，结果如下：{\"opinion\":\"NEGATIVE\","
                        + "\"sql\":\"SELECT `公司名称` FROM `企业数据集`;\"}");
        assertNotNull(leadingBracesJson);
        assertEquals("NEGATIVE", leadingBracesJson.getOpinion());
        assertEquals("SELECT `公司名称` FROM `企业数据集`;", leadingBracesJson.getSql());
    }

    @Test
    void stripsTrailingSemicolonAndProseWrappedFenceInStructuredOutputForCalciteCompatibility() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT company_name, revenue FROM company_ds";
        SemanticParseInfo parseInfo = buildParseInfo(original);

        LLMSqlCorrector.SemanticSql resp = new LLMSqlCorrector.SemanticSql();
        resp.setOpinion("NEGATIVE");
        resp.setSql("修正如下：\n```sql\nSELECT company_name, SUM(revenue) FROM company_ds GROUP BY company_name;\n```");

        runWithMockedExtractor(corrector, ctx, parseInfo, resp);

        String corrected = parseInfo.getSqlInfo().getCorrectedS2SQL();
        assertEquals("SELECT company_name, SUM(revenue) FROM company_ds GROUP BY company_name",
                corrected);
        assertDoesNotThrow(() -> SqlParseUtils.getSqlParseInfo(corrected));
    }

    @Test
    void skipsFallbackOnSocketTimeoutAndClearsPromptTraceContext() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("2025年各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` GROUP BY `公司名称`";
        SemanticParseInfo parseInfo = buildParseInfo(original);

        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        LLMSqlCorrector.SemanticSqlExtractor mockExtractor =
                mock(LLMSqlCorrector.SemanticSqlExtractor.class);
        when(mockExtractor.generateSemanticSql(anyString()))
                .thenThrow(new RuntimeException("HTTP call failed",
                        new SocketTimeoutException("Read timed out")));

        try (MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class);
                MockedStatic<AiServices> aiServices = mockStatic(AiServices.class)) {
            modelProvider.when(() -> ModelProvider.getChatModel(any())).thenReturn(mockModel);
            aiServices.when(() -> AiServices.create(
                    eq(LLMSqlCorrector.SemanticSqlExtractor.class), eq(mockModel)))
                    .thenReturn(mockExtractor);

            corrector.doCorrect(ctx, parseInfo);

            verify(mockModel, never()).generate(anyString());
        }
        assertEquals(original, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void disablesJsonFormatOnFallbackModelWhenParserFormatJsonTypeConfigured() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatApp chatApp = enabledChatApp(null);
        ChatQueryContext ctx = buildContext("2025年各公司营收", chatApp, buildDataSetSchema());
        String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE YEAR(`数据日期`) = 2025 GROUP BY `公司名称`";
        String corrected = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE `数据日期` >= '2025-01-01' AND `数据日期` <= '2025-12-31' GROUP BY `公司名称`";
        SemanticParseInfo parseInfo = buildParseInfo(original);

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_FORMAT_JSON_TYPE))
                .thenReturn("json_schema");

        ChatLanguageModel primaryModel = mock(ChatLanguageModel.class);
        ChatLanguageModel fallbackModel = mock(ChatLanguageModel.class);
        LLMSqlCorrector.SemanticSqlExtractor mockExtractor =
                mock(LLMSqlCorrector.SemanticSqlExtractor.class);
        when(mockExtractor.generateSemanticSql(anyString()))
                .thenThrow(new RuntimeException("400 Bad Request: json_schema unsupported"));
        when(fallbackModel.generate(anyString()))
                .thenReturn("{\"opinion\":\"NEGATIVE\",\"sql\":\"" + corrected + ";\"}");

        ArgumentCaptor<ChatModelConfig> configCaptor =
                ArgumentCaptor.forClass(ChatModelConfig.class);
        try (MockedStatic<ContextUtils> contextUtils = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class);
                MockedStatic<AiServices> aiServices = mockStatic(AiServices.class)) {
            contextUtils.when(() -> ContextUtils.getBean(ParserConfig.class))
                    .thenReturn(parserConfig);
            modelProvider.when(() -> ModelProvider.getChatModel(configCaptor.capture()))
                    .thenReturn(primaryModel, fallbackModel);
            aiServices.when(() -> AiServices.create(
                    eq(LLMSqlCorrector.SemanticSqlExtractor.class), eq(primaryModel)))
                    .thenReturn(mockExtractor);

            corrector.doCorrect(ctx, parseInfo);
        }

        List<ChatModelConfig> configs = configCaptor.getAllValues();
        assertEquals(2, configs.size());
        assertEquals(Boolean.TRUE, configs.get(0).getJsonFormat());
        assertEquals("json_schema", configs.get(0).getJsonFormatType());
        assertEquals(Boolean.FALSE, configs.get(1).getJsonFormat());
        assertNull(configs.get(1).getJsonFormatType());
        assertEquals(corrected, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void alignsStaticTemplateWithRequestOverrideWhenRawTemplateMatchesBuiltinDefault() {
        PromptRegistry previous = PromptRegistry.getInstance();
        PromptProperties props = new PromptProperties();
        props.getDebugOverride().setEnabled(true);
        PromptRegistry debugRegistry = new PromptRegistry(props);
        PromptRegistry.setActiveInstance(debugRegistry);

        String overrideExample = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE `数据日期` >= '2020-01-01' GROUP BY `公司名称`";
        String requestOverrideTemplate = "# Example\n" + overrideExample
                + "\n#Question:{{question}}\n#Schema:{{schema}}\n#InputSQL:{{sql}}";
        try {
            PromptOverrideContext.putTemplateOverride(
                    LLMSqlCorrector.APP_KEY, requestOverrideTemplate);
            LLMSqlCorrector corrector = new LLMSqlCorrector();
            // Agent stores unmodified verbatim copy of builtin default template
            String builtinDefault = debugRegistry.getSnapshot().getBuiltinDefaults()
                    .get(LLMSqlCorrector.APP_KEY).getTemplate();
            ChatApp chatApp = enabledChatApp(builtinDefault);
            ChatQueryContext ctx = buildContext("各公司营收", chatApp, buildDataSetSchema());
            String original = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` GROUP BY `公司名称`";
            SemanticParseInfo parseInfo = buildParseInfo(original);

            LLMSqlCorrector.SemanticSql copiedResp = new LLMSqlCorrector.SemanticSql();
            copiedResp.setOpinion("NEGATIVE");
            copiedResp.setSql(overrideExample);

            runWithMockedExtractor(corrector, ctx, parseInfo, copiedResp);

            assertEquals(original, parseInfo.getSqlInfo().getCorrectedS2SQL());
            assertNull(PromptTraceContext.consumeIfMatches(requestOverrideTemplate));
        } finally {
            PromptOverrideContext.clear();
            PromptRegistry.setActiveInstance(previous);
        }
    }

    @Test
    void buildsFullFallbackSchemaWhenExemplarIsAbsentAndNormalizesLegacySingleBraces()
            throws Exception {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        ChatQueryContext ctx = buildContext("查华为的营收", enabledChatApp(null), buildDataSetSchema());
        SemanticParseInfo parseInfo = buildParseInfo("SELECT `营收` FROM `企业数据集`");
        SchemaElement valElement = SchemaElement.builder()
                .name("公司名称").type(SchemaElementType.VALUE).build();
        parseInfo.getElementMatches().add(SchemaElementMatch.builder()
                .element(valElement).word("华为").build());

        Method method = LLMSqlCorrector.class.getDeclaredMethod(
                "generatePrompt", ChatQueryContext.class, SemanticParseInfo.class,
                String.class, Text2SQLExemplar.class);
        method.setAccessible(true);

        String legacyTemplate = "Question:{question}\nSchema:{schema}\nSQL:{sql}";
        Prompt prompt = (Prompt) method.invoke(corrector, ctx, parseInfo, legacyTemplate, null);
        String text = prompt.text();

        assertFalse(text.contains("{sql}"));
        assertTrue(text.contains("SELECT `营收` FROM `企业数据集`"));
        assertTrue(text.contains("Table=[企业数据集]"));
        assertTrue(text.contains("<营收"));
        assertTrue(text.contains("<公司名称"));
        assertTrue(text.contains("PartitionTimeField=[数据日期"));
        assertTrue(text.contains("<公司名称='华为'>"));
    }

    @Test
    void rejectsMetricOrAggregateInWhereAndHavingWithoutGroupBy() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        DataSetSchema visitsSchema = buildVisitsDataSetSchema();
        ChatQueryContext ctx = buildContext("访问过超音数的部门有哪些？", enabledChatApp(null), visitsSchema);
        String original = "SELECT DISTINCT `部门` FROM `超音数数据集`";

        // 1. Exact live regression: adding WHERE `访问用户数` > 0 (metric in WHERE) -> rejected
        SemanticParseInfo metricInWhereParse = buildVisitsParseInfo(original);
        LLMSqlCorrector.SemanticSql metricInWhereResp = new LLMSqlCorrector.SemanticSql();
        metricInWhereResp.setOpinion("NEGATIVE");
        metricInWhereResp.setSql("SELECT DISTINCT `部门` FROM `超音数数据集` WHERE `访问用户数` > 0");
        runWithMockedExtractor(corrector, ctx, metricInWhereParse, metricInWhereResp);
        assertEquals(original, metricInWhereParse.getSqlInfo().getCorrectedS2SQL());

        // 2. Aggregate function directly in WHERE -> rejected
        SemanticParseInfo aggInWhereParse = buildVisitsParseInfo(original);
        LLMSqlCorrector.SemanticSql aggInWhereResp = new LLMSqlCorrector.SemanticSql();
        aggInWhereResp.setOpinion("NEGATIVE");
        aggInWhereResp.setSql(
                "SELECT DISTINCT `部门` FROM `超音数数据集` WHERE COUNT(DISTINCT `用户名`) > 0");
        runWithMockedExtractor(corrector, ctx, aggInWhereParse, aggInWhereResp);
        assertEquals(original, aggInWhereParse.getSqlInfo().getCorrectedS2SQL());

        // 3. HAVING without GROUP BY alongside unaggregated SELECT column -> rejected
        SemanticParseInfo havingNoGroupParse = buildVisitsParseInfo(original);
        LLMSqlCorrector.SemanticSql havingNoGroupResp = new LLMSqlCorrector.SemanticSql();
        havingNoGroupResp.setOpinion("NEGATIVE");
        havingNoGroupResp.setSql("SELECT DISTINCT `部门` FROM `超音数数据集` HAVING `访问用户数` > 0");
        runWithMockedExtractor(corrector, ctx, havingNoGroupParse, havingNoGroupResp);
        assertEquals(original, havingNoGroupParse.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void allowsValidGroupByHavingCtePreAggregationAndScalarSubqueryInWhere() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        DataSetSchema visitsSchema = buildVisitsDataSetSchema();
        ChatQueryContext ctx =
                buildContext("访问用户数超过10的部门有哪些？", enabledChatApp(null), visitsSchema);

        // 1. Fixing illegal metric-in-WHERE into valid GROUP BY + HAVING -> allowed
        String brokenOriginal = "SELECT `部门` FROM `超音数数据集` WHERE `访问用户数` > 10";
        String validGroupHaving =
                "SELECT `部门` FROM `超音数数据集` GROUP BY `部门` HAVING `访问用户数` > 10";
        SemanticParseInfo groupHavingParse = buildVisitsParseInfo(brokenOriginal);
        LLMSqlCorrector.SemanticSql groupHavingResp = new LLMSqlCorrector.SemanticSql();
        groupHavingResp.setOpinion("NEGATIVE");
        groupHavingResp.setSql(validGroupHaving);
        runWithMockedExtractor(corrector, ctx, groupHavingParse, groupHavingResp);
        assertEquals(validGroupHaving, groupHavingParse.getSqlInfo().getCorrectedS2SQL());

        // 2. CTE pre-aggregating metric, outer query filtering CTE column in WHERE -> allowed
        String validCteFilter = "WITH dept_stats AS ("
                + "SELECT `部门`, SUM(`访问次数`) AS `访问次数` FROM `超音数数据集` GROUP BY `部门`"
                + ") SELECT `部门` FROM dept_stats WHERE `访问次数` > 100";
        SemanticParseInfo cteFilterParse =
                buildVisitsParseInfo("SELECT `部门` FROM `超音数数据集` GROUP BY `部门`");
        LLMSqlCorrector.SemanticSql cteFilterResp = new LLMSqlCorrector.SemanticSql();
        cteFilterResp.setOpinion("NEGATIVE");
        cteFilterResp.setSql(validCteFilter);
        runWithMockedExtractor(corrector, ctx, cteFilterParse, cteFilterResp);
        assertEquals(validCteFilter, cteFilterParse.getSqlInfo().getCorrectedS2SQL());

        // 3. Scalar subquery with MAX(...) inside WHERE -> allowed
        String validSubqueryWhere = "SELECT DISTINCT `部门` FROM `超音数数据集` "
                + "WHERE `数据日期` = (SELECT MAX(`数据日期`) FROM `超音数数据集`)";
        SemanticParseInfo subqueryParse =
                buildVisitsParseInfo("SELECT DISTINCT `部门` FROM `超音数数据集`");
        LLMSqlCorrector.SemanticSql subqueryResp = new LLMSqlCorrector.SemanticSql();
        subqueryResp.setOpinion("NEGATIVE");
        subqueryResp.setSql(validSubqueryWhere);
        runWithMockedExtractor(corrector, ctx, subqueryParse, subqueryResp);
        assertEquals(validSubqueryWhere, subqueryParse.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void rejectsMetricAndAggregateInGroupByButAllowsCteAndDimensionOverlap() {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        DataSetSchema companySchema = buildDataSetSchema();
        ChatQueryContext ctx = buildContext(
                "2024年哪些公司的收入超过250亿？按从高到低排序。", enabledChatApp(null), companySchema);

        // 1. Pure metric placed in GROUP BY -> rejected by semantic guard
        String original = "SELECT `公司名称`, SUM(`营收`) AS `营收` FROM `企业数据集` "
                + "GROUP BY `公司名称` ORDER BY `营收` DESC";
        SemanticParseInfo metricInGroupByParse = buildParseInfo(original);
        LLMSqlCorrector.SemanticSql metricInGroupByResp = new LLMSqlCorrector.SemanticSql();
        metricInGroupByResp.setOpinion("NEGATIVE");
        metricInGroupByResp.setSql("SELECT `公司名称`, `营收` FROM `企业数据集` "
                + "GROUP BY `公司名称`, `营收` HAVING `营收` > 25000000000 ORDER BY `营收` DESC");
        runWithMockedExtractor(corrector, ctx, metricInGroupByParse, metricInGroupByResp);
        assertEquals(original, metricInGroupByParse.getSqlInfo().getCorrectedS2SQL());

        // 2. Aggregate function placed in GROUP BY -> rejected by semantic guard
        SemanticParseInfo aggInGroupByParse = buildParseInfo(original);
        LLMSqlCorrector.SemanticSql aggInGroupByResp = new LLMSqlCorrector.SemanticSql();
        aggInGroupByResp.setOpinion("NEGATIVE");
        aggInGroupByResp.setSql("SELECT `公司名称`, SUM(`营收`) AS `营收` FROM `企业数据集` "
                + "GROUP BY `公司名称`, SUM(`营收`) HAVING SUM(`营收`) > 25000000000");
        runWithMockedExtractor(corrector, ctx, aggInGroupByParse, aggInGroupByResp);
        assertEquals(original, aggInGroupByParse.getSqlInfo().getCorrectedS2SQL());

        // 3. Outer query grouping by CTE output column named like a metric -> allowed
        String validCteGroupBy = "WITH company_rev AS ("
                + "SELECT `公司名称`, SUM(`营收`) AS `营收` FROM `企业数据集` GROUP BY `公司名称`"
                + ") SELECT `营收`, COUNT(`公司名称`) AS `公司数` FROM company_rev GROUP BY `营收`";
        SemanticParseInfo cteGroupByParse = buildParseInfo(original);
        LLMSqlCorrector.SemanticSql cteGroupByResp = new LLMSqlCorrector.SemanticSql();
        cteGroupByResp.setOpinion("NEGATIVE");
        cteGroupByResp.setSql(validCteGroupBy);
        runWithMockedExtractor(corrector, ctx, cteGroupByParse, cteGroupByResp);
        assertEquals(validCteGroupBy, cteGroupByParse.getSqlInfo().getCorrectedS2SQL());

        // 4. Column declared as both dimension and metric is not a pure metric -> allowed
        DataSetSchema overlapSchema = buildDataSetSchema();
        overlapSchema.getDimensions().add(SchemaElement.builder()
                .id(22L).dataSetId(1L).name("营收").bizName("revenue")
                .type(SchemaElementType.DIMENSION).build());
        ChatQueryContext overlapCtx = buildContext(
                "按营收分组统计公司", enabledChatApp(null), overlapSchema);
        String overlapSql = "SELECT `公司名称`, `营收` FROM `企业数据集` GROUP BY `公司名称`, `营收`";
        SemanticParseInfo overlapParse = buildParseInfo(original);
        LLMSqlCorrector.SemanticSql overlapResp = new LLMSqlCorrector.SemanticSql();
        overlapResp.setOpinion("NEGATIVE");
        overlapResp.setSql(overlapSql);
        runWithMockedExtractor(corrector, overlapCtx, overlapParse, overlapResp);
        assertEquals(overlapSql, overlapParse.getSqlInfo().getCorrectedS2SQL());
    }

    private SemanticParseInfo buildVisitsParseInfo(String sql) {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        SchemaElement dataSet = SchemaElement.builder()
                .id(1L).dataSetId(1L).name("超音数数据集").bizName("s2")
                .type(SchemaElementType.DATASET).build();
        parseInfo.setDataSet(dataSet);
        parseInfo.getSqlInfo().setParsedS2SQL(sql);
        parseInfo.getSqlInfo().setCorrectedS2SQL(sql);
        return parseInfo;
    }

    private DataSetSchema buildVisitsDataSetSchema() {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement ds = SchemaElement.builder()
                .id(1L).dataSetId(1L).name("超音数数据集").bizName("s2")
                .description("包含超音数访问统计相关的指标和维度等")
                .type(SchemaElementType.DATASET).build();
        schema.setDataSet(ds);

        Set<SchemaElement> metrics = new HashSet<>();
        metrics.add(SchemaElement.builder()
                .id(101L).dataSetId(1L).name("访问次数").bizName("pv")
                .type(SchemaElementType.METRIC).build());
        metrics.add(SchemaElement.builder()
                .id(102L).dataSetId(1L).name("访问用户数").bizName("uv")
                .alias(List.of("UV,访问人数")).type(SchemaElementType.METRIC).build());
        schema.setMetrics(metrics);

        Set<SchemaElement> dimensions = new HashSet<>();
        dimensions.add(SchemaElement.builder()
                .id(201L).dataSetId(1L).name("部门").bizName("department")
                .type(SchemaElementType.DIMENSION).build());
        dimensions.add(SchemaElement.builder()
                .id(202L).dataSetId(1L).name("用户名").bizName("user_name")
                .type(SchemaElementType.DIMENSION).build());
        dimensions.add(SchemaElement.builder()
                .id(203L).dataSetId(1L).name("数据日期").bizName("imp_date")
                .type(SchemaElementType.DIMENSION).build());
        schema.setDimensions(dimensions);
        return schema;
    }

    private void runWithMockedExtractor(LLMSqlCorrector corrector, ChatQueryContext ctx,
            SemanticParseInfo parseInfo, LLMSqlCorrector.SemanticSql response) {
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        LLMSqlCorrector.SemanticSqlExtractor mockExtractor =
                mock(LLMSqlCorrector.SemanticSqlExtractor.class);
        when(mockExtractor.generateSemanticSql(anyString())).thenReturn(response);

        try (MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class);
                MockedStatic<AiServices> aiServices = mockStatic(AiServices.class)) {
            modelProvider.when(() -> ModelProvider.getChatModel(any())).thenReturn(mockModel);
            aiServices.when(() -> AiServices.create(
                    eq(LLMSqlCorrector.SemanticSqlExtractor.class), eq(mockModel)))
                    .thenReturn(mockExtractor);

            corrector.doCorrect(ctx, parseInfo);
            verify(mockExtractor).generateSemanticSql(anyString());
        }
    }

    private ChatApp enabledChatApp(String prompt) {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000/v1")
                .modelName("test-model")
                .apiKey("test-key")
                .temperature(0.0)
                .build();
        return ChatApp.builder()
                .enable(true)
                .chatModelId(1)
                .chatModelConfig(modelConfig)
                .prompt(prompt)
                .build();
    }

    private ChatQueryContext buildContext(String queryText, ChatApp chatApp,
            DataSetSchema dataSetSchema) {
        QueryNLReq req = new QueryNLReq();
        req.setQueryText(queryText);
        req.setText2SQLType(Text2SQLType.LLM_OR_RULE);
        req.setChatAppConfig(Collections.singletonMap(LLMSqlCorrector.APP_KEY, chatApp));
        ChatQueryContext ctx = new ChatQueryContext(req);
        ctx.setSemanticSchema(new SemanticSchema(List.of(dataSetSchema)));
        return ctx;
    }

    private SemanticParseInfo buildParseInfo(String sql) {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        SchemaElement dataSet = SchemaElement.builder()
                .id(1L).dataSetId(1L).name("企业数据集").bizName("company_ds")
                .type(SchemaElementType.DATASET).build();
        parseInfo.setDataSet(dataSet);
        parseInfo.getSqlInfo().setParsedS2SQL(sql);
        parseInfo.getSqlInfo().setCorrectedS2SQL(sql);
        return parseInfo;
    }

    private DataSetSchema buildDataSetSchema() {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement ds = SchemaElement.builder()
                .id(1L).dataSetId(1L).name("企业数据集").bizName("company_ds")
                .description("企业年度财务数据").type(SchemaElementType.DATASET).build();
        schema.setDataSet(ds);

        Set<SchemaElement> metrics = new HashSet<>();
        metrics.add(SchemaElement.builder()
                .id(10L).dataSetId(1L).name("营收").bizName("revenue").defaultAgg("SUM")
                .alias(List.of("营业收入")).type(SchemaElementType.METRIC).build());
        schema.setMetrics(metrics);

        Set<SchemaElement> dimensions = new HashSet<>();
        dimensions.add(SchemaElement.builder()
                .id(20L).dataSetId(1L).name("公司名称").bizName("company_name")
                .type(SchemaElementType.DIMENSION).build());
        Map<String, Object> dateExt = new HashMap<>();
        dateExt.put(DimensionConstants.DIMENSION_TYPE, DimensionType.partition_time);
        dateExt.put(DimensionConstants.DIMENSION_TIME_FORMAT, "yyyy-MM-dd");
        dimensions.add(SchemaElement.builder()
                .id(21L).dataSetId(1L).name("数据日期").bizName("sys_imp_date")
                .extInfo(dateExt)
                .type(SchemaElementType.DIMENSION).build());
        schema.setDimensions(dimensions);
        return schema;
    }
}
