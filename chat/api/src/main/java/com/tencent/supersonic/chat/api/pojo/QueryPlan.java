package com.tencent.supersonic.chat.api.pojo;

import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;

/** 内部规划结果：不改变现有解析响应或历史记录的序列化格式。 */
@Data
public class QueryPlan {
    public enum PlanType {
        SKIPPED, NON_DATA_QUERY, OUT_OF_SCOPE, CLARIFICATION, SINGLE_STEP, MULTI_STEP, FALLBACK
    }

    private PlanType type = PlanType.SKIPPED;
    private IntentDecision.BizStatus detectedBizStatus = IntentDecision.BizStatus.NONE;
    private boolean blocked;
    private boolean intercepted;
    private boolean uncertain;
    private boolean noMatchingDataSet;
    private String warning;
    private String effectiveQueryText;
    private String agentIntro;
    private String dataScopeIntro;
    private IntentDecision.ClarificationInfo clarification;
    private List<IntentDecision.Requirement> requirements = new ArrayList<>();
    private List<IntentDecision.RequirementCoverage> requirementCoverages = new ArrayList<>();
    private SemanticParseInfo matchedSingleParse;
    private List<SubQuestion> subQuestions = new ArrayList<>();
    private QueryNLReq queryRequest;
}
