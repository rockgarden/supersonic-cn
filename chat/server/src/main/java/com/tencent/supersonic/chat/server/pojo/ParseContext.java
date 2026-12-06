package com.tencent.supersonic.chat.server.pojo;

import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import lombok.Data;

import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.List;
import java.util.Set;

@Data
public class ParseContext {
    private ChatParseReq request;
    private ChatParseResp response;
    private Agent agent;
    private boolean isAgentEnabled;
    private String decompositionWarning;
    /** INTENT_ANALYSIS 意图分析结果（旁路或拦截依据） */
    private IntentDecision.IntentAnalysisResult intentResult;
    /** 意图节点产出的候选映射快照（供后续 tryDecompose 复用，避免重复调用数据集召回） */
    private MapResp intentMapResp;
    /** 产出 intentMapResp 时对应的查询文本（用于校验复用一致性） */
    private String intentMapQueryText;
    /** 产出 intentMapResp 时对应的授权数据集范围（用于校验复用一致性） */
    private Set<Long> intentMapDataSetIds;
    /** 意图节点内部已完成多轮改写，防止已有流程重复调用 rewriteMultiTurn */
    private boolean skipRewriteMultiTurn;
    /** 文本改写仅供解析链使用；原始请求用于展示、审计和执行校验。 */
    private String rewrittenQueryText;
    /** 前置规划不可靠时禁止后续将其转换成确定的业务拒答。 */
    private boolean planUncertain;
    /** 识别到拒答条件但按配置旁路时，下游不得重新写入拒答状态。 */
    private boolean suppressBusinessRejection;
    private boolean planned;
    private boolean collectSubQuestions;
    private boolean singleStep;
    private List<SubQuestion> plannedSubQuestions;
    private QueryNLReq plannedQueryRequest;
    /** 前置拆解映射已确认真实无匹配（拒答关闭旁路时通知 parseAgent 跳过重复路由调用） */
    private boolean noMatchingDataSet;
    /** 前置拆解映射已命中的单数据集解析上下文（回退 parseAgent 时直接复用，避免重复路由与误拒答） */
    private SemanticParseInfo decomposeMatchedParse;
    /** 意图分析判定为非数据查询且开启 SMALL_TALK 条件分支时，交由 PlainTextParser 接管 */
    private boolean routeToPlainText;
    /** 路由至 PlainTextParser 的意图判定原因（用于审计与日志） */
    private String plainTextRouteReason;
    /** 主动发起语义歧义澄清时的追问与候选项 */
    private IntentDecision.ClarificationInfo clarificationInfo;
    /** 上一轮澄清交互摘要（供当前轮防重复追问使用） */
    private String clarificationHistory;
    /** 连续澄清追问轮数（防无限追问循环护栏） */
    private int consecutiveClarificationCount;

    public ParseContext(ChatParseReq request, ChatParseResp response) {
        this.request = request;
        this.response = response;
    }

    public void cacheIntentMap(MapResp mapResp, String queryText, Set<Long> dataSetIds) {
        this.intentMapResp = mapResp;
        this.intentMapQueryText = queryText;
        this.intentMapDataSetIds = dataSetIds == null
                ? Collections.emptySet() : new HashSet<>(dataSetIds);
    }

    public void clearIntentMapCache() {
        this.intentMapResp = null;
        this.intentMapQueryText = null;
        this.intentMapDataSetIds = null;
    }

    public boolean matchesIntentMapCache(String queryText, Set<Long> dataSetIds) {
        if (intentMapResp == null || !Objects.equals(intentMapQueryText, queryText)) {
            return false;
        }
        if (intentMapDataSetIds == null) {
            return true;
        }
        Set<Long> normalized = dataSetIds == null ? Collections.emptySet() : dataSetIds;
        return Objects.equals(intentMapDataSetIds, normalized);
    }

    public String resolveEffectiveQueryText() {
        return rewrittenQueryText == null ? request.getQueryText() : rewrittenQueryText;
    }

    public boolean enableNL2SQL() {
        return Objects.nonNull(agent) && agent.containsDatasetTool()
                && response.getSelectedParses().size() == 0;
    }

    public boolean enableLLM() {
        return !request.isDisableLLM();
    }

    public boolean needFeedback() {
        return agent.enableFeedback() && !request.isDecompositionChild()
                && (Objects.isNull(request.getSelectedParse())
                && response.getSelectedParses().size() > 1
                && response.getSubQuestionGroups().isEmpty());
    }

    public boolean needLLMParse() {
        return enableLLM() && (Objects.nonNull(request.getSelectedParse())
                || !response.getSelectedParses().isEmpty());
    }
}
