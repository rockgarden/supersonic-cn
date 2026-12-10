package com.tencent.supersonic.chat.server.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatAppConfigDO;
import com.tencent.supersonic.chat.server.persistence.mapper.AgentDOMapper;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatAppConfigMapper;
import com.tencent.supersonic.chat.server.pojo.ChatAppVersionDraft;
import com.tencent.supersonic.chat.server.service.AgentVersionPermissionService;
import com.tencent.supersonic.chat.server.service.ChatAppConfigService;
import com.tencent.supersonic.common.pojo.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.Date;
import java.util.List;
import java.util.Objects;

@Service
public class ChatAppConfigServiceImpl implements ChatAppConfigService {

    private static final String DRAFT = "draft";
    private static final String ACTIVE = "active";
    private static final String ARCHIVED = "archived";

    @Autowired
    private ChatAppConfigMapper chatAppConfigMapper;

    @Autowired
    private AgentDOMapper agentDOMapper;

    @Autowired
    private AgentVersionPermissionService permissionService;

    @Override
    public List<ChatAppConfigDO> listVersions(Integer agentId, String appKey, User user) {
        validateKey(agentId, appKey);
        permissionService.requireAdmin(agentId, user);
        return chatAppConfigMapper.selectList(
                new LambdaQueryWrapper<ChatAppConfigDO>()
                        .eq(ChatAppConfigDO::getAgentId, agentId)
                        .eq(ChatAppConfigDO::getAppKey, appKey)
                        .orderByDesc(ChatAppConfigDO::getVersion));
    }

