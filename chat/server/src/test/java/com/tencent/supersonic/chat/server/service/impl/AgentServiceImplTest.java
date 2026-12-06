package com.tencent.supersonic.chat.server.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatAppConfigDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatAppConfigMapper;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.service.ChatModelService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AgentServiceImplTest {

    @Test
    public void convertUsesEmbeddedConfigWhenNoActiveVersionExists() throws Exception {
        ChatAppConfigMapper configMapper = Mockito.mock(ChatAppConfigMapper.class);
        when(configMapper.selectList(any())).thenReturn(Collections.emptyList());
        AgentServiceImpl service = newService(configMapper);

        Agent agent = convert(service, "embedded");

        ChatApp config = agent.getChatAppConfig().get("S2SQL_PARSER");
        assertEquals("embedded", config.getPrompt());
        assertEquals(Integer.valueOf(1), config.getChatModelId());
    }

    @Test
    public void convertOverlaysActiveChatAppVersion() throws Exception {
        ChatAppConfigDO active = new ChatAppConfigDO();
        active.setAppKey("S2SQL_PARSER");
        active.setStatus("active");
        active.setVersion(2);
        active.setPrompt("published");
        active.setChatModelId(22L);
        active.setEnable(false);
        ChatAppConfigMapper configMapper = Mockito.mock(ChatAppConfigMapper.class);
        when(configMapper.selectList(any())).thenReturn(List.of(active));
        AgentServiceImpl service = newService(configMapper);

        Agent agent = convert(service, "embedded");

        ChatApp config = agent.getChatAppConfig().get("S2SQL_PARSER");
        assertEquals("published", config.getPrompt());
        assertEquals(Integer.valueOf(22), config.getChatModelId());
        assertEquals(Integer.valueOf(2), config.getVersion());
        assertEquals("active", config.getStatus());
        assertFalse(config.isEnable());
        ArgumentCaptor<Wrapper<ChatAppConfigDO>> query =
                ArgumentCaptor.forClass(Wrapper.class);
        verify(configMapper).selectList(query.capture());
        assertTrue(query.getValue().getSqlSegment().contains("status"));
    }

    @Test
    public void convertOverlaysQueryPlannerVersionWithoutEnablingLegacyApps() throws Exception {
        ChatAppConfigDO activePlanner = new ChatAppConfigDO();
        activePlanner.setAppKey("QUERY_PLANNER");
        activePlanner.setStatus("active");
        activePlanner.setVersion(1);
        activePlanner.setPrompt(null);
        activePlanner.setChatModelId(15L);
        activePlanner.setEnable(true);
        activePlanner.setIntercept(true);
        ChatAppConfigMapper configMapper = Mockito.mock(ChatAppConfigMapper.class);
        when(configMapper.selectList(any())).thenReturn(List.of(activePlanner));
        AgentServiceImpl service = newService(configMapper);

        AgentDO agentDO = new AgentDO();
        agentDO.setId(8);
        agentDO.setChatModelConfig("{\"INTENT_ANALYSIS\":{\"enable\":false,\"intercept\":false},"
                + "\"QUERY_DECOMPOSE\":{\"enable\":false,\"chatModelId\":3}}");
        Method convert = AgentServiceImpl.class.getDeclaredMethod("convert", AgentDO.class);
        convert.setAccessible(true);
        Agent agent = (Agent) convert.invoke(service, agentDO);

        ChatApp planner = agent.getChatAppConfig().get("QUERY_PLANNER");
        assertTrue(planner.isEnable());
        assertEquals(Boolean.TRUE, planner.getIntercept());
        assertEquals(Integer.valueOf(15), planner.getChatModelId());
        assertFalse(agent.getChatAppConfig().get("INTENT_ANALYSIS").isEnable());
        assertFalse(agent.getChatAppConfig().get("QUERY_DECOMPOSE").isEnable());
    }

    @Test
    public void convertAppliesStepTemperatureOverrideWithoutMutatingChatModelConfig()
            throws Exception {
        ChatAppConfigDO active = new ChatAppConfigDO();
        active.setAppKey("S2SQL_PARSER");
        active.setStatus("active");
        active.setVersion(3);
        active.setPrompt("published");
        active.setChatModelId(22L);
        active.setEnable(true);
        active.setTemperature(0.4);
        active.setSelfConsistencyNumber(3);

        ChatAppConfigMapper configMapper = Mockito.mock(ChatAppConfigMapper.class);
        when(configMapper.selectList(any())).thenReturn(List.of(active));

        com.tencent.supersonic.common.pojo.ChatModelConfig sharedModelConfig =
                com.tencent.supersonic.common.pojo.ChatModelConfig.builder().temperature(0.0)
                        .build();
        com.tencent.supersonic.common.config.ChatModel chatModel =
                new com.tencent.supersonic.common.config.ChatModel();
        chatModel.setId(22);
        chatModel.setConfig(sharedModelConfig);
        ChatModelService chatModelService = Mockito.mock(ChatModelService.class);
        when(chatModelService.getChatModel(22)).thenReturn(chatModel);

        AgentServiceImpl service = newService(configMapper);
        setField(service, "chatModelService", chatModelService);

        Agent agent = convert(service, "embedded");

        ChatApp config = agent.getChatAppConfig().get("S2SQL_PARSER");
        assertEquals(0.4, config.getTemperature());
        assertEquals(3, config.getSelfConsistencyNumber());
        assertEquals(0.4, config.getChatModelConfig().getTemperature());
        assertEquals(0.0, sharedModelConfig.getTemperature());
    }

    private AgentServiceImpl newService(ChatAppConfigMapper configMapper) throws Exception {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatAppConfigDO.class);
        AgentServiceImpl service = new AgentServiceImpl();
        setField(service, "chatAppConfigMapper", configMapper);
        setField(service, "chatModelService", Mockito.mock(ChatModelService.class));
        return service;
    }

    private Agent convert(AgentServiceImpl service, String prompt) throws Exception {
        AgentDO agentDO = new AgentDO();
        agentDO.setId(7);
        agentDO.setChatModelConfig("{\"S2SQL_PARSER\":{\"name\":\"Parser\","
                + "\"description\":\"description\",\"prompt\":\"" + prompt
                + "\",\"enable\":true,\"chatModelId\":1}}");
        Method convert = AgentServiceImpl.class.getDeclaredMethod("convert", AgentDO.class);
        convert.setAccessible(true);
        return (Agent) convert.invoke(service, agentDO);
    }

    private void setField(Object target, String name, Object value) throws Exception {
        Field field = AgentServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
