package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.service.ExemplarService;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_FEW_SHOT_NUMBER;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_SELF_CONSISTENCY_NUMBER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PromptHelperTest {

    @Test
    void clampsNonPositiveSelfConsistencyNumberToAtLeastOne() {
        PromptHelper helper = promptHelper("10", "3", "0");
        LLMReq req = new LLMReq();
        req.setQueryText("test");

        List<List<Text2SQLExemplar>> result = helper.getFewShotExemplars(req);
        assertEquals(1, result.size());
    }

    @Test
    void prefersAgentSelfConsistencyOverrideOverGlobalConfig() {
        PromptHelper helper = promptHelper("10", "0", "1");
        LLMReq req = new LLMReq();
        req.setQueryText("test");
        req.setChatAppConfig(Collections.singletonMap(
                OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().selfConsistencyNumber(4).build()));

        List<List<Text2SQLExemplar>> result = helper.getFewShotExemplars(req);
        assertEquals(4, result.size());
    }

    @Test
    void fallsBackToGlobalSelfConsistencyWhenAgentOverrideIsNullOrNonPositive() {
        PromptHelper helper = promptHelper("10", "0", "3");
        LLMReq req = new LLMReq();
        req.setQueryText("test");
        req.setChatAppConfig(Collections.singletonMap(
                OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().selfConsistencyNumber(null).build()));

        assertEquals(3, helper.getFewShotExemplars(req).size());

        req.setChatAppConfig(Collections.singletonMap(
                OnePassSCSqlGenStrategy.APP_KEY,
                ChatApp.builder().selfConsistencyNumber(0).build()));

        assertEquals(3, helper.getFewShotExemplars(req).size());
    }

    @Test
    void handlesZeroFewShotNumberWithoutThrowing() {
        PromptHelper helper = promptHelper("10", "0", "3");
        LLMReq req = new LLMReq();
        req.setQueryText("test");
        req.setDynamicExemplars(Collections.singletonList(exemplar("q1", 0.9)));

        List<List<Text2SQLExemplar>> result = helper.getFewShotExemplars(req);
        assertEquals(3, result.size());
        result.forEach(list -> assertTrue(list.isEmpty()));
    }

    @Test
    void alwaysIncludesMostSimilarExemplarEvenAfterShuffle() {
        PromptHelper helper = promptHelper("10", "2", "20");
        Text2SQLExemplar best = exemplar("best", 0.95);
        List<Text2SQLExemplar> pool = new ArrayList<>(Arrays.asList(
                exemplar("q1", 0.72),
                exemplar("q2", 0.76),
                best,
                exemplar("q3", 0.80),
                exemplar("q4", 0.85),
                exemplar("q5", 0.88)));

        LLMReq req = new LLMReq();
        req.setQueryText("test");
        req.setDynamicExemplars(pool);

        List<List<Text2SQLExemplar>> result = helper.getFewShotExemplars(req);
        assertEquals(20, result.size());
        for (List<Text2SQLExemplar> sampled : result) {
            assertEquals(2, sampled.size());
            assertTrue(sampled.contains(best), "Expected most similar exemplar in every sample");
        }
    }

    private PromptHelper promptHelper(String recallNum, String fewShotNum, String scNum) {
        PromptHelper helper = new PromptHelper();
        ParserConfig config = mock(ParserConfig.class);
        when(config.getParameterValue(PARSER_EXEMPLAR_RECALL_NUMBER)).thenReturn(recallNum);
        when(config.getParameterValue(PARSER_FEW_SHOT_NUMBER)).thenReturn(fewShotNum);
        when(config.getParameterValue(PARSER_SELF_CONSISTENCY_NUMBER)).thenReturn(scNum);
        ExemplarService exemplarService = mock(ExemplarService.class);
        when(exemplarService.recallExemplars(anyString(), anyInt()))
                .thenReturn(new ArrayList<>());
        ReflectionTestUtils.setField(helper, "parserConfig", config);
        ReflectionTestUtils.setField(helper, "exemplarService", exemplarService);
        return helper;
    }

    private Text2SQLExemplar exemplar(String question, double similarity) {
        Text2SQLExemplar exemplar = Text2SQLExemplar.builder().question(question).build();
        exemplar.setSimilarity(similarity);
        return exemplar;
    }
}
