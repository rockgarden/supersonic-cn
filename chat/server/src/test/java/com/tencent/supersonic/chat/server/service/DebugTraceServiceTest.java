package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.api.pojo.response.QueryDebugTraceResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.agent.VisualConfig;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatDebugTraceDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatDebugTraceMapper;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.trace.TraceNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DebugTraceServiceTest {

    @Mock
    private ChatDebugTraceMapper chatDebugTraceMapper;
    @Mock
    private ChatManageService chatManageService;
    @Mock
    private AgentVersionPermissionService agentVersionPermissionService;

    @InjectMocks
    private DebugTraceService debugTraceService;

    private ChatQueryDO queryDO;

    @BeforeEach
    void setUp() {
        queryDO = new ChatQueryDO();
        queryDO.setQuestionId(100L);
        queryDO.setAgentId(7);
        queryDO.setUserName("alice");
        queryDO.setQueryText("sales last month");
    }

    @Test
    void ownerAndAdminCanReadWhileStrangerIsForbidden() {
        when(chatManageService.getChatQueryDO(100L)).thenReturn(queryDO);
        when(chatDebugTraceMapper.selectList(any())).thenReturn(List.of());

        User owner = new User(1L, "alice", "Alice", "", 0, null);
        QueryDebugTraceResp resp = debugTraceService.getDebugTrace(100L, owner);
        assertEquals(100L, resp.getQueryId());
        assertEquals("EMPTY", resp.getStatus());

        User superAdmin = new User(2L, "root", "Root", "", 1, null);
        assertDoesNotThrow(() -> debugTraceService.getDebugTrace(100L, superAdmin));

        User stranger = new User(3L, "bob", "Bob", "", 0, null);
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden"))
                .when(agentVersionPermissionService).requireAdmin(7, stranger);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> debugTraceService.getDebugTrace(100L, stranger));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void fallsBackToMemoryCacheWhenDbInsertThrows() {
        when(chatManageService.getChatQueryDO(100L)).thenReturn(queryDO);
        when(chatDebugTraceMapper.insert(any(ChatDebugTraceDO.class)))
                .thenThrow(new RuntimeException("Table does not exist"));
        when(chatDebugTraceMapper.selectList(any()))
                .thenThrow(new RuntimeException("Table does not exist"));

        TraceNode parseRoot = TraceNode.builder()
                .id("phase-parse")
                .stage("PARSE")
                .name("问答解析")
                .kind("PHASE")
                .status(TraceNode.TraceStatus.SUCCESS)
                .costMs(120L)
                .build();
        debugTraceService.savePhase(100L, "PARSE", parseRoot);

        User owner = new User(1L, "alice", "Alice", "", 0, null);
        QueryDebugTraceResp resp = debugTraceService.getDebugTrace(100L, owner);
        assertEquals(1, resp.getPhases().size());
        assertEquals(120L, resp.getTotalCostMs());
        assertEquals("SUCCESS", resp.getStatus());
    }

    @Test
    void trimsLlmPayloadsWhenExceedingSizeLimit() {
        TraceNode root = TraceNode.builder()
                .id("p1")
                .stage("PARSE")
                .name("parse")
                .status(TraceNode.TraceStatus.SUCCESS)
                .artifacts(new ArrayList<>(List.of(TraceNode.TraceArtifact.builder()
                        .title("Prompt")
                        .type("llm_io")
                        .data("x".repeat(DebugTraceService.MAX_TRACE_JSON_CHARS + 1000))
                        .build())))
                .build();

        String serialized = debugTraceService.serializeWithSizeLimit(root);
        assertTrue(serialized.length() < DebugTraceService.MAX_TRACE_JSON_CHARS);
        assertTrue(serialized.contains("omitted due to trace size limit"));
    }

    @Test
    void agentDebugEnabledFollowsUnifiedPrecedence() {
        Agent agent = new Agent();
        assertTrue(agent.isDebugEnabled());

        agent.setToolConfig("{\"debugMode\":false}");
        assertFalse(agent.isDebugEnabled());

        VisualConfig vc = new VisualConfig();
        vc.setShowDebugInfo(true);
        agent.setVisualConfig(vc);
        assertTrue(agent.isDebugEnabled());

        vc.setEnableSimpleMode(true);
        assertFalse(agent.isDebugEnabled());
    }
}
