package com.tencent.supersonic.headless.chat.mapper;

import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapFilterTest {

    @Test
    void preservesLlmMatchedTwoCharacterElementsWithSubOneSimilarity() {
        ChatQueryContext context = newContext("2024年哪些公司的收入超过250亿？按从高到低排序。", 2L);
        List<SchemaElementMatch> matches = new ArrayList<>();
        matches.add(match(8L, 2L, "营收", "revenue", SchemaElementType.METRIC,
                "司的收", 0.93, true));
        matches.add(match(19L, 2L, "财年", "year_time", SchemaElementType.DIMENSION,
                "年哪些", 0.94, true));
        matches.add(match(2L, 2L, "财务", "finance", SchemaElementType.DATASET,
                "财务", 0.95, true));
        matches.add(match(5L, 2L, "年营业额", "annual_turnover", SchemaElementType.METRIC,
                "年哪些", 0.91, true));
        context.getMapInfo().getDataSetElementMatches().put(2L, matches);

        MapFilter.filter(context);

        Set<String> remaining = context.getMapInfo().getMatchedElements(2L).stream()
                .map(SchemaElementMatch::getWord)
                .collect(Collectors.toSet());
        assertEquals(Set.of("营收", "财年", "财务", "年营业额"), remaining);
    }

    @Test
    void stillFiltersNonLlmTwoCharacterFuzzyMatchesWhileKeepingExactMatches() {
        ChatQueryContext context = newContext("查询各部门的营收情况", 2L);
        List<SchemaElementMatch> matches = new ArrayList<>();
        matches.add(match(8L, 2L, "营收", "revenue", SchemaElementType.METRIC,
                "营收", 1.0, false));
        matches.add(match(9L, 2L, "利润", "profit", SchemaElementType.METRIC,
                "营收", 0.88, false));
        matches.add(match(19L, 2L, "财年", "year_time", SchemaElementType.DIMENSION,
                "情况", 0.85, false));
        matches.add(match(5L, 2L, "年营业额", "annual_turnover", SchemaElementType.METRIC,
                "营收", 0.90, false));
        context.getMapInfo().getDataSetElementMatches().put(2L, matches);

        MapFilter.filter(context);

        Set<String> remaining = context.getMapInfo().getMatchedElements(2L).stream()
                .map(SchemaElementMatch::getWord)
                .collect(Collectors.toSet());
        assertTrue(remaining.contains("营收"));
        assertEquals(Set.of("营收"), remaining);
    }

    private ChatQueryContext newContext(String queryText, Long dataSetId) {
        QueryNLReq req = new QueryNLReq();
        req.setQueryText(queryText);
        req.setDataSetIds(Set.of(dataSetId));
        return new ChatQueryContext(req);
    }

    private SchemaElementMatch match(Long id, Long dataSetId, String name, String bizName,
            SchemaElementType type, String detectWord, double similarity, boolean llmMatched) {
        SchemaElement element = SchemaElement.builder()
                .id(id)
                .dataSetId(dataSetId)
                .name(name)
                .bizName(bizName)
                .type(type)
                .build();
        return SchemaElementMatch.builder()
                .element(element)
                .word(name)
                .detectWord(detectWord)
                .similarity(similarity)
                .llmMatched(llmMatched)
                .build();
    }
}
