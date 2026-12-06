package com.tencent.supersonic.chat.api.pojo.response;

import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.common.pojo.QueryAuthorization;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.headless.api.pojo.AggregateInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class QueryResult {
    private Long queryId;
    private String queryMode;
    private String querySql;
    private QueryState queryState = QueryState.EMPTY;
    private List<QueryColumn> queryColumns;
    private QueryAuthorization queryAuthorization;
    private SemanticParseInfo chatContext;
    private Object response;
    private List<Map<String, Object>> queryResults;
    private String textResult;
    private String textSummary;
    /** 结果数据解读校验状态: PASS / WARNING / MISMATCH */
    private String interpretStatus;
    /** 结果与用户提问的相关性: HIGH / PARTIAL / LOW */
    private String interpretRelevance;
    /** 结果解读校验偏差/风险提示 */
    private String interpretWarning;
    /** 结果解读是否正在流式生成中 */
    private Boolean interpretStreaming;
    private Long queryTimeCost;
    private List<SchemaElement> recommendedDimensions;
    private List<DataSetSchema> similarDataSets;
    private AggregateInfo aggregateInfo;
    private String errorMsg;
    private List<QueryResult> relatedResults;
    private String decompositionStatus;
    private String decompositionWarning;
    private Integer subQuestionId;
    private String subQuestionText;
    private Long subQuestionDataSetId;
    /** 业务拒答/提示状态（透传自 ChatParseResp） */
    private IntentDecision.BizStatus bizStatus = IntentDecision.BizStatus.NONE;
    /** 非数据查询拒答时的 Agent 自我简介 */
    private String agentIntro;
    /** 超出数据范围拒答时的数据范围简介 */
    private String dataScopeIntro;
    /** 主动发起语义歧义澄清时的追问与候选项 */
    private IntentDecision.ClarificationInfo clarification;
}
