package com.tencent.supersonic.headless.chat.parser.llm;

import com.alibaba.fastjson2.JSON;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
