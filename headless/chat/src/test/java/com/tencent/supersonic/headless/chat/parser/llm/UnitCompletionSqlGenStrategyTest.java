package com.tencent.supersonic.headless.chat.parser.llm;

import com.alibaba.fastjson2.JSON;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UnitCompletionSqlGenStrategyTest {

    @Test
    void skipsLlmWhenOnlyCategoryOrAlreadyPopulatedNumberFieldsExist() {
        AtomicInteger llmCalls = new AtomicInteger();
        UnitCompletionSqlGenStrategy strategy = new UnitCompletionSqlGenStrategy() {
            @Override
            protected ChatLanguageModel getChatLanguageModel(
                    com.tencent.supersonic.common.pojo.ChatModelConfig chatModelConfig) {
                llmCalls.incrementAndGet();
                return mock(ChatLanguageModel.class);
            }
        };

        List<Map<String, Object>> fields = new ArrayList<>();
        fields.add(field("1", "department", "部门", "CATEGORY", null));
        fields.add(field("6", "profit", "总利润", "NUMBER", "万元"));

        List<Map<String, Object>> result = strategy.completeFieldUnits(fields);
        assertEquals(0, llmCalls.get());
        assertNull(result.get(0).get("unit"));
        assertEquals("万元", result.get(1).get("unit"));
    }

    @Test
    void cachesInferredUnitByModelAndFieldAndAvoidsCrossModelCollision() {
        AtomicInteger llmCalls = new AtomicInteger();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(anyList())).thenAnswer(invocation -> {
            int call = llmCalls.incrementAndGet();
            String unit = call == 1 ? "万元" : "元";
            return Response.from(AiMessage.from("[{\"name\":\"利润\",\"unit\":\"" + unit + "\"}]"));
        });

        UnitCompletionSqlGenStrategy strategy = new UnitCompletionSqlGenStrategy() {
            @Override
            protected ChatLanguageModel getChatLanguageModel(
                    com.tencent.supersonic.common.pojo.ChatModelConfig chatModelConfig) {
                return mockModel;
            }
        };
        strategy.clearCache();

        List<Map<String, Object>> model6First = new ArrayList<>();
        model6First.add(field("6", "profit", "利润", "NUMBER", null));
        strategy.completeFieldUnits(model6First);
        assertEquals("万元", model6First.get(0).get("unit"));
        assertEquals(1, llmCalls.get());

        // 同模型同名指标二次查询直接命中缓存，不再调 LLM
        List<Map<String, Object>> model6Second = new ArrayList<>();
        model6Second.add(field("6", "profit", "利润", "NUMBER", null));
        strategy.completeFieldUnits(model6Second);
        assertEquals("万元", model6Second.get(0).get("unit"));
        assertEquals(1, llmCalls.get());

        // 不同模型同名指标不串缓存
        List<Map<String, Object>> model9First = new ArrayList<>();
        model9First.add(field("9", "profit", "利润", "NUMBER", null));
        strategy.completeFieldUnits(model9First);
        assertEquals("元", model9First.get(0).get("unit"));
        assertEquals(2, llmCalls.get());
    }

    @Test
    void buildSchemaJsonProducesValidJson() {
        UnitCompletionSqlGenStrategy strategy = new UnitCompletionSqlGenStrategy();
        List<Map<String, Object>> fields = new ArrayList<>();
        fields.add(field("6", "profit", "总利润", "NUMBER", null));
        fields.add(field("7", "singer_count", "歌手数", "NUMBER", null));
        String json = strategy.buildSchemaJson(fields);
        List<?> parsed = JSON.parseArray(json);
        assertNotNull(parsed);
        assertEquals(2, parsed.size());
    }

    @Test
    void infersExplicitUnitFromMetricBizNameDeterministicallyWithoutCallingLlm() {
        AtomicInteger llmCalls = new AtomicInteger();
        UnitCompletionSqlGenStrategy strategy = new UnitCompletionSqlGenStrategy() {
            @Override
            protected ChatLanguageModel getChatLanguageModel(
                    com.tencent.supersonic.common.pojo.ChatModelConfig chatModelConfig) {
                llmCalls.incrementAndGet();
                return mock(ChatLanguageModel.class);
            }
        };
        strategy.clearCache();

        Map<String, Object> stayCol = field("3", "总停留时长", "总停留时长", "NUMBER", null);
        stayCol.put("metricBizName", "stay_hours");
        Map<String, Object> latencyCol = field("4", "cost_ms", "平均耗时", "NUMBER", null);
        Map<String, Object> enStayCol = field("5", "stay_hours", "Total Stay", "NUMBER", null);

        List<Map<String, Object>> fields = new ArrayList<>();
        fields.add(stayCol);
        fields.add(latencyCol);
        fields.add(enStayCol);

        List<Map<String, Object>> result = strategy.completeFieldUnits(fields);
        assertEquals(0, llmCalls.get());
        assertEquals("小时", result.get(0).get("unit"));
        assertEquals("毫秒", result.get(1).get("unit"));
        assertEquals("hours", result.get(2).get("unit"));

        // Ambiguous suffixes like _min (minimum) or _hr (HR) must NOT be misclassified deterministically
        assertNull(UnitCompletionSqlGenStrategy.inferDeterministicUnit(
                field("6", "price_min", "最低价格", "NUMBER", null)));
        assertNull(UnitCompletionSqlGenStrategy.inferDeterministicUnit(
                field("7", "count_hr", "HR人数", "NUMBER", null)));
    }

    @Test
    void respectsAgentConfigSkipsInvalidModelAndDoesNotMutateModelConfig() {
        AtomicInteger llmCalls = new AtomicInteger();
        AtomicReference<ChatModelConfig> receivedConfig = new AtomicReference<>();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(anyList())).thenReturn(
                Response.from(AiMessage.from("[{\"name\":\"营收\",\"unit\":\"亿元\"}]")));

        UnitCompletionSqlGenStrategy strategy = new UnitCompletionSqlGenStrategy() {
            @Override
            protected ChatLanguageModel getChatLanguageModel(ChatModelConfig chatModelConfig) {
                llmCalls.incrementAndGet();
                receivedConfig.set(chatModelConfig);
                return mockModel;
            }
        };
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_FORMAT_JSON_TYPE))
                .thenReturn("json_object");
        ReflectionTestUtils.setField(strategy, "parserConfig", parserConfig);
        strategy.clearCache();

        // 1. Agent disabled -> skips LLM, still runs 0ms deterministic unit inference
        ChatApp disabledApp = ChatApp.builder().enable(false).build();
        List<Map<String, Object>> disabledFields = new ArrayList<>();
        disabledFields.add(field("2", "stay_hours", "停留时长", "NUMBER", null));
        disabledFields.add(field("2", "revenue", "营收", "NUMBER", null));
        strategy.completeFieldUnits(disabledFields, disabledApp);
        assertEquals(0, llmCalls.get());
        assertEquals("小时", disabledFields.get(0).get("unit"));
        assertNull(disabledFields.get(1).get("unit"));

        // 2. Agent enabled without valid model config -> skips LLM (no fallback to DEMO_CHAT_MODEL)
        ChatApp incompleteApp = ChatApp.builder().enable(true).chatModelConfig(null).build();
        List<Map<String, Object>> incompleteFields = new ArrayList<>();
        incompleteFields.add(field("2", "revenue", "营收", "NUMBER", null));
        strategy.completeFieldUnits(incompleteFields, incompleteApp);
        assertEquals(0, llmCalls.get());
        assertNull(incompleteFields.get(0).get("unit"));

        // 3. Agent enabled with valid model config -> invokes LLM with copied config (no mutation)
        ChatModelConfig originalConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000/v1")
                .modelName("qwen-plus")
                .jsonFormat(false)
                .build();
        ChatApp validApp = ChatApp.builder().enable(true).chatModelConfig(originalConfig).build();
        List<Map<String, Object>> validFields = new ArrayList<>();
        validFields.add(field("2", "revenue", "营收", "NUMBER", null));
        strategy.completeFieldUnits(validFields, validApp);
        assertEquals(1, llmCalls.get());
        assertEquals("亿元", validFields.get(0).get("unit"));
        assertNotNull(receivedConfig.get());
        assertNotSame(originalConfig, receivedConfig.get());
        assertTrue(Boolean.TRUE.equals(receivedConfig.get().getJsonFormat()));
        assertFalse(Boolean.TRUE.equals(originalConfig.getJsonFormat()));
    }

    private static Map<String, Object> field(String modelId, String bizName, String name,
            String showType, String unit) {
        Map<String, Object> map = new HashMap<>();
        map.put("modelId", modelId);
        map.put("bizName", bizName);
        map.put("name", name);
        map.put("showType", showType);
        map.put("unit", unit);
        return map;
    }
}
