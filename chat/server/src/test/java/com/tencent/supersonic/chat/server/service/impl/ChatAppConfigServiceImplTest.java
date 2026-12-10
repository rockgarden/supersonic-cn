package com.tencent.supersonic.chat.server.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.tencent.supersonic.chat.server.persistence.dataobject.AgentDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatAppConfigDO;
import com.tencent.supersonic.chat.server.persistence.mapper.AgentDOMapper;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatAppConfigMapper;
import com.tencent.supersonic.chat.server.pojo.ChatAppVersionDraft;
import com.tencent.supersonic.chat.server.service.AgentVersionPermissionService;
import com.tencent.supersonic.common.pojo.User;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

public class ChatAppConfigServiceImplTest {

    private final ChatAppConfigMapper configMapper = Mockito.mock(ChatAppConfigMapper.class);
    private final AgentDOMapper agentMapper = Mockito.mock(AgentDOMapper.class);
    private final AgentVersionPermissionService permissionService =
            Mockito.mock(AgentVersionPermissionService.class);
    private final ChatAppConfigServiceImpl service = new ChatAppConfigServiceImpl();
    private final User user = new User();

    @BeforeEach
    public void setUp() throws Exception {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), ChatAppConfigDO.class);
        inject("chatAppConfigMapper", configMapper);
        inject("agentDOMapper", agentMapper);
        inject("permissionService", permissionService);
        user.setName("editor");
        doNothing().when(permissionService).requireAdmin(7, user);
        when(agentMapper.selectByIdForUpdate(7)).thenReturn(new AgentDO());
    }

    @Test
    public void saveDraftPersistsOnlyTheChatAppVersion() {
        when(configMapper.selectOne(any())).thenReturn(null);
        ChatAppVersionDraft draft = draft();

        service.saveDraft(draft, user);

        ArgumentCaptor<ChatAppConfigDO> saved = ArgumentCaptor.forClass(ChatAppConfigDO.class);
        verify(configMapper).insert(saved.capture());
        assertEquals(7L, saved.getValue().getAgentId().longValue());
        assertEquals("S2SQL_PARSER", saved.getValue().getAppKey());
        assertEquals(Integer.valueOf(1), saved.getValue().getVersion());
        assertEquals("draft", saved.getValue().getStatus());
        verify(agentMapper).selectByIdForUpdate(7);
        verify(agentMapper, never()).update(any(), any());
    }

    @Test
    public void saveDraftCannotOverwriteArchivedVersion() {
        ChatAppConfigDO archived = new ChatAppConfigDO();
        archived.setStatus("archived");
        when(configMapper.selectOne(any())).thenReturn(archived);

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> service.saveDraft(draft(), user));

        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
        verify(configMapper, never()).insert(any(ChatAppConfigDO.class));
        verify(configMapper, never()).updateById(any(ChatAppConfigDO.class));
    }

    @Test
    public void publishDoesNotWriteTheAgentMainRow() {
        when(agentMapper.selectByIdForUpdate(7)).thenReturn(new AgentDO());
        ChatAppConfigDO draft = version(1, "draft", "prompt", 3L, true);
        draft.setId(5L);
        when(configMapper.selectOne(any())).thenReturn(draft).thenReturn(null);

        assertTrue(service.publish(7, "S2SQL_PARSER", 1, user));

        verify(configMapper, org.mockito.Mockito.times(2)).update(any(), any());
        verify(agentMapper, never()).update(any(), any());
    }

    @Test
    public void saveDraftSkipsInsertWhenContentMatchesActive() {
        ChatAppConfigDO active = version(1, "active", "prompt", 3L, true, true);
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        ChatAppConfigDO result = service.saveDraft(draft(), user);

        assertEquals("active", result.getStatus());
        assertEquals(Integer.valueOf(1), result.getVersion());
        verify(configMapper, never()).insert(Mockito.<ChatAppConfigDO>any());
        verify(configMapper, never()).updateById(Mockito.<ChatAppConfigDO>any());
    }

    @Test
    public void saveDraftInsertsWhenContentDiffersFromActive() {
        ChatAppConfigDO active = version(1, "active", "old prompt", 3L, true);
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        ChatAppConfigDO result = service.saveDraft(draft(), user);

        assertEquals("draft", result.getStatus());
        assertEquals(Integer.valueOf(1), result.getVersion());
        verify(configMapper).insert(Mockito.<ChatAppConfigDO>any());
        verify(configMapper, never()).updateById(Mockito.<ChatAppConfigDO>any());
    }

    @Test
    public void publishSkipsWhenContentMatchesActive() {
        ChatAppConfigDO target = version(2, "draft", "prompt", 3L, true, true);
        target.setId(11L);
        ChatAppConfigDO active = version(1, "active", "prompt", 3L, true, true);
        when(configMapper.selectOne(any())).thenReturn(target).thenReturn(active);

        assertFalse(service.publish(7, "S2SQL_PARSER", 2, user));

        verify(configMapper, never()).update(any(), any());
        assertEquals("draft", target.getStatus());
    }

    @Test
    public void publishActivatesWhenContentDiffersFromActive() {
        ChatAppConfigDO target = version(2, "draft", "new prompt", 3L, true);
        target.setId(11L);
        ChatAppConfigDO active = version(1, "active", "prompt", 3L, true);
        when(configMapper.selectOne(any())).thenReturn(target).thenReturn(active);

        assertTrue(service.publish(7, "S2SQL_PARSER", 2, user));

        verify(configMapper, org.mockito.Mockito.times(2)).update(any(), any());
    }

    @Test
    public void saveDraftInsertsWhenInterceptDiffersFromActive() {
        ChatAppConfigDO active = version(1, "active", "prompt", 3L, true, false);
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        ChatAppConfigDO result = service.saveDraft(draft(), user);

        assertEquals("draft", result.getStatus());
        verify(configMapper).insert(Mockito.<ChatAppConfigDO>any());
    }

    @Test
    public void saveDraftInsertsWhenTemperatureDiffersAndRejectsOutOfRange() {
        ChatAppConfigDO active = version(1, "active", "prompt", 3L, true, true);
        active.setTemperature(null);
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        ChatAppVersionDraft changed = draft();
        changed.setTemperature(0.3);
        ChatAppConfigDO result = service.saveDraft(changed, user);

        assertEquals("draft", result.getStatus());
        assertEquals(0.3, result.getTemperature());
        verify(configMapper).insert(Mockito.<ChatAppConfigDO>any());

        ChatAppVersionDraft invalid = draft();
        invalid.setTemperature(2.5);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.saveDraft(invalid, user));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }

    @Test
    public void saveDraftInsertsWhenSelfConsistencyDiffersAndRejectsOutOfRange() {
        ChatAppConfigDO active = version(1, "active", "prompt", 3L, true, true);
        active.setSelfConsistencyNumber(null);
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        ChatAppVersionDraft changed = draft();
        changed.setSelfConsistencyNumber(3);
        ChatAppConfigDO result = service.saveDraft(changed, user);

        assertEquals("draft", result.getStatus());
        assertEquals(3, result.getSelfConsistencyNumber());
        verify(configMapper).insert(Mockito.<ChatAppConfigDO>any());

        ChatAppVersionDraft invalidLow = draft();
        invalidLow.setSelfConsistencyNumber(0);
        ResponseStatusException lowEx = assertThrows(ResponseStatusException.class,
                () -> service.saveDraft(invalidLow, user));
        assertEquals(HttpStatus.BAD_REQUEST, lowEx.getStatusCode());

        ChatAppVersionDraft invalidHigh = draft();
        invalidHigh.setSelfConsistencyNumber(11);
        ResponseStatusException highEx = assertThrows(ResponseStatusException.class,
                () -> service.saveDraft(invalidHigh, user));
        assertEquals(HttpStatus.BAD_REQUEST, highEx.getStatusCode());
    }

    @Test
    public void saveDraftInsertsWhenResultCorrectionEnabledDiffersFromActive() {
        ChatAppConfigDO active = version(1, "active", "prompt", 3L, true, true);
        active.setResultCorrectionEnabled(null);
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(active);

        ChatAppVersionDraft enableDraft = draft();
        enableDraft.setResultCorrectionEnabled(true);
        ChatAppConfigDO savedEnabled = service.saveDraft(enableDraft, user);

        assertEquals("draft", savedEnabled.getStatus());
        assertEquals(Boolean.TRUE, savedEnabled.getResultCorrectionEnabled());
        verify(configMapper).insert(Mockito.<ChatAppConfigDO>any());

        // Switching from true -> false also creates a new draft
        ChatAppConfigDO activeTrue = version(2, "active", "prompt", 3L, true, true);
        activeTrue.setResultCorrectionEnabled(true);
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(activeTrue);

        ChatAppVersionDraft disableDraft = draft();
        disableDraft.setVersion(3);
        disableDraft.setResultCorrectionEnabled(false);
        ChatAppConfigDO savedDisabled = service.saveDraft(disableDraft, user);
        assertEquals("draft", savedDisabled.getStatus());
        assertEquals(Boolean.FALSE, savedDisabled.getResultCorrectionEnabled());

        // Same value (true == true) skips insert and returns active
        when(configMapper.selectOne(any())).thenReturn(null).thenReturn(activeTrue);
        ChatAppVersionDraft sameDraft = draft();
        sameDraft.setVersion(4);
        sameDraft.setResultCorrectionEnabled(true);
        ChatAppConfigDO unchanged = service.saveDraft(sameDraft, user);
        assertEquals("active", unchanged.getStatus());
        assertEquals(Integer.valueOf(2), unchanged.getVersion());
    }

    private ChatAppConfigDO version(int version, String status, String prompt, Long chatModelId,
            Boolean enable) {
        return version(version, status, prompt, chatModelId, enable, null);
    }

    private ChatAppConfigDO version(int version, String status, String prompt, Long chatModelId,
            Boolean enable, Boolean intercept) {
        ChatAppConfigDO config = new ChatAppConfigDO();
        config.setAgentId(7L);
        config.setAppKey("S2SQL_PARSER");
        config.setVersion(version);
        config.setStatus(status);
        config.setPrompt(prompt);
        config.setChatModelId(chatModelId);
        config.setEnable(enable);
        config.setIntercept(intercept);
        return config;
    }

    private ChatAppVersionDraft draft() {
        ChatAppVersionDraft draft = new ChatAppVersionDraft();
        draft.setAgentId(7);
        draft.setAppKey("S2SQL_PARSER");
        draft.setVersion(1);
        draft.setPrompt("prompt");
        draft.setChatModelId(3);
        draft.setEnable(true);
        draft.setIntercept(true);
        return draft;
    }

    private void inject(String fieldName, Object value) throws Exception {
        Field field = ChatAppConfigServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(service, value);
    }
}
