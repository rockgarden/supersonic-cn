package com.tencent.supersonic.chat.server.config;

import com.google.common.collect.Lists;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.processor.execute.DataInterpretProcessor;
import com.tencent.supersonic.common.config.ParameterConfig;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.Parameter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runtime system parameters for execution-result-driven SQL correction.
 * Registered automatically into the native System Config UI so administrators can control
 * global kill-switch / per-agent canary opt-in / global rollout without restarting the service.
 */
@Service("ChatExecuteCorrectionConfig")
@Slf4j
public class ExecuteCorrectionConfig extends ParameterConfig {

    public static final String MODE_OFF = "OFF";
    public static final String MODE_AGENT_OPT_IN = "AGENT_OPT_IN";
    public static final String MODE_ON = "ON";

    public static final String TRIGGER_EXECUTION_ERROR = "EXECUTION_ERROR";
    public static final String TRIGGER_EMPTY_RESULT = "EMPTY_RESULT";
    public static final String TRIGGER_ALL_NULL_METRICS = "ALL_NULL_METRICS";
    public static final String TRIGGER_MISSING_TIME_FILTER = "MISSING_TIME_FILTER";

    public static final Parameter EXECUTE_RESULT_CORRECTION_MODE = new Parameter(
            "s2.execute.result-correction.mode", MODE_OFF,
            "执行结果驱动自动修正运行模式",
            "三态联动控制：OFF（默认，全局一键彻底关闭/紧急熔断，无视助理级配置）；"
                    + "AGENT_OPT_IN（单助理灰度模式，仅助理内显式选择「开启」的助理生效）；"
                    + "ON（全局默认开启，助理内显式选择「关闭」的高敏助理除外）。",
            "list", "查询执行配置",
            Lists.newArrayList(MODE_OFF, MODE_AGENT_OPT_IN, MODE_ON));

    public static final Parameter EXECUTE_RESULT_CORRECTION_MAX_ROUNDS = new Parameter(
            "s2.execute.result-correction.max-rounds", "1",
            "执行结果驱动修正最大重执行轮次",
            "单次查询允许的最大自动修正重执行轮次，默认 1（有界防循环）。",
            "number", "查询执行配置");

    public static final Parameter EXECUTE_RESULT_CORRECTION_TRIGGERS = new Parameter(
            "s2.execute.result-correction.triggers",
            TRIGGER_EXECUTION_ERROR + "," + TRIGGER_EMPTY_RESULT,
            "执行异常自动修正触发类型白名单",
            "逗号分隔的 P0 触发类型：EXECUTION_ERROR（执行报错）、EMPTY_RESULT（0行空结果）、"
                    + "ALL_NULL_METRICS（指标全NULL）、MISSING_TIME_FILTER（规则检出漏时间过滤）。",
            "string", "查询执行配置");

    public static final Parameter EXECUTE_RESULT_CORRECTION_MISMATCH_ENABLED = new Parameter(
            "s2.execute.result-correction.mismatch.enabled", "false",
            "是否开启解读 MISMATCH 触发语义纠偏（P1）",
            "需在运行模式对当前助理生效时才触发。开启后当同步结果解读判定 STATUS: MISMATCH 时，"
                    + "尝试带完整 Schema 修正 SQL，仅在重执行且二次解读收敛为 PASS 时采纳。",
            "bool", "查询执行配置");

    @Override
    public List<Parameter> getSysParameters() {
        return Lists.newArrayList(
                EXECUTE_RESULT_CORRECTION_MODE,
                EXECUTE_RESULT_CORRECTION_MAX_ROUNDS,
                EXECUTE_RESULT_CORRECTION_TRIGGERS,
                EXECUTE_RESULT_CORRECTION_MISMATCH_ENABLED);
    }

    public String getMode() {
        String raw = StringUtils.trimToEmpty(getParameterValue(EXECUTE_RESULT_CORRECTION_MODE));
        if (StringUtils.isBlank(raw)) {
            return MODE_OFF;
        }
        String normalized = raw.toUpperCase(Locale.ROOT);
        if (MODE_ON.equals(normalized) || "TRUE".equals(normalized)) {
            return MODE_ON;
        }
        if (MODE_AGENT_OPT_IN.equals(normalized)) {
            return MODE_AGENT_OPT_IN;
        }
        return MODE_OFF;
    }

    public boolean isEnabled() {
        return !MODE_OFF.equals(getMode());
    }

    public int getMaxRounds() {
        String raw = getParameterValue(EXECUTE_RESULT_CORRECTION_MAX_ROUNDS);
        if (StringUtils.isBlank(raw)) {
            return 1;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            log.warn("Invalid s2.execute.result-correction.max-rounds value [{}], fallback to 1",
                    raw);
            return 1;
        }
    }

    public Set<String> getEnabledTriggers() {
        String raw = getParameterValue(EXECUTE_RESULT_CORRECTION_TRIGGERS);
        if (StringUtils.isBlank(raw)) {
            return Collections.emptySet();
        }
        return Arrays.stream(raw.split("[,;\\s]+"))
                .map(StringUtils::trimToEmpty)
                .filter(StringUtils::isNotBlank)
                .map(s -> s.toUpperCase(Locale.ROOT))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public boolean isTriggerEnabled(String triggerType) {
        if (StringUtils.isBlank(triggerType)) {
            return false;
        }
        return getEnabledTriggers().contains(triggerType.trim().toUpperCase(Locale.ROOT));
    }

    public boolean isMismatchSwitchOn() {
        return Boolean.parseBoolean(StringUtils.trimToEmpty(
                getParameterValue(EXECUTE_RESULT_CORRECTION_MISMATCH_ENABLED)));
    }

    /**
     * Three-state linkage between system mode (OFF / AGENT_OPT_IN / ON) and agent-level setting
     * (null=follow global / true=enable / false=disable):
     * <ul>
     *   <li>OFF: global kill switch, always disabled regardless of agent setting.</li>
     *   <li>AGENT_OPT_IN: canary mode, enabled ONLY when agent explicitly sets true.</li>
     *   <li>ON: global rollout, enabled unless agent explicitly sets false.</li>
     * </ul>
     */
    public boolean isEffectiveEnabled(Agent agent) {
        if (getMaxRounds() <= 0) {
            return false;
        }
        String mode = getMode();
        if (MODE_OFF.equals(mode)) {
            return false;
        }
        Boolean agentSetting = resolveAgentResultCorrectionEnabled(agent);
        if (MODE_AGENT_OPT_IN.equals(mode)) {
            return Boolean.TRUE.equals(agentSetting);
        }
        if (MODE_ON.equals(mode)) {
            return !Boolean.FALSE.equals(agentSetting);
        }
        return false;
    }

    public boolean isEffectiveMismatchEnabled(Agent agent) {
        return isEffectiveEnabled(agent) && isMismatchSwitchOn();
    }

    public static Boolean resolveAgentResultCorrectionEnabled(Agent agent) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return null;
        }
        ChatApp interpretApp = agent.getChatAppConfig().get(DataInterpretProcessor.APP_KEY);
        return interpretApp == null ? null : interpretApp.getResultCorrectionEnabled();
    }
}
