package com.tencent.supersonic.chat.server.executor;

import com.tencent.supersonic.chat.api.pojo.enums.MemoryStatus;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.ChatContextService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.chat.server.util.ResultFormatter;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.SemanticQueryResp;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMSqlQuery;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import lombok.SneakyThrows;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.Date;
import java.util.Objects;

public class SqlExecutor implements ChatQueryExecutor {

    @Override
    public boolean accept(ExecuteContext executeContext) {
        return true;
    }

    @SneakyThrows
    @Override
    public QueryResult execute(ExecuteContext executeContext) {
        QueryResult queryResult = doExecute(executeContext);

        if (queryResult != null) {
            String textResult = ResultFormatter.transform2TextNew(queryResult.getQueryColumns(),
                    queryResult.getQueryResults());
            queryResult.setTextResult(textResult);

            if (queryResult.getQueryState().equals(QueryState.SUCCESS)
                    && queryResult.getQueryMode().equals(LLMSqlQuery.QUERY_MODE)) {
                Object rawExemplar = executeContext.getParseInfo().getProperties() == null
                        ? null
                        : executeContext.getParseInfo().getProperties()
                                .get(Text2SQLExemplar.PROPERTY_KEY);
                Text2SQLExemplar exemplar = rawExemplar == null
                        ? null
                        : JsonUtil.toObject(JsonUtil.toString(rawExemplar), Text2SQLExemplar.class);
                if (exemplar != null && executeContext.getAgent() != null
                        && executeContext.getAgent().getId() != null) {
                    String effectiveS2Sql = executeContext.getParseInfo().getSqlInfo() != null
                            && StringUtils.isNotBlank(
                                    executeContext.getParseInfo().getSqlInfo().getCorrectedS2SQL())
                            ? executeContext.getParseInfo().getSqlInfo().getCorrectedS2SQL()
                            : exemplar.getSql();
                    String userName = executeContext.getRequest() != null
                            && executeContext.getRequest().getUser() != null
                            ? executeContext.getRequest().getUser().getName()
                            : null;
                    MemoryService memoryService = ContextUtils.getBean(MemoryService.class);
                    memoryService.createMemory(ChatMemory.builder().queryId(queryResult.getQueryId())
                            .agentId(executeContext.getAgent().getId()).status(MemoryStatus.PENDING)
                            .question(exemplar.getQuestion()).sideInfo(exemplar.getSideInfo())
                            .dbSchema(exemplar.getDbSchema()).s2sql(effectiveS2Sql)
                            .createdBy(userName)
                            .updatedBy(userName)
                            .createdAt(new Date()).build());
                }
            }
        }

        return queryResult;
    }

    @SneakyThrows
    private QueryResult doExecute(ExecuteContext executeContext) {
        SemanticLayerService semanticLayer = ContextUtils.getBean(SemanticLayerService.class);
        ChatContextService chatContextService = ContextUtils.getBean(ChatContextService.class);

        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        if (Objects.isNull(parseInfo.getSqlInfo())
                || StringUtils.isBlank(parseInfo.getSqlInfo().getCorrectedS2SQL())) {
            return null;
        }

        // 使用querySQL，它已经包含了所有修正（包括物理SQL修正）
        String finalSql = StringUtils.isNotBlank(parseInfo.getSqlInfo().getQuerySQL())
                ? parseInfo.getSqlInfo().getQuerySQL()
                : parseInfo.getSqlInfo().getCorrectedS2SQL();

        QuerySqlReq sqlReq = QuerySqlReq.builder().sql(finalSql).build();
        sqlReq.setSqlInfo(parseInfo.getSqlInfo());
        sqlReq.setDataSetId(parseInfo.getDataSetId());
        sqlReq.setIsLimit(executeContext.getIsLimit());
        long startTime = System.currentTimeMillis();
        QueryResult queryResult = new QueryResult();
        queryResult.setQueryId(executeContext.getRequest().getQueryId());
        queryResult.setChatContext(parseInfo);
        queryResult.setQueryMode(parseInfo.getQueryMode());
        if (CollectionUtils.isNotEmpty(parseInfo.getSimilarDataSets())) {
            queryResult.setSimilarDataSets(parseInfo.getSimilarDataSets());
        }
        SemanticQueryResp queryResp =
                semanticLayer.queryByReq(sqlReq, executeContext.getRequest().getUser());
        queryResult.setQueryTimeCost(System.currentTimeMillis() - startTime);
        if (queryResp != null) {
            queryResult.setQueryAuthorization(queryResp.getQueryAuthorization());
            queryResult.setQuerySql(finalSql);
            queryResult.setQueryResults(queryResp.getResultList());
            queryResult.setQueryColumns(queryResp.getColumns());
            queryResult.setQueryState(QueryState.SUCCESS);
            queryResult.setErrorMsg(queryResp.getErrorMsg());
            if (!executeContext.getRequest().isDecompositionChild()) {
                ChatContext chatCtx =
                        chatContextService.getOrCreateContext(executeContext.getRequest().getChatId());
                executeContext.setPreviousChatContextParseInfo(chatCtx.getParseInfo());
                chatCtx.setParseInfo(parseInfo);
                chatContextService.updateContext(chatCtx);
            }
        } else {
            queryResult.setQueryState(QueryState.INVALID);
        }

        return queryResult;
    }
}
