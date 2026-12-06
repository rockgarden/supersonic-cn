package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.parser.SemanticParser;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMSqlResp;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.BeanUtils;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;

/**
 * LLMSqlParser uses large language model to understand query semantics and generate S2SQL
 * statements to be executed by the semantic query engine.
 */
@Slf4j
public class LLMSqlParser implements SemanticParser {

    @Override
    public void parse(ChatQueryContext queryCtx) {
        try {
            // 1.determine whether to skip this parser.
            if (!queryCtx.getRequest().getText2SQLType().enableLLM()) {
                return;
            }
            // 2.get dataSetId from queryCtx and chatCtx.
            LLMRequestService requestService = ContextUtils.getBean(LLMRequestService.class);
            Long dataSetId = requestService.getDataSetId(queryCtx);
            if (dataSetId == null) {
                return;
            }
            log.info("try generating query statement for query:{}, dataSetId:{}",
                    queryCtx.getRequest().getQueryText(), dataSetId);

            // 3.invoke LLM service to do parsing.
            tryParse(queryCtx, dataSetId);
        } catch (Exception e) {
            log.error("failed to parse query:", e);
        }
    }

    private void tryParse(ChatQueryContext queryCtx, Long dataSetId) {
        LLMRequestService requestService = ContextUtils.getBean(LLMRequestService.class);
        LLMResponseService responseService = ContextUtils.getBean(LLMResponseService.class);
        int maxRetries = ContextUtils.getBean(LLMParserConfig.class).getRecallMaxRetries();
        ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
        boolean schemaValidateRetryEnabled = parserConfig == null
                || Boolean.parseBoolean(parserConfig.getParameterValue(
                        ParserConfig.PARSER_SCHEMA_VALIDATE_RETRY_ENABLE));
        boolean allowAbbreviationVariants = parserConfig != null
                && Boolean.parseBoolean(parserConfig.getParameterValue(
                        ParserConfig.PARSER_RULE_CORRECTOR_ENABLE));
        DataSetSchema dataSetSchema = queryCtx.getSemanticSchema() != null
                ? queryCtx.getDataSetSchema(dataSetId) : null;

        LLMReq llmReq = requestService.getLlmReq(queryCtx, dataSetId);

        int currentRetry = 1;
        Map<String, LLMSqlResp> sqlRespMap = new HashMap<>();
        ParseResult parseResult = null;
        Map<String, LLMSqlResp> lastFallbackSqlRespMap = new HashMap<>();
        ParseResult lastFallbackParseResult = null;
        String lastFailedSql = null;

        while (currentRetry <= maxRetries) {
            log.info("currentRetryRound:{}, start runText2SQL", currentRetry);
            final int round = currentRetry;
            boolean shouldBumpTemperature = true;
            try {
                LLMResp llmResp = PipelineTrace.span("PARSING", "Text2SQLRound#" + round, "RULE",
                        () -> {
                            PipelineTrace.attr("retryRound", round);
                            if (StringUtils.isNotBlank(llmReq.getRetryFeedback())) {
                                PipelineTrace.artifact("Schema 校验重试反馈", "text",
                                        llmReq.getRetryFeedback());
                            }
                            return requestService.runText2SQL(llmReq);
                        });
                if (Objects.nonNull(llmResp)) {
                    // deduplicate the S2SQL result list and build parserInfo
                    Map<String, LLMSqlResp> candidateSqlRespMap =
                            responseService.getDeduplicationSqlResp(currentRetry, llmResp);
                    if (MapUtils.isNotEmpty(candidateSqlRespMap)) {
                        ParseResult currentParseResult = ParseResult.builder()
                                .dataSetId(dataSetId).llmReq(llmReq).llmResp(llmResp).build();
                        if (!schemaValidateRetryEnabled || Objects.isNull(dataSetSchema)) {
                            sqlRespMap = candidateSqlRespMap;
                            parseResult = currentParseResult;
                            break;
                        }

                        lastFallbackSqlRespMap = candidateSqlRespMap;
                        lastFallbackParseResult = currentParseResult;

                        Map<String, LLMSqlResp> validSqlRespMap = new LinkedHashMap<>();
                        String firstFailedSql = null;
                        List<String> firstUnmatchedFields = null;

                        for (Entry<String, LLMSqlResp> entry : candidateSqlRespMap.entrySet()) {
                            S2SqlSchemaValidator.ValidationResult validationResult =
                                    S2SqlSchemaValidator.validate(entry.getKey(), dataSetSchema,
                                            allowAbbreviationVariants);
                            if (validationResult.isValid()) {
                                validSqlRespMap.put(entry.getKey(), entry.getValue());
                            } else {
                                if (firstFailedSql == null) {
                                    firstFailedSql = entry.getKey();
                                    firstUnmatchedFields = validationResult.getUnmatchedFields();
                                }
                                log.warn("currentRetryRound:{}, schema validation failed, unmatchedColumns:{}, sql:{}",
                                        currentRetry, validationResult.getUnmatchedFields(),
                                        StringUtils.normalizeSpace(entry.getKey()));
                            }
                        }

                        if (MapUtils.isNotEmpty(validSqlRespMap)) {
                            if (currentRetry > 1
                                    && StringUtils.isNotBlank(llmReq.getRetryFeedback())) {
                                log.info("currentRetryRound:{}, schema validation passed after retry",
                                        currentRetry);
                            }
                            sqlRespMap = validSqlRespMap;
                            parseResult = currentParseResult;
                            llmReq.setRetryFeedback(null);
                            break;
                        }

                        if (currentRetry < maxRetries) {
                            PipelineTrace.attr("schemaValidationFailedRound#" + round,
                                    firstUnmatchedFields);
                            llmReq.setRetryFeedback(S2SqlSchemaValidator.buildRetryFeedback(
                                    firstFailedSql, firstUnmatchedFields, llmReq));
                            String normalizedFailedSql = StringUtils.normalizeSpace(firstFailedSql);
                            shouldBumpTemperature =
                                    Objects.equals(normalizedFailedSql, lastFailedSql);
                            lastFailedSql = normalizedFailedSql;
                        } else {
                            log.warn("S2SQL schema validation retries exhausted after {} rounds, "
                                    + "falling back to last candidate", maxRetries);
                            sqlRespMap = lastFallbackSqlRespMap;
                            parseResult = lastFallbackParseResult;
                            llmReq.setRetryFeedback(null);
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                log.error("currentRetryRound:{}, runText2SQL failed", currentRetry, e);
            }
            if (currentRetry < maxRetries && shouldBumpTemperature) {
                bumpTemperatureIfZero(llmReq);
            }
            currentRetry++;
        }

        if (MapUtils.isEmpty(sqlRespMap) && MapUtils.isNotEmpty(lastFallbackSqlRespMap)) {
            log.warn("S2SQL retry loop finished without valid SQL, falling back to last candidate");
            sqlRespMap = lastFallbackSqlRespMap;
            parseResult = lastFallbackParseResult;
            llmReq.setRetryFeedback(null);
        }
        if (MapUtils.isEmpty(sqlRespMap)) {
            return;
        }
        for (Entry<String, LLMSqlResp> entry : sqlRespMap.entrySet()) {
            String sql = entry.getKey();
            double sqlWeight = entry.getValue().getSqlWeight();
            responseService.addParseInfo(queryCtx, parseResult, sql, sqlWeight);
        }
    }

    private void bumpTemperatureIfZero(LLMReq llmReq) {
        ChatApp chatApp = MapUtils.isEmpty(llmReq.getChatAppConfig()) ? null
                : llmReq.getChatAppConfig().get(OnePassSCSqlGenStrategy.APP_KEY);
        ChatModelConfig chatModelConfig =
                chatApp == null ? null : chatApp.getChatModelConfig();
        Double temperature =
                chatModelConfig == null ? null : chatModelConfig.getTemperature();
        if (Double.valueOf(0).equals(temperature)) {
            ChatModelConfig retryModelConfig = new ChatModelConfig();
            BeanUtils.copyProperties(chatModelConfig, retryModelConfig);
            retryModelConfig.setTemperature(0.5);

            ChatApp retryChatApp = new ChatApp();
            BeanUtils.copyProperties(chatApp, retryChatApp);
            retryChatApp.setTemperature(null);
            retryChatApp.setChatModelConfig(retryModelConfig);
            Map<String, ChatApp> retryChatAppConfig =
                    new HashMap<>(llmReq.getChatAppConfig());
            retryChatAppConfig.put(OnePassSCSqlGenStrategy.APP_KEY, retryChatApp);
            llmReq.setChatAppConfig(retryChatAppConfig);
        }
    }
}
