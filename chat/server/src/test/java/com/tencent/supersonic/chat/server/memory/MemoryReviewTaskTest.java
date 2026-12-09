package com.tencent.supersonic.chat.server.memory;

import com.tencent.supersonic.chat.api.pojo.enums.MemoryReviewResult;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryStatus;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryFilter;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryUpdateReq;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.prompt.SchemaLanguageDetector;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MemoryReviewTaskTest {

    @Test
    void supportsManagedPlaceholderTemplateAndLegacyPercentSTemplate() {
        MemoryReviewTask task = new MemoryReviewTask();
        ChatMemory memory = ChatMemory.builder()
                .question("昨天总访问次数")
                .dbSchema("Table=[visits]")
                .sideInfo("CurrentDate=[2026-12-05]")
                .s2sql("SELECT SUM(pv) FROM visits")
                .build();

        // Managed {{...}} template via PromptRegistry
        Prompt managed = task.createPrompt(memory, null);
        assertTrue(managed.text().contains("昨天总访问次数"));
        assertTrue(managed.text().contains("Table=[visits]"));
        assertTrue(managed.text().contains("SELECT SUM(pv) FROM visits"));
        assertFalse(managed.text().contains("{{question}}"));

        // Legacy DB prompt with %s positional placeholders
        String legacy = "#Q: %s\n#S: %s\n#I: %s\n#SQL: %s";
        Prompt legacyPrompt = task.createPrompt(memory, legacy);
        assertTrue(legacyPrompt.text().contains("#Q: 昨天总访问次数"));
        assertTrue(legacyPrompt.text().contains("#SQL: SELECT SUM(pv) FROM visits"));
    }

    @Test
    void enrichesSideInfoWithDeterministicDateAnchorsWithoutMutatingMemory() {
        MemoryReviewTask task = new MemoryReviewTask();
        ChatMemory memory = ChatMemory.builder()
                .question("近10天按部门统计访问次数")
                .dbSchema("Table=[超音数数据集]")
                .sideInfo("CurrentDate=[2026-12-08]")
                .s2sql("SELECT `部门`, SUM(`访问次数`) FROM `超音数数据集` GROUP BY `部门`")
                .build();

        Prompt rendered = task.createPrompt(memory, null);
        assertTrue(rendered.text().contains("Last15Days=[2026-11-24~2026-12-08]"));
        assertTrue(rendered.text().contains("Last10Days=[2026-11-29~2026-12-08]"));
        assertTrue(rendered.text().contains("Yesterday=[2026-12-07]"));
        assertTrue(rendered.text().contains("LastYear=[2025-01-01~2025-12-31]"));
        // Original ChatMemory.sideInfo must remain untouched
        assertEquals("CurrentDate=[2026-12-08]", memory.getSideInfo());

        assertEquals("NoDateInfo",
                MemoryReviewTask.enrichSideInfoWithDateAnchors("NoDateInfo", "近15天"));
        assertEquals("", MemoryReviewTask.enrichSideInfoWithDateAnchors(null, "近15天"));
    }

    @Test
    void parsesStandardParenthesizedMultilineJsonAndThinkResponses() {
        MemoryReviewTask.ReviewOutcome standard =
                MemoryReviewTask.parseReviewResponse("opinion=POSITIVE,comment=指标与聚合逻辑正确");
        assertNotNull(standard);
        assertEquals(MemoryReviewResult.POSITIVE, standard.getOpinion());
        assertEquals("指标与聚合逻辑正确", standard.getComment());

        MemoryReviewTask.ReviewOutcome parenthesized =
                MemoryReviewTask.parseReviewResponse("opinion=(POSITIVE),comment=(SQL正确无误)");
        assertNotNull(parenthesized);
        assertEquals(MemoryReviewResult.POSITIVE, parenthesized.getOpinion());
        assertEquals("SQL正确无误", parenthesized.getComment());

        MemoryReviewTask.ReviewOutcome multilineChineseComma = MemoryReviewTask.parseReviewResponse(
                "<think>先检查字段和分组</think>\nopinion=NEGATIVE，\ncomment=缺少按部门分组");
        assertNotNull(multilineChineseComma);
        assertEquals(MemoryReviewResult.NEGATIVE, multilineChineseComma.getOpinion());
        assertEquals("缺少按部门分组", multilineChineseComma.getComment());

        MemoryReviewTask.ReviewOutcome jsonFenced = MemoryReviewTask.parseReviewResponse(
                "```json\n{\"opinion\": \"POSITIVE\", \"comment\": \"SQL matches schema\"}\n```");
        assertNotNull(jsonFenced);
        assertEquals(MemoryReviewResult.POSITIVE, jsonFenced.getOpinion());
        assertEquals("SQL matches schema", jsonFenced.getComment());

        assertNull(MemoryReviewTask.parseReviewResponse("无法判断是否正确"));
        assertNull(MemoryReviewTask.parseReviewResponse(""));
    }

    @Test
    void detectsChineseSchemaDespiteEnglishBoilerplate() {
        MemoryReviewTask task = new MemoryReviewTask();
        ChatMemory cnMemory = ChatMemory.builder()
                .question("昨天各部门销售额")
                .dbSchema("DatabaseType=[mysql], DatabaseVersion=[8.0], Table=[销售表], "
                        + "PartitionTimeField=[日期 FORMAT 'yyyy-MM-dd'], PrimaryKeyField=[id], "
                        + "Metrics=[<销售额 ALIAS 'GMV' FORMAT 'DECIMAL' AGGREGATE 'SUM'>], "
                        + "Dimensions=[<部门 DATATYPE 'varchar'>], Values=[]")
                .build();
        assertEquals(SchemaLanguageDetector.PROFILE_ZH_CN, task.detectProfileForMemory(cnMemory));

        ChatMemory enMemory = ChatMemory.builder()
                .question("daily revenue by region")
                .dbSchema("DatabaseType=[mysql], DatabaseVersion=[8.0], Table=[sales], "
                        + "PartitionTimeField=[dt FORMAT 'yyyy-MM-dd'], PrimaryKeyField=[id], "
                        + "Metrics=[<revenue AGGREGATE 'SUM'>], "
                        + "Dimensions=[<region DATATYPE 'varchar'>], Values=[]")
                .build();
        assertEquals(SchemaLanguageDetector.PROFILE_EN_US, task.detectProfileForMemory(enMemory));
    }

    @Test
    void skipsAgentWhenMemoryReviewModelIsUnconfigured() {
        AgentService agentService = mock(AgentService.class);
        MemoryService memoryService = mock(MemoryService.class);
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);

        MemoryReviewTask task = new MemoryReviewTask() {
            @Override
            protected ChatLanguageModel getChatModel(ChatModelConfig modelConfig) {
                return mockModel;
            }
        };
        ReflectionTestUtils.setField(task, "agentService", agentService);
        ReflectionTestUtils.setField(task, "memoryService", memoryService);

        Agent agent = new Agent();
        agent.setId(1);
        agent.setChatAppConfig(Map.of(MemoryReviewTask.APP_KEY,
                ChatApp.builder().enable(true).chatModelId(null).chatModelConfig(null).build()));
        when(agentService.getAgents()).thenReturn(List.of(agent));

        task.runReviewCycle();

        verify(memoryService, never()).getMemories(any());
        verify(mockModel, never()).generate(any(ChatMessage.class));
    }

    @Test
    void reviewsOnlyPendingUnreviewedMemoriesAndUpdatesStatusCorrectly() {
        AgentService agentService = mock(AgentService.class);
        MemoryService memoryService = mock(MemoryService.class);
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);

        ChatModelConfig configuredModel = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost:8000/v1")
                .modelName("test-model").temperature(0.1).build();

        final ChatModelConfig[] capturedModelConfig = new ChatModelConfig[1];
        MemoryReviewTask task = new MemoryReviewTask() {
            @Override
            protected ChatLanguageModel getChatModel(ChatModelConfig modelConfig) {
                capturedModelConfig[0] = modelConfig;
                return mockModel;
            }
        };
        ReflectionTestUtils.setField(task, "agentService", agentService);
        ReflectionTestUtils.setField(task, "memoryService", memoryService);

        Agent agent = new Agent();
        agent.setId(2);
        agent.setChatAppConfig(Map.of(MemoryReviewTask.APP_KEY,
                ChatApp.builder().enable(true).chatModelId(10)
                        .chatModelConfig(configuredModel).build()));
        when(agentService.getAgents()).thenReturn(List.of(agent));

        ChatMemory pendingPositive = ChatMemory.builder()
                .id(101L).agentId(2).status(MemoryStatus.PENDING)
                .question("昨天销售额").dbSchema("Table=[销售表]")
                .s2sql("SELECT SUM(销售额) FROM 销售表").createdAt(new Date(0)).build();
        ChatMemory disabledUnreviewed = ChatMemory.builder()
                .id(102L).agentId(2).status(MemoryStatus.DISABLED)
                .question("已禁用记忆").dbSchema("Table=[销售表]")
                .s2sql("SELECT 1").createdAt(new Date(0)).build();
        ChatMemory pendingNegative = ChatMemory.builder()
                .id(103L).agentId(2).status(MemoryStatus.PENDING)
                .question("按部门统计访问量").dbSchema("Table=[销售表]")
                .s2sql("SELECT SUM(销售额) FROM 销售表").createdAt(new Date(0)).build();

        when(memoryService.getMemories(any(ChatMemoryFilter.class)))
                .thenReturn(List.of(pendingPositive, disabledUnreviewed, pendingNegative));
        when(mockModel.generate(any(ChatMessage.class)))
                .thenReturn(Response.from(AiMessage.from("opinion=(POSITIVE),comment=(SQL正确)")))
                .thenReturn(Response.from(AiMessage.from("opinion=NEGATIVE,comment=指标与问题不符")));

        task.runReviewCycle();

        // Verifies configured model (with temperature) is used directly
        assertEquals(configuredModel, capturedModelConfig[0]);

        // Verifies DB filter enforces PENDING + unreviewedOnly + cooldown + limit
        ArgumentCaptor<ChatMemoryFilter> filterCaptor =
                ArgumentCaptor.forClass(ChatMemoryFilter.class);
        verify(memoryService).getMemories(filterCaptor.capture());
        ChatMemoryFilter filter = filterCaptor.getValue();
        assertEquals(2, filter.getAgentId());
        assertEquals(MemoryStatus.PENDING, filter.getStatus());
        assertEquals(Boolean.TRUE, filter.getUnreviewedOnly());
        assertNotNull(filter.getCreatedBefore());
        assertTrue(filter.getLimit() > 0);

        // Only the 2 PENDING memories are sent to LLM (DISABLED memory is skipped)
        verify(mockModel, times(2)).generate(any(ChatMessage.class));

        ArgumentCaptor<ChatMemoryUpdateReq> updateCaptor =
                ArgumentCaptor.forClass(ChatMemoryUpdateReq.class);
        verify(memoryService, times(2)).updateMemory(updateCaptor.capture(), any(User.class));
        List<ChatMemoryUpdateReq> updates = updateCaptor.getAllValues();

        assertEquals(101L, updates.get(0).getId());
        assertEquals(MemoryStatus.ENABLED, updates.get(0).getStatus());
        assertEquals(MemoryReviewResult.POSITIVE, updates.get(0).getLlmReviewRet());
        assertEquals("SQL正确", updates.get(0).getLlmReviewCmt());

        assertEquals(103L, updates.get(1).getId());
        assertEquals(MemoryStatus.PENDING, updates.get(1).getStatus());
        assertEquals(MemoryReviewResult.NEGATIVE, updates.get(1).getLlmReviewRet());
        assertEquals("指标与问题不符", updates.get(1).getLlmReviewCmt());
    }

    @Test
    void appliesBackoffOnUnparseableResponseToAvoidInfiniteRetries() {
        AgentService agentService = mock(AgentService.class);
        MemoryService memoryService = mock(MemoryService.class);
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);

        MemoryReviewTask task = new MemoryReviewTask() {
            @Override
            protected ChatLanguageModel getChatModel(ChatModelConfig modelConfig) {
                return mockModel;
            }
        };
        ReflectionTestUtils.setField(task, "agentService", agentService);
        ReflectionTestUtils.setField(task, "memoryService", memoryService);

        Agent agent = new Agent();
        agent.setId(3);
        agent.setChatAppConfig(Map.of(MemoryReviewTask.APP_KEY,
                ChatApp.builder().enable(true).chatModelConfig(ChatModelConfig.builder()
                        .provider("OPEN_AI").baseUrl("http://localhost:8000/v1")
                        .modelName("test-model").build()).build()));
        when(agentService.getAgents()).thenReturn(List.of(agent));

        ChatMemory badMemory = ChatMemory.builder()
                .id(201L).agentId(3).status(MemoryStatus.PENDING)
                .question("测试问题").dbSchema("Table=[t]").s2sql("SELECT 1")
                .createdAt(new Date(0)).build();
        when(memoryService.getMemories(any(ChatMemoryFilter.class)))
                .thenReturn(Collections.singletonList(badMemory));
        when(mockModel.generate(any(ChatMessage.class)))
                .thenReturn(Response.from(AiMessage.from("invalid output without fields")));

        // First cycle invokes LLM and records failure with backoff
        task.runReviewCycle();
        // Immediate second cycle skips due to backoff (no hot-looping every 60s)
        task.runReviewCycle();

        verify(mockModel, times(1)).generate(any(ChatMessage.class));
        verify(memoryService, never()).updateMemory(any(), any());
    }
}
