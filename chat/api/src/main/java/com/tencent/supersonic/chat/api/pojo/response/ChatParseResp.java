package com.tencent.supersonic.chat.api.pojo.response;

import com.google.common.collect.Lists;
import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.SubQuestionGroup;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseTimeCostResp;
import lombok.Data;

import java.util.List;

@Data
public class ChatParseResp {

    private Long queryId;
    private ParseResp.ParseState state = ParseResp.ParseState.PENDING;
    private String errorMsg;
    private List<SemanticParseInfo> selectedParses = Lists.newArrayList();
    private List<DataSetSchema> similarDataSets;
    private ParseTimeCostResp parseTimeCost = new ParseTimeCostResp();
    private List<Text2SQLExemplar> usedExemplars;
    private List<SemanticParseInfo> allParses = Lists.newArrayList();
    private List<SubQuestionGroup> subQuestionGroups = Lists.newArrayList();
    private String decompositionStatus;
    private String decompositionWarning;
    private boolean decompositionUncertain;
    /** 业务拒答/提示状态：NONE / NON_DATA_QUERY / OUT_OF_SCOPE / PARTIAL / NEED_CLARIFICATION */
    private IntentDecision.BizStatus bizStatus = IntentDecision.BizStatus.NONE;
    /** 非数据查询拒答时的 Agent 自我简介 */
    private String agentIntro;
    /** 超出数据范围拒答时的数据范围简介 */
    private String dataScopeIntro;
    /** 主动发起语义歧义澄清时的追问与候选项（仅主动拦截追问时非空） */
    private IntentDecision.ClarificationInfo clarification;
    /** 逐需求覆盖判定明细 */
    private List<IntentDecision.RequirementCoverage> requirementCoverages = Lists.newArrayList();
    public ChatParseResp(Long queryId) {
        this.queryId = queryId;
    }

}
