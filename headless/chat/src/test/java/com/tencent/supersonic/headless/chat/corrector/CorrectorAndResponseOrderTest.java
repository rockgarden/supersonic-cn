package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.llm.LLMResponseService;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMSqlResp;
import dev.langchain4j.model.input.Prompt;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CorrectorAndResponseOrderTest {

    @Test
    void physicalSqlCorrectorSkipsWhenQuerySqlIsBlank() {
        LLMPhysicalSqlCorrector corrector = new LLMPhysicalSqlCorrector();
        QueryNLReq req = new QueryNLReq();
        req.setQueryText("去年营收最高的是哪个公司");
        req.setText2SQLType(Text2SQLType.LLM_OR_RULE);
        req.setChatAppConfig(Collections.singletonMap(
                LLMPhysicalSqlCorrector.APP_KEY,
                ChatApp.builder().enable(true).prompt("p").chatModelConfig(new ChatModelConfig()).build()));
        ChatQueryContext ctx = new ChatQueryContext(req);
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.getSqlInfo().setCorrectedS2SQL("SELECT `公司名称` FROM `企业数据集`");
        // querySQL is intentionally null (before translation)

        assertDoesNotThrow(() -> corrector.doCorrect(ctx, parseInfo));
        assertNull(parseInfo.getSqlInfo().getCorrectedQuerySQL());
    }

    @Test
    void llmSqlCorrectorIncludesSideInfoCurrentDateInPrompt() throws Exception {
        LLMSqlCorrector corrector = new LLMSqlCorrector();
        QueryNLReq req = new QueryNLReq();
        req.setQueryText("去年营收最高的是哪个公司");
        ChatQueryContext ctx = new ChatQueryContext(req);
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.getSqlInfo().setCorrectedS2SQL("SELECT `公司名称` FROM `企业数据集` WHERE `财年` = 2025");

        Text2SQLExemplar exemplar = Text2SQLExemplar.builder()
                .dbSchema("Table=[企业数据集]")
                .sideInfo("CurrentDate=[2026-12-06], DomainTerms=[<核心用户>]")
                .build();

        Method method = LLMSqlCorrector.class.getDeclaredMethod(
                "generatePrompt", ChatQueryContext.class, SemanticParseInfo.class,
                String.class, Text2SQLExemplar.class);
        method.setAccessible(true);
        Prompt prompt = (Prompt) method.invoke(corrector, ctx, parseInfo, null, exemplar);

        assertTrue(prompt.text().contains("CurrentDate=[2026-12-06]"));
        assertTrue(prompt.text().contains("DomainTerms=[<核心用户>]"));
    }

    @Test
    void deduplicationPreservesVoteWinnerOrder() {
        LLMResponseService service = new LLMResponseService();
        Map<String, LLMSqlResp> ordered = new LinkedHashMap<>();
        String winner = "SELECT `公司名称` FROM `企业数据集` WHERE `财年` = 2025 LIMIT 1";
        String second = "SELECT `公司名称` FROM `企业数据集` WHERE `财年` >= '2025' AND `财年` <= '2025' LIMIT 1";
        String third = "SELECT `公司名称`, SUM(`营收`) FROM `企业数据集` WHERE `财年` >= '2025' AND `财年` < '2026' GROUP BY `公司名称` LIMIT 1";
        ordered.put(winner, new LLMSqlResp(0.333, Collections.emptyList()));
        ordered.put(second, new LLMSqlResp(0.333, Collections.emptyList()));
        ordered.put(third, new LLMSqlResp(0.333, Collections.emptyList()));

        LLMResp llmResp = new LLMResp();
        llmResp.setSqlOutput(winner);
        llmResp.setSqlRespMap(ordered);

        Map<String, LLMSqlResp> dedup = service.getDeduplicationSqlResp(1, llmResp);
        List<String> keys = new ArrayList<>(dedup.keySet());
        assertEquals(3, keys.size());
        assertEquals(winner, keys.get(0));
        assertEquals(second, keys.get(1));
        assertEquals(third, keys.get(2));
    }
}
