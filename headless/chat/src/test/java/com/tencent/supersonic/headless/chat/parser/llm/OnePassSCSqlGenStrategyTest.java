package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.service.AiServices;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class OnePassSCSqlGenStrategyTest {

    @Test
    void ignoresEmptySqlWhenAnotherInferenceSucceeds() {
        PromptHelper helper = mock(PromptHelper.class);
        Text2SQLExemplar good = Text2SQLExemplar.builder().question("valid").build();
        Text2SQLExemplar bad = Text2SQLExemplar.builder().question("invalid").build();
        when(helper.getFewShotExemplars(any())).thenReturn(Arrays.asList(
                Collections.singletonList(good), Collections.singletonList(bad)));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        OnePassSCSqlGenStrategy.SemanticSql sql = new OnePassSCSqlGenStrategy.SemanticSql();
        sql.setSql("SELECT 1");
        when(extractor.generateSemanticSql(anyString())).thenAnswer(invocation ->
                invocation.<String>getArgument(0).contains("Question:valid") ? sql : null);

        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            assertEquals("SELECT 1", strategy.generate(request()).getSqlOutput());
        }
    }

    @Test
    void failsExplicitlyWhenNoInferenceReturnsSql() {
        PromptHelper helper = mock(PromptHelper.class);
        when(helper.getFewShotExemplars(any()))
                .thenReturn(Collections.singletonList(Collections.emptyList()));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        when(extractor.generateSemanticSql(anyString()))
                .thenReturn(new OnePassSCSqlGenStrategy.SemanticSql());

        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            IllegalStateException error =
                    assertThrows(IllegalStateException.class, () -> strategy.generate(request()));
            assertEquals("SQL generation returned no valid SQL", error.getMessage());
        }
    }

    @Test
    void defaultInstructionForbidsTranslatingSchemaIdentifiersWithoutDuplication() {
        String renderedPrompt = captureRenderedPrompt(OnePassSCSqlGenStrategy.INSTRUCTION);
        assertTrue(renderedPrompt.contains("【字段命名严格规范】"));
        assertTrue(renderedPrompt.contains("严禁将中文字段名或表名翻译、改写为英文"));
        assertTrue(renderedPrompt.contains("并与用户提问语言保持一致"));
        assertTrue(renderedPrompt.contains("【过滤条件严格规范】"));
        assertTrue(renderedPrompt.contains("严禁为未在 `Values` 中出现的维度值凭空编造过滤条件"));
        assertTrue(renderedPrompt.contains("【指标与聚合严格规范】"));
        assertTrue(renderedPrompt.contains("严禁将任何 `Metrics` 指标或聚合函数放入 `WHERE` 或 `GROUP BY` 子句"));
        assertEquals(renderedPrompt.indexOf("【字段命名严格规范】"),
                renderedPrompt.lastIndexOf("【字段命名严格规范】"));
        assertEquals(renderedPrompt.indexOf("【过滤条件严格规范】"),
                renderedPrompt.lastIndexOf("【过滤条件严格规范】"));
        assertFalse(renderedPrompt.contains("公路隧道里程"));
        assertFalse(renderedPrompt.contains("9.ALWAYS keep the exact original"));
        assertFalse(renderedPrompt.contains("DO NOT fabricate `WHERE` or `LIKE` filter conditions"));
    }

    @Test
    void injectsNoTranslateRuleIntoLegacyEnglishPrompt() {
        String legacyPrompt = "#Rules:\n"
                + "8.Always use the standard column name declared before ALIAS.\n"
                + "#Exemplars: {{exemplar}}\n"
                + "#Query: Question:{{question}},Schema:{{schema}},SideInfo:{{information}}";
        String renderedPrompt = captureRenderedPrompt(legacyPrompt);
        assertTrue(renderedPrompt.contains("NEVER translate column or table names into English"));
        assertTrue(renderedPrompt.indexOf("NEVER translate column or table names into English")
                < renderedPrompt.indexOf("#Exemplars:"));
        assertTrue(renderedPrompt.contains("DO NOT fabricate `WHERE` or `LIKE` filter conditions"));
        assertTrue(renderedPrompt.indexOf("DO NOT fabricate `WHERE` or `LIKE` filter conditions")
                < renderedPrompt.indexOf("#Exemplars:"));
    }

    @Test
    void injectsFilterGuardRuleIntoPersistedEnglishPromptThatAlreadyHasNamingRule() {
        String persistedPrompt = "#Rules:\n"
                + "8.Always use the exact standard table and column names declared in `Schema`. NEVER translate non-English/Chinese table or column names into English.\n"
                + "#Exemplars: {{exemplar}}\n"
                + "#Query: Question:{{question}},Schema:{{schema}},SideInfo:{{information}}";
        String renderedPrompt = captureRenderedPrompt(persistedPrompt);
        assertFalse(renderedPrompt.contains("9.ALWAYS keep the exact original"));
        assertTrue(renderedPrompt.contains("DO NOT fabricate `WHERE` or `LIKE` filter conditions"));
        assertTrue(renderedPrompt.indexOf("DO NOT fabricate `WHERE` or `LIKE` filter conditions")
                < renderedPrompt.indexOf("#Exemplars:"));
    }

    @Test
    void injectsNoTranslateRuleIntoCustomChinesePrompt() {
        String zhPrompt = "# 规则\n1. 生成标准SQL\n# 输入\n问题:{{question}}\nSchema:{{schema}}\n信息:{{information}}\n{{exemplar}}";
        String renderedPrompt = captureRenderedPrompt(zhPrompt);
        assertTrue(renderedPrompt.contains("【字段命名严格规范】"));
        assertTrue(renderedPrompt.contains("严禁将中文字段名或表名翻译、改写为英文"));
        assertTrue(renderedPrompt.indexOf("【字段命名严格规范】") < renderedPrompt.indexOf("# 输入"));
        assertTrue(renderedPrompt.contains("【过滤条件严格规范】"));
        assertTrue(renderedPrompt.indexOf("【过滤条件严格规范】") < renderedPrompt.indexOf("# 输入"));
    }

    @Test
    void appendsRetryFeedbackToPromptWithoutPollutingSideInfo() {
        PromptHelper helper = mock(PromptHelper.class);
        when(helper.getFewShotExemplars(any()))
                .thenReturn(Collections.singletonList(Collections.emptyList()));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        OnePassSCSqlGenStrategy.SemanticSql sql = new OnePassSCSqlGenStrategy.SemanticSql();
        sql.setSql("SELECT `数据日期` FROM `超音数数据集`");
        final String[] captured = new String[1];
        when(extractor.generateSemanticSql(anyString())).thenAnswer(invocation -> {
            captured[0] = invocation.getArgument(0);
            return sql;
        });

        LLMReq request = new LLMReq();
        request.setQueryText("今年以来访问次数最高的一天是哪一天");
        request.setRetryFeedback(
                "[Retry Correction Feedback] invalid columns: [data_date, visit_count] {{literal}}");
        request.setChatAppConfig(Collections.singletonMap(OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().prompt(OnePassSCSqlGenStrategy.INSTRUCTION)
                        .chatModelConfig(ChatModelConfig.builder().build()).build()));

        com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp resp;
        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            resp = strategy.generate(request);
        }

        assertTrue(captured[0].contains("[Retry Correction Feedback]"));
        assertTrue(captured[0].contains("{{literal}}"));
        assertEquals("info", resp.getSideInfo());
        assertFalse(resp.getSideInfo().contains("Retry Correction Feedback"));
    }

    @Test
    void executesAllSelfConsistencyRunsEvenWithIdenticalPromptsAndVotesByMajority() {
        PromptHelper helper = mock(PromptHelper.class);
        when(helper.getFewShotExemplars(any())).thenReturn(Arrays.asList(
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList()));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);

        AtomicInteger calls = new AtomicInteger(0);
        when(extractor.generateSemanticSql(anyString())).thenAnswer(invocation -> {
            int idx = calls.getAndIncrement();
            OnePassSCSqlGenStrategy.SemanticSql sql = new OnePassSCSqlGenStrategy.SemanticSql();
            sql.setSql(idx == 0 ? "SELECT bad" : "SELECT good");
            return sql;
        });

        LLMReq request = request();
        Text2SQLExemplar original = Text2SQLExemplar.builder().question("orig").build();
        List<Text2SQLExemplar> originalExemplars = Collections.singletonList(original);
        request.setDynamicExemplars(originalExemplars);

        com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp resp;
        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            resp = strategy.generate(request);
        }

        assertEquals(5, calls.get());
        assertEquals("SELECT good", resp.getSqlOutput());
        assertEquals(0.8, resp.getSqlRespMap().get("SELECT good").getSqlWeight(), 1e-6);
        assertEquals(0.2, resp.getSqlRespMap().get("SELECT bad").getSqlWeight(), 1e-6);
        assertEquals("SELECT good", resp.getSqlRespMap().keySet().iterator().next());
        assertEquals(originalExemplars, request.getDynamicExemplars());
    }

    @Test
    void appliesChatAppTemperatureOverrideWithoutMutatingSharedModelConfig() {
        PromptHelper helper = mock(PromptHelper.class);
        when(helper.getFewShotExemplars(any()))
                .thenReturn(Collections.singletonList(Collections.emptyList()));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        OnePassSCSqlGenStrategy.SemanticSql sql = new OnePassSCSqlGenStrategy.SemanticSql();
        sql.setSql("SELECT 1");
        when(extractor.generateSemanticSql(anyString())).thenReturn(sql);

        ChatModelConfig sharedConfig = ChatModelConfig.builder().temperature(0.0).build();
        LLMReq request = new LLMReq();
        request.setQueryText("question");
        request.setChatAppConfig(Collections.singletonMap(OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().prompt("{{exemplar}} {{question}} {{schema}} {{information}}")
                        .temperature(0.35).chatModelConfig(sharedConfig).build()));

        org.mockito.ArgumentCaptor<ChatModelConfig> configCaptor =
                org.mockito.ArgumentCaptor.forClass(ChatModelConfig.class);
        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            strategy.generate(request);
        }

        org.mockito.Mockito.verify(strategy).getChatLanguageModel(configCaptor.capture());
        assertEquals(0.35, configCaptor.getValue().getTemperature());
        assertEquals(0.0, sharedConfig.getTemperature());
    }

    private String captureRenderedPrompt(String promptTemplate) {
        PromptHelper helper = mock(PromptHelper.class);
        when(helper.getFewShotExemplars(any()))
                .thenReturn(Collections.singletonList(Collections.emptyList()));
        OnePassSCSqlGenStrategy strategy = strategy(helper);
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        OnePassSCSqlGenStrategy.SemanticSql sql = new OnePassSCSqlGenStrategy.SemanticSql();
        sql.setSql("SELECT 1");
        final String[] captured = new String[1];
        when(extractor.generateSemanticSql(anyString())).thenAnswer(invocation -> {
            captured[0] = invocation.getArgument(0);
            return sql;
        });

        LLMReq request = new LLMReq();
        request.setQueryText("今年以来访问次数最高的一天是哪一天");
        request.setChatAppConfig(Collections.singletonMap(OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().prompt(promptTemplate)
                        .chatModelConfig(ChatModelConfig.builder().build()).build()));

        try (MockedStatic<AiServices> services = mockStatic(AiServices.class)) {
            services.when(() -> AiServices.create(
                    eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                    any(ChatLanguageModel.class))).thenReturn(extractor);
            strategy.generate(request);
        }
        return captured[0];
    }

    private OnePassSCSqlGenStrategy strategy(PromptHelper helper) {
        OnePassSCSqlGenStrategy strategy = spy(new OnePassSCSqlGenStrategy());
        ReflectionTestUtils.setField(strategy, "promptHelper", helper);
        ReflectionTestUtils.setField(strategy, "parserConfig", mock(ParserConfig.class));
        doReturn(mock(ChatLanguageModel.class)).when(strategy).getChatLanguageModel(any());
        when(helper.buildSchemaStr(any())).thenReturn("schema");
        when(helper.buildSideInformation(any())).thenReturn("info");
        return strategy;
    }

    private LLMReq request() {
        LLMReq request = new LLMReq();
        request.setQueryText("question");
        request.setChatAppConfig(Collections.singletonMap(OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().prompt("{{exemplar}} {{question}} {{schema}} {{information}}")
                        .chatModelConfig(ChatModelConfig.builder().build()).build()));
        return request;
    }
}