    @Override
    @Transactional
    public ChatAppConfigDO saveDraft(ChatAppVersionDraft draft, User user) {
        if (draft == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Draft is required");
        }
        validateKey(draft.getAgentId(), draft.getAppKey());
        permissionService.requireAdmin(draft.getAgentId(), user);
        if (agentDOMapper.selectByIdForUpdate(draft.getAgentId()) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent not found");
        }
        if (draft.getVersion() != null && draft.getVersion() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Version must be positive");
        }
        if (draft.getTemperature() != null
                && (draft.getTemperature() < 0.0 || draft.getTemperature() > 2.0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Temperature must be between 0.0 and 2.0");
        }
        if (draft.getSelfConsistencyNumber() != null
                && (draft.getSelfConsistencyNumber() < 1
                        || draft.getSelfConsistencyNumber() > 10)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Self-consistency number must be between 1 and 10");
        }
        int version = draft.getVersion() == null ? nextVersion(draft.getAgentId(), draft.getAppKey())
                : draft.getVersion();
        ChatAppConfigDO existing = chatAppConfigMapper.selectOne(
                new LambdaQueryWrapper<ChatAppConfigDO>()
                        .eq(ChatAppConfigDO::getAgentId, draft.getAgentId())
                        .eq(ChatAppConfigDO::getAppKey, draft.getAppKey())
                        .eq(ChatAppConfigDO::getVersion, version));
        if (existing != null && !DRAFT.equals(existing.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Version already published; save as a new version");
        }
        if (draft.getEnable() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enable value is required");
        }
        Date now = new Date();
        if (existing == null) {
            ChatAppConfigDO active = getActiveVersion(draft.getAgentId(), draft.getAppKey());
            if (isSameContent(draft.getPrompt(), toChatModelId(draft.getChatModelId()),
                    draft.getEnable(), draft.getIntercept(), draft.getResultCorrectionEnabled(),
                    draft.getTemperature(), draft.getSelfConsistencyNumber(), active)) {
                return active;
            }
            existing = new ChatAppConfigDO();
            existing.setAgentId(draft.getAgentId().longValue());
            existing.setAppKey(draft.getAppKey());
            existing.setVersion(version);
            existing.setStatus(DRAFT);
            existing.setCreatedBy(user.getName());
            existing.setCreatedAt(now);
        }
        existing.setPrompt(draft.getPrompt());
        existing.setChatModelId(toChatModelId(draft.getChatModelId()));
        existing.setEnable(draft.getEnable());
        existing.setIntercept(draft.getIntercept());
        existing.setResultCorrectionEnabled(draft.getResultCorrectionEnabled());
        existing.setTemperature(draft.getTemperature());
        existing.setSelfConsistencyNumber(draft.getSelfConsistencyNumber());
        existing.setUpdatedAt(now);
        try {
            if (existing.getId() == null) {
                chatAppConfigMapper.insert(existing);
            } else {
                chatAppConfigMapper.updateById(existing);
            }
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Version already exists; save as a new version", e);
        }
        return existing;
    }

    @Override
    @Transactional
    public boolean publish(Integer agentId, String appKey, Integer version, User user) {
        return publishVersion(agentId, appKey, version, user, false);
    }

    @Override
    @Transactional
    public void rollback(Integer agentId, String appKey, Integer version, User user) {
        publishVersion(agentId, appKey, version, user, true);
    }

    private boolean publishVersion(Integer agentId, String appKey, Integer version, User user,
            boolean rollback) {
        validateVersion(agentId, appKey, version);
        permissionService.requireAdmin(agentId, user);
        if (agentDOMapper.selectByIdForUpdate(agentId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agent not found");
        }
        ChatAppConfigDO target = chatAppConfigMapper.selectOne(
                new LambdaQueryWrapper<ChatAppConfigDO>()
                        .eq(ChatAppConfigDO::getAgentId, agentId)
                        .eq(ChatAppConfigDO::getAppKey, appKey)
                        .eq(ChatAppConfigDO::getVersion, version));
        if (target == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ChatApp version not found");
        }
        if (rollback && DRAFT.equals(target.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Draft versions cannot be rolled back");
        }
        if (ACTIVE.equals(target.getStatus())) {
            return false;
        }
        if (!rollback && isSameContent(target.getPrompt(), target.getChatModelId(),
                target.getEnable(), target.getIntercept(), target.getResultCorrectionEnabled(),
                target.getTemperature(), target.getSelfConsistencyNumber(),
                getActiveVersion(agentId, appKey))) {
            return false;
        }
        if (!DRAFT.equals(target.getStatus()) && !ARCHIVED.equals(target.getStatus())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ChatApp version state is invalid");
        }
        chatAppConfigMapper.update(null,
                new UpdateWrapper<ChatAppConfigDO>().eq("agent_id", agentId)
                        .eq("app_key", appKey).eq("status", ACTIVE).ne("version", version)
                        .set("status", ARCHIVED).set("updated_at", new Date()));
        chatAppConfigMapper.update(null,
                new UpdateWrapper<ChatAppConfigDO>().eq("id", target.getId())
                        .set("status", ACTIVE).set("updated_at", new Date()));
        return true;
    }

    private ChatAppConfigDO getActiveVersion(Integer agentId, String appKey) {
        return chatAppConfigMapper.selectOne(new LambdaQueryWrapper<ChatAppConfigDO>()
                .eq(ChatAppConfigDO::getAgentId, agentId).eq(ChatAppConfigDO::getAppKey, appKey)
                .eq(ChatAppConfigDO::getStatus, ACTIVE));
    }

    private boolean isSameContent(String prompt, Long chatModelId, Boolean enable,
            Boolean intercept, Boolean resultCorrectionEnabled, Double temperature,
            Integer selfConsistencyNumber, ChatAppConfigDO version) {
        return version != null && Objects.equals(prompt, version.getPrompt())
                && Objects.equals(chatModelId, version.getChatModelId())
                && Objects.equals(enable, version.getEnable())
                && Objects.equals(intercept, version.getIntercept())
                && Objects.equals(resultCorrectionEnabled, version.getResultCorrectionEnabled())
                && Objects.equals(temperature, version.getTemperature())
                && Objects.equals(selfConsistencyNumber, version.getSelfConsistencyNumber());
    }

    private Long toChatModelId(Integer chatModelId) {
        return chatModelId == null ? null : chatModelId.longValue();
    }

    private int nextVersion(Integer agentId, String appKey) {
        List<ChatAppConfigDO> versions = chatAppConfigMapper.selectList(
                new LambdaQueryWrapper<ChatAppConfigDO>()
                        .eq(ChatAppConfigDO::getAgentId, agentId)
                        .eq(ChatAppConfigDO::getAppKey, appKey));
        return versions.stream().map(ChatAppConfigDO::getVersion).filter(Objects::nonNull)
                .max(Integer::compareTo).orElse(0) + 1;
    }

    private void validateKey(Integer agentId, String appKey) {
        if (agentId == null || !StringUtils.hasText(appKey)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Agent id and ChatApp key are required");
        }
    }

    private void validateVersion(Integer agentId, String appKey, Integer version) {
        validateKey(agentId, appKey);
        if (version == null || version < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Version must be positive");
        }
    }
}
