package com.tencent.supersonic.headless.api.pojo.request;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.headless.api.pojo.QueryDataType;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.enums.MapModeEnum;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.io.Serializable;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Data
@EqualsAndHashCode(callSuper = true)
public class QueryNLReq extends SemanticQueryReq implements Serializable {
    public static final String APP_KEY_QUERY_DECOMPOSE = "QUERY_DECOMPOSE";
    public static final String APP_KEY_QUERY_PLANNER = "QUERY_PLANNER";
    public static final String APP_KEY_INTENT_ANALYSIS = "INTENT_ANALYSIS";
    public static final String APP_KEY_QUERY_CLARIFICATION = "QUERY_CLARIFICATION";
    private Long queryId;
    private String queryText;
    private Set<Long> dataSetIds = Sets.newHashSet();
    private User user;
    private QueryFilters queryFilters;
    private boolean saveAnswer = true;
    private Text2SQLType text2SQLType = Text2SQLType.LLM_OR_RULE;
    private MapModeEnum mapModeEnum = MapModeEnum.STRICT;
    private QueryDataType queryDataType = QueryDataType.ALL;
    private Map<String, ChatApp> chatAppConfig;
    private List<Text2SQLExemplar> dynamicExemplars = Lists.newArrayList();
    private SemanticParseInfo contextParseInfo;
    private SemanticParseInfo selectedParseInfo;
    private boolean decompositionChild;
    private List<SubQuestion> pendingSubQuestions = Lists.newArrayList();
    private boolean preserveDataSetCandidates;
    private boolean skipEmbeddingMapper;
    private boolean descriptionMapped;
    private boolean isAgentEnabled = false;

    @Override
    public String toCustomizedString() {
        StringBuilder stringBuilder = new StringBuilder("{");
        stringBuilder.append("\"queryText\":").append(queryText);
        stringBuilder.append("\"dataSetId\":").append(dataSetIds);
        stringBuilder.append("\"modelIds\":").append(modelIds);
        stringBuilder.append(",\"params\":").append(params);
        stringBuilder.append(",\"cacheInfo\":").append(cacheInfo);
        stringBuilder.append(",\"mapMode\":").append(mapModeEnum);
        stringBuilder.append(",\"dataType\":").append(queryDataType);
        stringBuilder.append('}');
        return stringBuilder.toString();
    }
}
