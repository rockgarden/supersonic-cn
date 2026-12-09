package com.tencent.supersonic.chat.server.processor.execute;

import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryFilter;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryUpdateReq;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.config.ExecuteCorrectionConfig;
import com.tencent.supersonic.chat.server.parser.PlainTextParser;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.ChatContextService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.chat.server.util.ResultFormatter;
import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.SemanticQueryResp;
import com.tencent.supersonic.headless.chat.corrector.LLMSqlCorrector;
import com.tencent.supersonic.headless.chat.corrector.S2SqlGuardrailHelper;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.parser.llm.OnePassSCSqlGenStrategy;
import com.tencent.supersonic.headless.chat.parser.llm.S2SqlSchemaValidator;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import com.tencent.supersonic.headless.server.utils.ModelConfigHelper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded execution-result-driven SQL feedback correction engine.
 *
 * <p>Supports two layered entry points sharing the same schema loading, LLM correction call,
 * 4-layer safety guardrails, isolated re-execution, and state synchronization:
 * <ul>
 *   <li>P0 ({@link #tryHealPreInterpret}): 0ms deterministic anomaly detection right after
 *       SqlExecutor (EXECUTION_ERROR / EMPTY_RESULT / ALL_NULL_METRICS / MISSING_TIME_FILTER),
 *       fully compatible with streaming interpretation.</li>
 *   <li>P1 ({@link #tryCorrectOnMismatch}): invoked on sync DATA_INTERPRETER MISMATCH, adopting
 *       only when re-execution succeeds and secondary verification converges to PASS.</li>
 * </ul>
 */
@Component
@Slf4j
public class ExecutionFeedbackCorrector {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String TRIGGER_EXECUTION_ERROR =
            ExecuteCorrectionConfig.TRIGGER_EXECUTION_ERROR;
    public static final String TRIGGER_EMPTY_RESULT =
            ExecuteCorrectionConfig.TRIGGER_EMPTY_RESULT;
    public static final String TRIGGER_ALL_NULL_METRICS =
            ExecuteCorrectionConfig.TRIGGER_ALL_NULL_METRICS;
    public static final String TRIGGER_MISSING_TIME_FILTER =
            ExecuteCorrectionConfig.TRIGGER_MISSING_TIME_FILTER;
    public static final String TRIGGER_INTERPRET_MISMATCH = "INTERPRET_MISMATCH";

    private static final Pattern FOUR_DIGIT_YEAR_PATTERN = Pattern.compile(
            "(?<!\\d)((?:19|20)\\d{2})(?=(?:(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])|(?:0[1-9]|1[0-2]))?(?!\\d))");
    private static final Pattern ISO_DATE_LOWER_BOUND_PATTERN =
            Pattern.compile("(?i)(?:>=|>)\\s*'((?:19|20)\\d{2}-\\d{2}-\\d{2})'");
    private static final Pattern WHERE_KEYWORD_PATTERN =
            Pattern.compile("(?i)\\bWHERE\\b");
    private static final Pattern DATE_FUNC_PATTERN =
            Pattern.compile("(?i)\\b(?:YEAR|MONTH|DAY|DATE_FORMAT|EXTRACT)\\s*\\(");

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CorrectionResult {
        private boolean triggered;
        private boolean adopted;
        private String triggerType;
        private String rejectReason;
        private String candidateSql;
        private DataInterpretHelper.InterpretOutcome verifiedOutcome;

        public static CorrectionResult skipped(String reason) {
            return CorrectionResult.builder()
                    .triggered(false)
                    .adopted(false)
                    .rejectReason(reason)
                    .build();
        }

        public static CorrectionResult rejected(String triggerType, String reason,
                String candidateSql) {
            return CorrectionResult.builder()
                    .triggered(true)
                    .adopted(false)
                    .triggerType(triggerType)
                    .rejectReason(reason)
                    .candidateSql(candidateSql)
                    .build();
        }

        public static CorrectionResult adopted(String triggerType, String candidateSql,
                DataInterpretHelper.InterpretOutcome verifiedOutcome) {
            return CorrectionResult.builder()
                    .triggered(true)
                    .adopted(true)
                    .triggerType(triggerType)
                    .candidateSql(candidateSql)
                    .verifiedOutcome(verifiedOutcome)
                    .build();
        }
    }

    @Data
    @AllArgsConstructor
    static class DetectedAnomaly {
        private String triggerType;
        private String diagnosticEvidence;
        private int originalAllNullCount;
    }

    /**
     * P0 entry: 0ms deterministic anomaly detection and synchronous self-healing before
     * UnitCompletion and ExecuteResultProcessors (including streaming DataInterpretProcessor).
     */
    public CorrectionResult tryHealPreInterpret(ExecuteContext executeContext) {
        ExecuteCorrectionConfig config = resolveConfig();
        if (config == null || !config.isEffectiveEnabled(
                executeContext == null ? null : executeContext.getAgent())) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.attr("rejectReason", "SWITCH_DISABLED");
            PipelineTrace.summary("执行结果驱动修正开关未开启，跳过");
            return CorrectionResult.skipped("SWITCH_DISABLED");
        }
        String guardFailure = checkCommonGuards(executeContext, config.getMaxRounds());
        if (guardFailure != null) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.attr("rejectReason", guardFailure);
            PipelineTrace.summary("不满足执行修正前置条件: " + guardFailure);
            return CorrectionResult.skipped(guardFailure);
        }

        DetectedAnomaly anomaly = detectPreInterpretAnomaly(executeContext, config);
        if (anomaly == null) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.summary("执行结果正常，无需修正");
            return CorrectionResult.skipped("NO_ANOMALY");
        }

        return executeCorrectionLoop(executeContext, anomaly.getTriggerType(),
                anomaly.getDiagnosticEvidence(), anomaly.getOriginalAllNullCount(), null);
    }

    /**
     * P1 entry: semantic feedback correction when sync DataInterpretProcessor reports MISMATCH.
     * Adopts only if re-execution succeeds with non-empty data and secondary verification returns
     * STATUS: PASS.
     */
    public CorrectionResult tryCorrectOnMismatch(ExecuteContext executeContext,
            DataInterpretHelper.InterpretOutcome initialOutcome,
            Function<ExecuteContext, DataInterpretHelper.InterpretOutcome> reInterpretFn) {
        ExecuteCorrectionConfig config = resolveConfig();
        if (config == null || !config.isEffectiveMismatchEnabled(
                executeContext == null ? null : executeContext.getAgent())) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.attr("rejectReason", "MISMATCH_SWITCH_DISABLED");
            PipelineTrace.summary("P1 解读 MISMATCH 修正开关未开启，跳过");
            return CorrectionResult.skipped("MISMATCH_SWITCH_DISABLED");
        }
        if (initialOutcome == null
                || !DataInterpretHelper.STATUS_MISMATCH.equals(initialOutcome.getStatus())) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            return CorrectionResult.skipped("NOT_MISMATCH");
        }
        if (reInterpretFn == null) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            return CorrectionResult.skipped("NO_REINTERPRET_CALLBACK");
        }
        String guardFailure = checkCommonGuards(executeContext, config.getMaxRounds());
        if (guardFailure != null) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.attr("rejectReason", guardFailure);
            PipelineTrace.summary("不满足 MISMATCH 修正前置条件: " + guardFailure);
            return CorrectionResult.skipped(guardFailure);
        }

        StringBuilder evidence = new StringBuilder();
        evidence.append("Result interpretation classified the previous query result as MISMATCH.");
        if (StringUtils.isNotBlank(initialOutcome.getWarning())) {
            evidence.append(" Discrepancy: ").append(initialOutcome.getWarning().trim());
        }
        String sampleData = DataInterpretHelper.formatDataForInterpret(executeContext, 5);
        if (StringUtils.isNotBlank(sampleData)) {
            evidence.append("\nPrevious Result Preview:\n").append(sampleData);
        }

        return executeCorrectionLoop(executeContext, TRIGGER_INTERPRET_MISMATCH,
                evidence.toString(), 0, reInterpretFn);
    }

    private CorrectionResult executeCorrectionLoop(ExecuteContext executeContext,
            String triggerType, String diagnosticEvidence, int originalAllNullCount,
            Function<ExecuteContext, DataInterpretHelper.InterpretOutcome> reInterpretFn) {
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        QueryResult originalResult = executeContext.getResponse();
        String originalSql = resolveOriginalS2Sql(parseInfo);
        String question = DataInterpretHelper.resolveQuestion(executeContext);
        int originalRowCount = originalResult != null && originalResult.getQueryResults() != null
                ? originalResult.getQueryResults().size() : 0;

        PipelineTrace.attr("triggerType", triggerType);
        PipelineTrace.attr("originalRowCount", originalRowCount);

        ChatLanguageModel chatLanguageModel = resolveCorrectionModel(executeContext.getAgent());
        if (chatLanguageModel == null) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.attr("rejectReason", "NO_VALID_MODEL");
            PipelineTrace.summary("未找到可用修正大模型配置，跳过执行修正");
            return CorrectionResult.rejected(triggerType, "NO_VALID_MODEL", null);
        }

        // Consume one bounded correction round before invoking external LLM / DB
        executeContext.setResultCorrectionRounds(executeContext.getResultCorrectionRounds() + 1);

        DataSetSchema dsSchema = resolveDataSetSchema(parseInfo.getDataSetId());
        String fullSchema = resolveFullSchemaText(parseInfo, dsSchema);
        String promptText = buildCorrectionPrompt(question, originalSql, parseInfo, fullSchema,
                triggerType, diagnosticEvidence);

        String rawAnswer;
        long llmStart = System.currentTimeMillis();
        try {
            Response<AiMessage> llmResp = chatLanguageModel.generate(UserMessage.from(promptText));
            rawAnswer = llmResp != null && llmResp.content() != null
                    ? llmResp.content().text() : "";
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "ExecutionFeedbackCorrector",
                    question, promptText, rawAnswer, llmStart);
        } catch (Exception e) {
            log.warn("ExecutionFeedbackCorrector LLM call failed (trigger={}): {}",
                    triggerType, e.getMessage());
            PipelineTrace.attr("adopted", false);
            PipelineTrace.attr("rejectReason", "LLM_CALL_FAILED");
            PipelineTrace.summary("修正模型调用异常，保留原结果");
            return CorrectionResult.rejected(triggerType, "LLM_CALL_FAILED", null);
        }

        if (S2SqlGuardrailHelper.isAbstentionResponse(rawAnswer)) {
            PipelineTrace.attr("adopted", false);
            PipelineTrace.attr("rejectReason", "MODEL_ABSTAINED");
            PipelineTrace.summary("模型未提出明确修正 SQL（NONE），保留原结果");
            return CorrectionResult.rejected(triggerType, "MODEL_ABSTAINED", null);
        }

        String candidateSql = S2SqlGuardrailHelper.extractCandidateSqlFromRawText(rawAnswer);
        if (StringUtils.isBlank(candidateSql)) {
            candidateSql = S2SqlGuardrailHelper.cleanCandidateSql(rawAnswer);
        }
        if (StringUtils.isBlank(candidateSql)) {
            PipelineTrace.attr("adopted", false);
            PipelineTrace.attr("rejectReason", "EMPTY_CANDIDATE_SQL");
            PipelineTrace.summary("未能提取有效修正 SQL，保留原结果");
            return CorrectionResult.rejected(triggerType, "EMPTY_CANDIDATE_SQL", null);
        }

        // Four-layer safety guardrail validation + intent preservation guards
        String guardrailReject = validateGuardrails(candidateSql, originalSql, parseInfo, dsSchema,
                question, triggerType);
        if (guardrailReject != null) {
            log.warn("ExecutionFeedbackCorrector rejected candidate SQL [{}] due to {}: {}",
                    candidateSql, guardrailReject, triggerType);
            PipelineTrace.attr("adopted", false);
            PipelineTrace.attr("rejectReason", guardrailReject);
            PipelineTrace.attr("candidateSql", candidateSql);
            PipelineTrace.summary("护栏拦截(" + guardrailReject + ")，保留原结果");
            return CorrectionResult.rejected(triggerType, guardrailReject, candidateSql);
        }

        // Isolated re-execution (never mutates parseInfo.getSqlInfo() before adoption)
        SemanticQueryResp retryResp;
        long retryStart = System.currentTimeMillis();
        try {
            retryResp = reExecuteIsolated(executeContext, candidateSql);
        } catch (Exception e) {
            log.warn("ExecutionFeedbackCorrector isolated re-execution failed for SQL [{}]: {}",
                    candidateSql, e.getMessage());
            PipelineTrace.attr("adopted", false);
            PipelineTrace.attr("rejectReason", "REEXECUTE_EXCEPTION");
            PipelineTrace.attr("candidateSql", candidateSql);
            PipelineTrace.summary("重执行抛出异常，保留原结果");
            return CorrectionResult.rejected(triggerType, "REEXECUTE_EXCEPTION", candidateSql);
        }
        long retryCostMs = System.currentTimeMillis() - retryStart;

        int retriedRowCount = retryResp != null && retryResp.getResultList() != null
                ? retryResp.getResultList().size() : 0;
        PipelineTrace.attr("retriedRowCount", retriedRowCount);
        PipelineTrace.attr("candidateSql", candidateSql);

        if (retryResp == null || StringUtils.isNotBlank(retryResp.getErrorMsg())) {
            String reason = retryResp == null ? "REEXECUTE_NULL" : "REEXECUTE_ERROR_MSG";
            PipelineTrace.attr("adopted", false);
            PipelineTrace.attr("rejectReason", reason);
            PipelineTrace.summary("重执行失败(" + reason + ")，保留原结果");
            return CorrectionResult.rejected(triggerType, reason, candidateSql);
        }

        // Scenario-specific conservative adoption check
        DataInterpretHelper.InterpretOutcome verifiedOutcome = null;
        String adoptionReject = evaluateAdoption(triggerType, question, candidateSql, retryResp,
                originalAllNullCount);
        if (adoptionReject != null) {
            PipelineTrace.attr("adopted", false);
            PipelineTrace.attr("rejectReason", adoptionReject);
            PipelineTrace.summary("重执行结果未达采纳标准(" + adoptionReject + ")，保留原结果");
            return CorrectionResult.rejected(triggerType, adoptionReject, candidateSql);
        }

        if (TRIGGER_INTERPRET_MISMATCH.equals(triggerType)) {
            ExecuteContext probeContext = buildProbeContext(executeContext, candidateSql, retryResp);
            try {
                verifiedOutcome = reInterpretFn.apply(probeContext);
            } catch (Exception e) {
                log.warn("ExecutionFeedbackCorrector secondary verification failed: {}",
                        e.getMessage());
                PipelineTrace.attr("adopted", false);
                PipelineTrace.attr("rejectReason", "SECONDARY_VERIFY_EXCEPTION");
                PipelineTrace.summary("二次解读校验异常，保守放弃修正");
                return CorrectionResult.rejected(triggerType, "SECONDARY_VERIFY_EXCEPTION",
                        candidateSql);
            }
            if (verifiedOutcome == null
                    || !DataInterpretHelper.STATUS_PASS.equals(verifiedOutcome.getStatus())) {
                String verifiedStatus = verifiedOutcome == null
                        ? "NULL" : verifiedOutcome.getStatus();
                PipelineTrace.attr("adopted", false);
                PipelineTrace.attr("rejectReason", "SECONDARY_VERIFY_" + verifiedStatus);
                PipelineTrace.summary("二次解读未收敛为 PASS（" + verifiedStatus + "），保守放弃修正");
                return CorrectionResult.rejected(triggerType, "SECONDARY_VERIFY_" + verifiedStatus,
                        candidateSql);
            }
        }

        // Commit adoption atomically across QueryResult, SqlInfo, Exemplar, ChatContext, ChatMemory
        commitAdoption(executeContext, candidateSql, retryResp, retryCostMs);
        PipelineTrace.attr("adopted", true);
        PipelineTrace.sql("修正后语义 SQL", candidateSql);
        PipelineTrace.summary("执行反馈修正已采纳（" + triggerType + "，" + originalRowCount
                + " 行 → " + retriedRowCount + " 行）");
        log.info("ExecutionFeedbackCorrector adopted SQL correction (trigger={}, queryId={}, "
                        + "rows {} -> {}): [{}] -> [{}]",
                triggerType,
                executeContext.getRequest() != null ? executeContext.getRequest().getQueryId() : null,
                originalRowCount, retriedRowCount, originalSql, candidateSql);
        return CorrectionResult.adopted(triggerType, candidateSql, verifiedOutcome);
    }

    DetectedAnomaly detectPreInterpretAnomaly(ExecuteContext executeContext,
            ExecuteCorrectionConfig config) {
        QueryResult response = executeContext.getResponse();
        if (response == null) {
            return null;
        }
        String originalSql = resolveOriginalS2Sql(executeContext.getParseInfo());
        String question = DataInterpretHelper.resolveQuestion(executeContext);

        // 1. Execution error (QueryState != SUCCESS or JDBC errorMsg populated)
        if (config.isTriggerEnabled(TRIGGER_EXECUTION_ERROR)
                && (!QueryState.SUCCESS.equals(response.getQueryState())
                        || StringUtils.isNotBlank(response.getErrorMsg()))) {
            StringBuilder evidence = new StringBuilder();
            evidence.append("SQL execution failed (queryState=").append(response.getQueryState())
                    .append(").");
            if (StringUtils.isNotBlank(response.getErrorMsg())) {
                evidence.append(" Error message: ").append(response.getErrorMsg().trim());
            }
            if (executeContext.getParseInfo() != null
                    && executeContext.getParseInfo().getSqlInfo() != null
                    && StringUtils.isNotBlank(
                            executeContext.getParseInfo().getSqlInfo().getQuerySQL())) {
                evidence.append("\nFailed Physical SQL: ")
                        .append(executeContext.getParseInfo().getSqlInfo().getQuerySQL().trim());
            }
            return new DetectedAnomaly(TRIGGER_EXECUTION_ERROR, evidence.toString(), 0);
        }

        // 2. Empty tabular result (0 rows)
        if (config.isTriggerEnabled(TRIGGER_EMPTY_RESULT)
                && DataInterpretHelper.isEmptyTabularResult(response)) {
            if (isFutureTimeFilter(question, originalSql, executeContext.getParseInfo())) {
                PipelineTrace.attr("skipReason", "FUTURE_TIME_FILTER");
                log.info("ExecutionFeedbackCorrector skipped EMPTY_RESULT for future time query: {}",
                        question);
                return null;
            }
            String conditionHint = DataInterpretHelper.extractConditionHint(
                    originalSql, executeContext);
            StringBuilder evidence = new StringBuilder("The executed SQL returned 0 rows.");
            if (StringUtils.isNotBlank(conditionHint)) {
                evidence.append(" Applied filter condition: ").append(conditionHint).append(".");
            }
            evidence.append(" Check ONLY whether there is a clear date-format mismatch "
                    + "(e.g., yyyyMMdd vs yyyy-MM-dd) or filter-value formatting mismatch. "
                    + "NEVER alter the user's explicit year/time period, substitute entities, "
                    + "or drop WHERE conditions just to force non-empty rows; output NONE if "
                    + "the SQL already faithfully matches #Question.");
            return new DetectedAnomaly(TRIGGER_EMPTY_RESULT, evidence.toString(), 0);
        }

        // 3. All-NULL metric columns
        if (config.isTriggerEnabled(TRIGGER_ALL_NULL_METRICS)
                && CollectionUtils.isNotEmpty(response.getQueryColumns())
                && CollectionUtils.isNotEmpty(response.getQueryResults())) {
            List<String> allNullCols = DataInterpretHelper.findAllNullMetricColumns(
                    response.getQueryColumns(), response.getQueryResults());
            if (!allNullCols.isEmpty()) {
                if (isFutureTimeFilter(question, originalSql, executeContext.getParseInfo())) {
                    PipelineTrace.attr("skipReason", "FUTURE_TIME_FILTER");
                    log.info("ExecutionFeedbackCorrector skipped ALL_NULL_METRICS for future time "
                            + "query: {}", question);
                    return null;
                }
                String conditionHint = DataInterpretHelper.extractConditionHint(
                        originalSql, executeContext);
                StringBuilder evidence = new StringBuilder(
                        "The query returned rows, but all values are NULL for metric column(s): ")
                        .append(String.join(", ", allNullCols)).append(".");
                if (StringUtils.isNotBlank(conditionHint)) {
                    evidence.append(" Applied filter condition: ").append(conditionHint).append(".");
                }
                evidence.append(" Output NONE if the SQL is already accurate and the requested "
                        + "entity/time simply has no matching records.");
                return new DetectedAnomaly(TRIGGER_ALL_NULL_METRICS, evidence.toString(),
                        allNullCols.size());
            }
        }

        // 4. Deterministic missing time filter rule check
        if (config.isTriggerEnabled(TRIGGER_MISSING_TIME_FILTER)) {
            String missingTimeHint = DataInterpretHelper.detectMissingTimeFilterHint(
                    question, originalSql);
            if (StringUtils.isNotBlank(missingTimeHint)) {
                return new DetectedAnomaly(TRIGGER_MISSING_TIME_FILTER, missingTimeHint, 0);
            }
        }

        return null;
    }

    String checkCommonGuards(ExecuteContext executeContext, int maxRounds) {
        if (executeContext == null || executeContext.getResponse() == null) {
            return "EMPTY_CONTEXT";
        }
        ChatExecuteReq request = executeContext.getRequest();
        if (request == null) {
            return "EMPTY_REQUEST";
        }
        if (request.isDecompositionChild()) {
            return "DECOMPOSITION_CHILD";
        }
        if (request.getParseId() > 1) {
            return "NON_PRIMARY_PARSE_ID";
        }
        if (executeContext.getResultCorrectionRounds() >= maxRounds) {
            return "MAX_ROUNDS_REACHED";
        }
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        if (parseInfo == null) {
            return "NO_PARSE_INFO";
        }
        if (PlainTextParser.QUERY_MODE.equals(parseInfo.getQueryMode())) {
            return "PLAIN_TEXT_MODE";
        }
        if (StringUtils.isBlank(resolveOriginalS2Sql(parseInfo))) {
            return "NO_S2SQL";
        }
        return null;
    }

    String validateGuardrails(String candidateSql, String originalSql,
            SemanticParseInfo parseInfo, DataSetSchema dsSchema) {
        return validateGuardrails(candidateSql, originalSql, parseInfo, dsSchema, null, null);
    }

    String validateGuardrails(String candidateSql, String originalSql,
            SemanticParseInfo parseInfo, DataSetSchema dsSchema,
            String question, String triggerType) {
        // 1. Read-only SELECT syntax check
        if (!S2SqlGuardrailHelper.isReadOnlySelect(candidateSql)) {
            return "INVALID_OR_NON_SELECT_SQL";
        }

        // 2. Normalized SQL equivalence check (preserves LIMIT / GROUP BY / ORDER BY direction)
        if (S2SqlGuardrailHelper.isEquivalentSql(candidateSql, originalSql)) {
            return "EQUIVALENT_SQL";
        }

        // 3. Base table set check
        Set<String> validTables = S2SqlGuardrailHelper.collectValidTables(parseInfo, originalSql);
        Set<String> candidateTables;
        try {
            candidateTables = SqlSelectHelper.getAllTableNames(candidateSql);
        } catch (Exception e) {
            return "TABLE_PARSE_FAILED";
        }
        if (candidateTables.isEmpty() && !validTables.isEmpty()) {
            return "MISSING_BASE_TABLE";
        }
        if (!validTables.isEmpty()) {
            for (String table : candidateTables) {
                if (!validTables.contains(S2SqlGuardrailHelper.cleanTableName(table))) {
                    return "INVALID_TABLE:" + table;
                }
            }
        }

        // 4a. Schema column validation (block newly introduced hallucinated columns)
        if (dsSchema != null) {
            boolean allowAbbreviationVariants = isRuleCorrectorEnabled();
            S2SqlSchemaValidator.ValidationResult candidateValidation =
                    S2SqlSchemaValidator.validate(candidateSql, dsSchema, allowAbbreviationVariants);
            if (!candidateValidation.isValid()) {
                S2SqlSchemaValidator.ValidationResult originalValidation =
                        S2SqlSchemaValidator.validate(originalSql, dsSchema,
                                allowAbbreviationVariants);
                Set<String> originalUnmatched = new HashSet<>(
                        originalValidation.getUnmatchedFields() == null
                                ? Collections.emptyList()
                                : originalValidation.getUnmatchedFields());
                List<String> newlyIntroduced = new ArrayList<>();
                for (String field : candidateValidation.getUnmatchedFields()) {
                    if (!originalUnmatched.contains(field)) {
                        newlyIntroduced.add(field);
                    }
                }
                if (!newlyIntroduced.isEmpty()) {
                    return "INVALID_COLUMNS:" + newlyIntroduced;
                }
            }
        }

        // 4b. Semantic / aggregate construct validation
        Set<String> candidateViolations = S2SqlGuardrailHelper.findSemanticViolations(
                candidateSql, dsSchema, validTables);
        if (!candidateViolations.isEmpty()) {
            Set<String> originalViolations = S2SqlGuardrailHelper.findSemanticViolations(
                    originalSql, dsSchema, validTables);
            List<String> newlyIntroduced = new ArrayList<>();
            for (String violation : candidateViolations) {
                if (!originalViolations.contains(violation)) {
                    newlyIntroduced.add(violation);
                }
            }
            if (!newlyIntroduced.isEmpty()) {
                return "SEMANTIC_VIOLATIONS:" + newlyIntroduced;
            }
        }

        // 5a. Explicit year preservation guard: block altering user-specified 4-digit years
        if (StringUtils.isNotBlank(question) && StringUtils.isNotBlank(originalSql)) {
            Set<String> questionYears = extractYears(question);
            Set<String> originalYears = extractYears(originalSql);
            Set<String> sharedYears = new LinkedHashSet<>(questionYears);
            sharedYears.retainAll(originalYears);
            if (!sharedYears.isEmpty()) {
                Set<String> candidateYears = extractYears(candidateSql);
                List<String> missingYears = new ArrayList<>();
                for (String year : sharedYears) {
                    if (!candidateYears.contains(year)) {
                        missingYears.add(year);
                    }
                }
                if (!missingYears.isEmpty()) {
                    return "ALTERED_EXPLICIT_YEAR:" + missingYears;
                }
            }
        }

        // 5b. Prevent dropping WHERE clause or rewriting date comparisons into YEAR()/MONTH()
        //     on EMPTY_RESULT / ALL_NULL_METRICS
        boolean isEmptyOrNullTrigger = TRIGGER_EMPTY_RESULT.equals(triggerType)
                || TRIGGER_ALL_NULL_METRICS.equals(triggerType);
        if (isEmptyOrNullTrigger && StringUtils.isNotBlank(originalSql)) {
            if (WHERE_KEYWORD_PATTERN.matcher(originalSql).find()
                    && !WHERE_KEYWORD_PATTERN.matcher(candidateSql).find()) {
                return "DROPPED_WHERE_CLAUSE";
            }
            if (!DATE_FUNC_PATTERN.matcher(originalSql).find()
                    && DATE_FUNC_PATTERN.matcher(candidateSql).find()) {
                return "DATE_FUNCTION_REWRITE";
            }
        }

        return null;
    }

    boolean isFutureTimeFilter(String question, String sql, SemanticParseInfo parseInfo) {
        LocalDate currentDate = parseCurrentDate(parseInfo);
        if (currentDate == null) {
            return false;
        }
        if (StringUtils.isNotBlank(sql)) {
            Matcher boundMatcher = ISO_DATE_LOWER_BOUND_PATTERN.matcher(sql);
            while (boundMatcher.find()) {
                try {
                    LocalDate lowerBound = LocalDate.parse(boundMatcher.group(1));
                    if (lowerBound.isAfter(currentDate)) {
                        return true;
                    }
                } catch (Exception ignored) {
                    // ignore unparseable date literal
                }
            }
        }
        if (StringUtils.isNotBlank(question) && StringUtils.isNotBlank(sql)) {
            Set<String> sharedYears = new LinkedHashSet<>(extractYears(question));
            sharedYears.retainAll(extractYears(sql));
            if (!sharedYears.isEmpty()) {
                boolean allFuture = true;
                for (String yearStr : sharedYears) {
                    try {
                        if (Integer.parseInt(yearStr) <= currentDate.getYear()) {
                            allFuture = false;
                            break;
                        }
                    } catch (NumberFormatException ignored) {
                        allFuture = false;
                        break;
                    }
                }
                if (allFuture) {
                    return true;
                }
            }
        }
        return false;
    }

    private LocalDate parseCurrentDate(SemanticParseInfo parseInfo) {
        String raw = DataInterpretHelper.resolveCurrentDate(parseInfo);
        if (StringUtils.isNotBlank(raw)) {
            try {
                return LocalDate.parse(raw.trim().substring(0, Math.min(10, raw.trim().length())));
            } catch (Exception ignored) {
                // fallback to LocalDate.now()
            }
        }
        return LocalDate.now();
    }

    private static Set<String> extractYears(String text) {
        Set<String> years = new LinkedHashSet<>();
        if (StringUtils.isBlank(text)) {
            return years;
        }
        Matcher matcher = FOUR_DIGIT_YEAR_PATTERN.matcher(text);
        while (matcher.find()) {
            years.add(matcher.group(1));
        }
        return years;
    }

    private SemanticQueryResp reExecuteIsolated(ExecuteContext executeContext, String candidateSql)
            throws Exception {
        SemanticLayerService semanticLayer = resolveSemanticLayerService();
        if (semanticLayer == null) {
            return null;
        }
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        SqlInfo isolatedSqlInfo = new SqlInfo();
        if (parseInfo.getSqlInfo() != null) {
            isolatedSqlInfo.setParsedS2SQL(parseInfo.getSqlInfo().getParsedS2SQL());
        }
        isolatedSqlInfo.setCorrectedS2SQL(candidateSql);
        // Critical: clear physical SQL so S2SemanticLayerService re-translates candidateSql
        isolatedSqlInfo.setTranslatedQuerySQL(null);
        isolatedSqlInfo.setQuerySQL(null);
        isolatedSqlInfo.setCorrectedQuerySQL(null);

        QuerySqlReq retryReq = QuerySqlReq.builder().sql(candidateSql).build();
        retryReq.setSqlInfo(isolatedSqlInfo);
        retryReq.setDataSetId(parseInfo.getDataSetId());
        retryReq.setIsLimit(executeContext.getIsLimit());

        User user = executeContext.getRequest() != null
                && executeContext.getRequest().getUser() != null
                ? executeContext.getRequest().getUser()
                : User.getDefaultUser();
        return semanticLayer.queryByReq(retryReq, user);
    }

    String evaluateAdoption(String triggerType, String question, String candidateSql,
            SemanticQueryResp retryResp, int originalAllNullCount) {
        List<QueryColumn> cols = retryResp.getColumns();
        List<Map<String, Object>> rows = retryResp.getResultList();
        if (CollectionUtils.isEmpty(cols) || CollectionUtils.isEmpty(rows)) {
            return "RETRIED_EMPTY_RESULT";
        }
        List<String> newAllNullCols = DataInterpretHelper.findAllNullMetricColumns(cols, rows);
        if (TRIGGER_EXECUTION_ERROR.equals(triggerType)
                || TRIGGER_EMPTY_RESULT.equals(triggerType)) {
            if (!newAllNullCols.isEmpty()) {
                return "RETRIED_ALL_NULL_METRICS";
            }
            return null;
        }
        if (TRIGGER_ALL_NULL_METRICS.equals(triggerType)) {
            if (newAllNullCols.size() >= originalAllNullCount) {
                return "ALL_NULL_NOT_REDUCED";
            }
            return null;
        }
        if (TRIGGER_MISSING_TIME_FILTER.equals(triggerType)) {
            String remainingTimeHint = DataInterpretHelper.detectMissingTimeFilterHint(
                    question, candidateSql);
            if (StringUtils.isNotBlank(remainingTimeHint)) {
                return "TIME_FILTER_STILL_MISSING";
            }
            if (!newAllNullCols.isEmpty()) {
                return "RETRIED_ALL_NULL_METRICS";
            }
            return null;
        }
        // For TRIGGER_INTERPRET_MISMATCH, basic non-empty check passes here; secondary
        // interpretation check runs next in executeCorrectionLoop.
        return null;
    }

    private ExecuteContext buildProbeContext(ExecuteContext originalContext, String candidateSql,
            SemanticQueryResp retryResp) {
        ExecuteContext probe = new ExecuteContext(originalContext.getRequest());
        probe.setAgent(originalContext.getAgent());
        probe.setIsLimit(originalContext.getIsLimit());
        probe.setResultCorrectionRounds(originalContext.getResultCorrectionRounds());

        SemanticParseInfo probeParseInfo = new SemanticParseInfo();
        BeanUtils.copyProperties(originalContext.getParseInfo(), probeParseInfo);
        SqlInfo probeSqlInfo = new SqlInfo();
        if (originalContext.getParseInfo().getSqlInfo() != null) {
            BeanUtils.copyProperties(originalContext.getParseInfo().getSqlInfo(), probeSqlInfo);
        }
        probeSqlInfo.setCorrectedS2SQL(candidateSql);
        probeSqlInfo.setTranslatedQuerySQL(retryResp.getSql());
        probeSqlInfo.setQuerySQL(retryResp.getSql());
        probeSqlInfo.setCorrectedQuerySQL(null);
        probeParseInfo.setSqlInfo(probeSqlInfo);
        probe.setParseInfo(probeParseInfo);

        QueryResult probeResult = new QueryResult();
        BeanUtils.copyProperties(originalContext.getResponse(), probeResult);
        probeResult.setQueryColumns(retryResp.getColumns());
        probeResult.setQueryResults(retryResp.getResultList());
        probeResult.setQueryState(QueryState.SUCCESS);
        probeResult.setErrorMsg(null);
        probeResult.setQueryAuthorization(retryResp.getQueryAuthorization());
        probeResult.setQuerySql(StringUtils.defaultIfBlank(retryResp.getSql(), candidateSql));
        probeResult.setTextResult(ResultFormatter.transform2TextNew(
                retryResp.getColumns(), retryResp.getResultList()));
        probeResult.setTextSummary(null);
        probeResult.setInterpretStatus(null);
        probeResult.setInterpretRelevance(null);
        probeResult.setInterpretWarning(null);
        probeResult.setChatContext(probeParseInfo);
        probe.setResponse(probeResult);
        return probe;
    }

    private void commitAdoption(ExecuteContext executeContext, String candidateSql,
            SemanticQueryResp retryResp, long retryCostMs) {
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        QueryResult response = executeContext.getResponse();

        // 1. Update parseInfo.sqlInfo
        SqlInfo sqlInfo = parseInfo.getSqlInfo();
        if (sqlInfo == null) {
            sqlInfo = new SqlInfo();
            parseInfo.setSqlInfo(sqlInfo);
        }
        sqlInfo.setCorrectedS2SQL(candidateSql);
        if (StringUtils.isNotBlank(retryResp.getSql())) {
            sqlInfo.setTranslatedQuerySQL(retryResp.getSql());
            sqlInfo.setQuerySQL(retryResp.getSql());
        } else {
            sqlInfo.setTranslatedQuerySQL(null);
            sqlInfo.setQuerySQL(null);
        }
        sqlInfo.setCorrectedQuerySQL(null);

        // 2. Sync Text2SQLExemplar in parseInfo.properties
        syncExemplarSql(parseInfo, candidateSql);

        // 3. Update QueryResult
        response.setQueryColumns(retryResp.getColumns());
        response.setQueryResults(retryResp.getResultList());
        response.setQueryState(QueryState.SUCCESS);
        response.setErrorMsg(null);
        response.setQueryAuthorization(retryResp.getQueryAuthorization());
        response.setQuerySql(StringUtils.defaultIfBlank(retryResp.getSql(), candidateSql));
        response.setTextResult(ResultFormatter.transform2TextNew(
                retryResp.getColumns(), retryResp.getResultList()));
        response.setChatContext(parseInfo);
        if (response.getQueryTimeCost() != null) {
            response.setQueryTimeCost(response.getQueryTimeCost() + retryCostMs);
        } else {
            response.setQueryTimeCost(retryCostMs);
        }

        // 4. Sync ChatContext
        ChatExecuteReq request = executeContext.getRequest();
        if (request != null && !request.isDecompositionChild() && request.getChatId() != null) {
            try {
                ChatContextService chatContextService = resolveChatContextService();
                if (chatContextService != null) {
                    ChatContext chatCtx = chatContextService.getOrCreateContext(request.getChatId());
                    if (chatCtx != null) {
                        chatCtx.setParseInfo(parseInfo);
                        chatContextService.updateContext(chatCtx);
                    }
                }
            } catch (Exception e) {
                log.warn("ExecutionFeedbackCorrector failed to sync ChatContext for chatId={}",
                        request.getChatId(), e);
            }
        }

        // 5. Sync ChatMemory.s2sql so original broken SQL does not pollute few-shot store
        if (request != null && request.getQueryId() != null) {
            try {
                MemoryService memoryService = resolveMemoryService();
                if (memoryService != null) {
                    List<ChatMemory> memories = memoryService.getMemories(
                            ChatMemoryFilter.builder().queryId(request.getQueryId()).build());
                    if (CollectionUtils.isNotEmpty(memories)) {
                        User user = request.getUser() != null
                                ? request.getUser() : User.getDefaultUser();
                        for (ChatMemory memory : memories) {
                            if (memory == null || memory.getId() == null) {
                                continue;
                            }
                            ChatMemoryUpdateReq updateReq = ChatMemoryUpdateReq.builder()
                                    .id(memory.getId())
                                    .s2sql(candidateSql)
                                    .build();
                            memoryService.updateMemory(updateReq, user);
                        }
                        PipelineTrace.attr("syncedMemoryCount", memories.size());
                    }
                }
            } catch (Exception e) {
                log.warn("ExecutionFeedbackCorrector failed to sync ChatMemory for queryId={}",
                        request.getQueryId(), e);
            }
        }
    }

    private void syncExemplarSql(SemanticParseInfo parseInfo, String candidateSql) {
        if (parseInfo == null || parseInfo.getProperties() == null
                || StringUtils.isBlank(candidateSql)) {
            return;
        }
        Object raw = parseInfo.getProperties().get(Text2SQLExemplar.PROPERTY_KEY);
        if (raw == null) {
            return;
        }
        Text2SQLExemplar exemplar = null;
        if (raw instanceof Text2SQLExemplar) {
            exemplar = (Text2SQLExemplar) raw;
        } else if (raw instanceof Map) {
            try {
                exemplar = JsonUtil.toObject(JsonUtil.toString(raw), Text2SQLExemplar.class);
            } catch (Exception e) {
                log.debug("Failed to deserialize Text2SQLExemplar for sync: {}", e.getMessage());
            }
        }
        if (exemplar != null) {
            exemplar.setSql(candidateSql);
            parseInfo.getProperties().put(Text2SQLExemplar.PROPERTY_KEY, exemplar);
        }
    }

    private String buildCorrectionPrompt(String question, String originalSql,
            SemanticParseInfo parseInfo, String fullSchema, String triggerType,
            String diagnosticEvidence) {
        String currentDate = DataInterpretHelper.resolveCurrentDate(parseInfo);
        String latestDataTime = DataInterpretHelper.resolveLatestDataTime(parseInfo);
        StringBuilder sb = new StringBuilder();
        sb.append("# Role\n");
        sb.append("You are an expert semantic SQL (S2SQL) debugger.\n\n");
        sb.append("# Task\n");
        sb.append("The previous S2SQL produced an abnormal or mismatched execution result. ")
                .append("Analyze the execution feedback carefully and fix the S2SQL using ONLY ")
                .append("exact table and column names from `#Schema`.\n\n");
        sb.append("# Rules\n");
        sb.append("1. Output ONLY a single valid read-only SELECT S2SQL statement (no explanation, ")
                .append("no markdown commentary). If you are NOT confident how to fix it or the ")
                .append("empty/error result cannot be fixed within `#Schema`, output strictly: NONE\n");
        sb.append("2. Keep the exact same dataset table name from `#Schema`. NEVER invent or ")
                .append("translate column names; wrap non-ASCII identifiers in backticks.\n");
        sb.append("3. NEVER place metrics or aggregate functions (SUM/AVG/COUNT/etc.) in WHERE ")
                .append("or GROUP BY; use HAVING only with proper GROUP BY.\n");
        sb.append("4. Make minimal, targeted fixes ONLY for genuine SQL bugs ")
                .append("(syntax/aggregation errors, missing required time filter or grouping, ")
                .append("date format mismatch such as yyyyMMdd vs yyyy-MM-dd, or clear value ")
                .append("formatting mismatch).\n");
        sb.append("5. STRICT INTENT PRESERVATION: NEVER alter the user's explicitly requested ")
                .append("year or time range (e.g., never change 2099 to 2026), NEVER substitute ")
                .append("a requested entity/department with another, and NEVER remove WHERE ")
                .append("conditions just to force non-empty rows. If the previous SQL faithfully ")
                .append("matches `#Question` and simply has no matching data, output strictly: NONE\n");
        sb.append("6. Keep explicit date range comparisons (`>=`, `<=`, `>`, `<`) with date ")
                .append("literals matching `#Schema` FORMAT; NEVER rewrite date range filters ")
                .append("into functions like `YEAR(...)`, `MONTH(...)`, or `DATE_FORMAT(...)`.\n\n");
        sb.append("#Question: ").append(StringUtils.defaultString(question)).append("\n");
        sb.append("#CurrentDate: ").append(StringUtils.defaultString(currentDate)).append("\n");
        if (StringUtils.isNotBlank(latestDataTime)) {
            sb.append("#LatestDataTime: ").append(latestDataTime).append("\n");
        }
        sb.append("#Schema: ").append(StringUtils.defaultString(fullSchema)).append("\n");
        sb.append("#PreviousS2SQL: ").append(StringUtils.defaultString(originalSql)).append("\n");
        sb.append("#TriggerType: ").append(StringUtils.defaultString(triggerType)).append("\n");
        sb.append("#ExecutionFeedback:\n").append(StringUtils.defaultString(diagnosticEvidence))
                .append("\n\n#CorrectedS2SQL:");
        return sb.toString();
    }

    private String resolveFullSchemaText(SemanticParseInfo parseInfo, DataSetSchema dsSchema) {
        if (parseInfo != null && parseInfo.getProperties() != null) {
            Object raw = parseInfo.getProperties().get(Text2SQLExemplar.PROPERTY_KEY);
            if (raw instanceof Text2SQLExemplar exemplar
                    && StringUtils.isNotBlank(exemplar.getDbSchema())) {
                return exemplar.getDbSchema().trim();
            }
            if (raw instanceof Map<?, ?> map) {
                Object dbSchema = map.get("dbSchema");
                if (dbSchema != null && StringUtils.isNotBlank(String.valueOf(dbSchema))) {
                    return String.valueOf(dbSchema).trim();
                }
            }
        }
        return S2SqlGuardrailHelper.buildFallbackSchema(parseInfo, dsSchema);
    }

    private String resolveOriginalS2Sql(SemanticParseInfo parseInfo) {
        if (parseInfo == null || parseInfo.getSqlInfo() == null) {
            return "";
        }
        if (StringUtils.isNotBlank(parseInfo.getSqlInfo().getCorrectedS2SQL())) {
            return parseInfo.getSqlInfo().getCorrectedS2SQL().trim();
        }
        if (StringUtils.isNotBlank(parseInfo.getSqlInfo().getParsedS2SQL())) {
            return parseInfo.getSqlInfo().getParsedS2SQL().trim();
        }
        return "";
    }

    protected ChatLanguageModel resolveCorrectionModel(Agent agent) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return null;
        }
        String[] appKeyPriority = new String[] {
                LLMSqlCorrector.APP_KEY,
                DataInterpretProcessor.APP_KEY,
                OnePassSCSqlGenStrategy.APP_KEY
        };
        for (String key : appKeyPriority) {
            ChatApp app = agent.getChatAppConfig().get(key);
            if (app == null) {
                continue;
            }
            ChatModelConfig modelConfig = resolveChatModelConfig(app);
            if (hasValidModelConfig(modelConfig)) {
                return ModelProvider.getChatModel(modelConfig);
            }
        }
        return null;
    }

    private ChatModelConfig resolveChatModelConfig(ChatApp app) {
        if (app.getChatModelConfig() != null) {
            return app.getChatModelConfig();
        }
        if (app.getChatModelId() != null) {
            try {
                return ModelConfigHelper.getChatModelConfig(app);
            } catch (Exception e) {
                log.debug("Failed to hydrate ChatModelConfig (modelId={}): {}",
                        app.getChatModelId(), e.getMessage());
            }
        }
        return null;
    }

    private boolean hasValidModelConfig(ChatModelConfig config) {
        return config != null
                && StringUtils.isNotBlank(config.getProvider())
                && StringUtils.isNotBlank(config.getBaseUrl())
                && StringUtils.isNotBlank(config.getModelName());
    }

    protected ExecuteCorrectionConfig resolveConfig() {
        try {
            return ContextUtils.getBean(ExecuteCorrectionConfig.class);
        } catch (Exception e) {
            return null;
        }
    }

    protected SemanticLayerService resolveSemanticLayerService() {
        try {
            return ContextUtils.getBean(SemanticLayerService.class);
        } catch (Exception e) {
            return null;
        }
    }

    protected DataSetSchema resolveDataSetSchema(Long dataSetId) {
        if (dataSetId == null) {
            return null;
        }
        try {
            SemanticLayerService service = resolveSemanticLayerService();
            return service == null ? null : service.getDataSetSchema(dataSetId);
        } catch (Exception e) {
            log.debug("Failed to load DataSetSchema for dataSetId={}: {}",
                    dataSetId, e.getMessage());
            return null;
        }
    }

    protected ChatContextService resolveChatContextService() {
        try {
            return ContextUtils.getBean(ChatContextService.class);
        } catch (Exception e) {
            return null;
        }
    }

    protected MemoryService resolveMemoryService() {
        try {
            return ContextUtils.getBean(MemoryService.class);
        } catch (Exception e) {
            return null;
        }
    }

    protected boolean isRuleCorrectorEnabled() {
        try {
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            if (parserConfig == null) {
                return false;
            }
            return Boolean.parseBoolean(
                    parserConfig.getParameterValue(ParserConfig.PARSER_RULE_CORRECTOR_ENABLE));
        } catch (Exception e) {
            return false;
        }
    }
}
