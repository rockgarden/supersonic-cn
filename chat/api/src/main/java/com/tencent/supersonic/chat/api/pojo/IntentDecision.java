package com.tencent.supersonic.chat.api.pojo;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 意图识别与需求级覆盖判断的数据对象。
 *
 * <p>由前置 INTENT_ANALYSIS 场景产出：先判断用户输入是否为数据查询类问题，再将数据查询
 * 拆解为原子需求清单，并结合数据集召回候选对每项需求做三态覆盖判定
 * （SUPPORTED / UNSUPPORTED / UNCERTAIN）。
 */
public class IntentDecision {

    /** 意图分类 */
    public enum IntentType {
        /** 数据查询类问题 */
        DATA_QUERY,
        /** 非数据查询类问题（闲聊、问候、无关内容等） */
        NON_DATA_QUERY,
        /** 无法确认是否为数据查询 */
        UNCERTAIN
    }

    /** 原子需求覆盖状态 */
    public enum CoverageState {
        /** 有明确候选及字段、指标、时间、筛选依据 */
        SUPPORTED,
        /** 在已检查授权范围内有足够依据确认无法满足；含执行能力不支持（如跨数据集关联计算） */
        UNSUPPORTED,
        /** fallback 候选、低分候选、候选为空、元数据不足、模型失败或歧义 */
        UNCERTAIN
    }

    /** 业务拒答/提示状态 */
    public enum BizStatus {
        /** 正常流程，无业务拦截 */
        NONE,
        /** 非数据查询类问题，返回 Agent 自我简介 */
        NON_DATA_QUERY,
        /** 超出数据范围，返回数据范围简介 */
        OUT_OF_SCOPE,
        /** 部分需求可覆盖，部分无法确认或不支持 */
        PARTIAL,
        /** 需要用户澄清 */
        NEED_CLARIFICATION
    }

    /** 原子需求 */
    @Data
    public static class Requirement implements Serializable {
        private Integer id;
        /** 原文中的非重复连续子串，作为防编造锚点 */
        private String source;
        private String description;
    }

    /** 逐需求覆盖判定结果 */
    @Data
    public static class RequirementCoverage implements Serializable {
        private Integer requirementId;
        /** 原文锚点子串（透传自 Requirement，便于排查与展示） */
        private String source;
        /** 原子需求描述（透传自 Requirement，便于排查与展示） */
        private String description;
        private CoverageState state;
        /** 支持该项需求的数据集 ID（UNCERTAIN / UNSUPPORTED 时可为空） */
        private List<Long> supportedDataSetIds = new ArrayList<>();
        /** 判定依据：字段/指标/时间/筛选证据，或"需跨数据集关联计算"等执行能力说明 */
        private String evidence;
        /** 候选是否来自代码层兜底（fallback=true 时必须归入 UNCERTAIN） */
        private boolean fallback;
    }

    /** 歧义澄清候选选项 */
    @Data
    public static class ClarificationOption implements Serializable {
        /** 选项短标题，面向前端按钮展示 */
        private String label;
        /** 选中该选项后直接发送的完整无歧义问题 */
        private String value;
        /** 业务口径简述（可选） */
        private String description;
    }

    /** 语义歧义澄清追问负载 */
    @Data
    public static class ClarificationInfo implements Serializable {
        /** 歧义类型：METRIC_CONFLICT / DIMENSION_CONFLICT / TIME_CALIBER / DATASET_CONFLICT / MISSING_SLOT / OTHER */
        private String ambiguityType;
        /** 面向用户的简洁追问文案 */
        private String question;
        /** 基于真实 Schema 生成的可点击候选选项（2~4 项） */
        private List<ClarificationOption> options = new ArrayList<>();
        /** 歧义判定依据（用于日志与审计） */
        private String reason;
        /** 触发追问的原始用户问题（供下一轮自由回复改写闭环使用） */
        private String originalQuestion;
    }

    /** 意图分析整体结果 */
    @Data
    public static class IntentAnalysisResult implements Serializable {
        private IntentType intent;
        private List<Requirement> requirements = new ArrayList<>();
        private List<RequirementCoverage> coverages = new ArrayList<>();
        private String reason;
        /** 非数据查询或完全范围外，需短路拦截 */
        private boolean blocked;
        /** 判定不可靠（模型失败、输出非法、候选缺失等），放行原路径并带警告 */
        private boolean uncertain;
    }

    private IntentDecision() {
    }
}
