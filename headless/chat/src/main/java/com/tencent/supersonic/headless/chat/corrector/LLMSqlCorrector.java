package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.jsqlparser.SqlValidHelper;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Constants;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.pojo.enums.DataFormatTypeEnum;
import com.tencent.supersonic.common.prompt.PromptDefinition;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.PromptSource;
import com.tencent.supersonic.common.prompt.PromptTraceContext;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.common.prompt.SchemaLanguageDetector;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaItem;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.parser.llm.S2SqlSchemaValidator;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.AiServices;
import lombok.Data;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.util.CollectionUtils;

import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_FORMAT_JSON_TYPE;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_RULE_CORRECTOR_ENABLE;

@Slf4j
public class LLMSqlCorrector extends BaseSemanticCorrector {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "S2SQL_CORRECTOR";
    private static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    private static final Pattern LEGACY_SINGLE_BRACE_PATTERN = Pattern.compile(
            "(?<!\\{)\\{(question|query|schema|sql|inputSql|input_sql|sideInfo|currentDate)\\}(?!\\})");
    private static final Pattern THINK_BLOCK_PATTERN =
            Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern CODE_FENCE_PATTERN =
            Pattern.compile("(?is)```(?:json|sql)?\\s*(.*?)\\s*```");
    private static final Pattern POSITIVE_OPINION_PATTERN =
            Pattern.compile("(?i)(?:\\bopinion\\b\\s*[:=]\\s*[\"']?positive[\"']?|^\\s*positive\\s*$)");
    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
            "sum", "count", "avg", "min", "max", "count_distinct",
            "stddev", "stddev_pop", "stddev_samp", "variance", "var_pop", "var_samp",
            "group_concat", "string_agg", "array_agg", "listagg");

    public LLMSqlCorrector() {
        ChatAppManager.register(APP_KEY, ChatApp.builder().prompt(INSTRUCTION).name("语义SQL修正")
                .appModule(AppModule.CHAT).description("通过大模型对解析S2SQL做二次修正")
                .enable(false).build());
    }

    @Data
    @ToString
    static class SemanticSql {
        @Description("either positive or negative")
        private String opinion;

        @Description("corrected sql if negative")
        private String sql;
    }

    interface SemanticSqlExtractor {
        SemanticSql generateSemanticSql(String text);
    }

    @Override
    public void doCorrect(ChatQueryContext chatQueryContext, SemanticParseInfo semanticParseInfo) {
        if (chatQueryContext == null || chatQueryContext.getRequest() == null
                || semanticParseInfo == null || semanticParseInfo.getSqlInfo() == null) {
            return;
        }
        if (chatQueryContext.getRequest().getText2SQLType() == null
                || !chatQueryContext.getRequest().getText2SQLType().enableLLM()) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.summary("未启用 LLM Text2SQL，跳过语义 SQL 修正");
            return;
        }
        Map<String, ChatApp> chatAppConfig = chatQueryContext.getRequest().getChatAppConfig();
        ChatApp chatApp = chatAppConfig == null ? null : chatAppConfig.get(APP_KEY);
        if (Objects.isNull(chatApp) || !chatApp.isEnable()) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.summary("语义 SQL 修正未开启，跳过");
            return;
        }
        ChatModelConfig rawModelConfig = chatApp.getChatModelConfig();
        if (!hasValidModelConfig(rawModelConfig)) {
            log.warn("LLMSqlCorrector: skipped because ChatModelConfig is missing or incomplete "
                    + "(chatModelId={})", chatApp.getChatModelId());
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.summary("未配置有效的语义 SQL 修正模型，安全跳过");
            return;
        }

        String originalSql = semanticParseInfo.getSqlInfo().getCorrectedS2SQL();
        if (StringUtils.isBlank(originalSql)) {
            originalSql = semanticParseInfo.getSqlInfo().getParsedS2SQL();
        }
        if (StringUtils.isBlank(originalSql)) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.summary("无待修正语义 SQL，跳过");
            return;
        }

        Text2SQLExemplar exemplar = resolveExemplar(semanticParseInfo);
        String datasetProfile = resolveDatasetProfile(chatQueryContext, semanticParseInfo);
        String rawTemplate = chatApp.getPrompt();

        RenderedPrompt renderedPrompt;
        String staticTemplate;
        SemanticSql s2Sql = null;
        try {
            renderedPrompt = generateRenderedPrompt(
                    chatQueryContext, semanticParseInfo, rawTemplate, exemplar, datasetProfile);
            staticTemplate = resolveStaticTemplate(rawTemplate, datasetProfile, renderedPrompt);
            Prompt prompt = renderedPrompt.toLangChainPrompt();

            ChatModelConfig effectiveModelConfig = buildEffectiveModelConfig(chatApp, rawModelConfig);
            ChatLanguageModel chatLanguageModel = ModelProvider.getChatModel(effectiveModelConfig);
            SemanticSqlExtractor extractor =
                    AiServices.create(SemanticSqlExtractor.class, chatLanguageModel);

            long startTime = System.currentTimeMillis();
            try {
                s2Sql = extractor.generateSemanticSql(prompt.toUserMessage().singleText());
                KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "LLMSqlCorrector",
                        chatQueryContext.getRequest().getQueryText(), renderedPrompt, s2Sql,
                        startTime);
            } catch (Exception e) {
                KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "LLMSqlCorrector",
                        chatQueryContext.getRequest().getQueryText(), renderedPrompt,
                        "EXCEPTION: " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                        startTime);
                if (isNonRetryableTransportFailure(e)) {
                    log.warn("LLMSqlCorrector: skipping raw fallback due to transport/timeout "
                            + "error: {}", e.getMessage());
                    PipelineTrace.summary("模型调用超时或网络异常，保留原 SQL");
                    return;
                }
                log.warn("extractor.generateSemanticSql failed, trying raw text fallback: {}",
                        e.getMessage());
                ChatModelConfig fallbackModelConfig =
                        buildFallbackModelConfig(chatApp, rawModelConfig);
                ChatLanguageModel fallbackModel =
                        ModelProvider.getChatModel(fallbackModelConfig);
                s2Sql = invokeRawFallback(chatQueryContext, fallbackModel, renderedPrompt);
            }
        } finally {
            PromptTraceContext.clear();
        }

        if (s2Sql == null) {
            PipelineTrace.summary("模型未返回有效修正结果，保留原 SQL");
            return;
        }

        String opinion = StringUtils.trimToEmpty(s2Sql.getOpinion());
        if ("POSITIVE".equalsIgnoreCase(opinion)) {
            log.info("LLMSqlCorrector: opinion is POSITIVE, keeping original SQL");
            PipelineTrace.summary("模型判定原 SQL 准确（POSITIVE），无需修正");
            return;
        }
        if (!"NEGATIVE".equalsIgnoreCase(opinion)) {
            log.warn("LLMSqlCorrector: unexpected opinion [{}], keeping original SQL", opinion);
            PipelineTrace.summary("模型返回非预期 opinion(" + opinion + ")，保守保留原 SQL");
            return;
        }
        if (StringUtils.isBlank(s2Sql.getSql())) {
            PipelineTrace.summary("模型返回 NEGATIVE 但未提供修正 SQL，保留原 SQL");
            return;
        }

        String candidateSql = cleanCandidateSql(s2Sql.getSql());
        if (StringUtils.isBlank(candidateSql)) {
            PipelineTrace.summary("修正 SQL 为空，保留原 SQL");
            return;
        }

        String normalizedCandidate = StringUtils.normalizeSpace(candidateSql);
        String normalizedOriginal = StringUtils.normalizeSpace(originalSql);
        if (normalizedCandidate.equalsIgnoreCase(normalizedOriginal)) {
            PipelineTrace.summary("修正结果与原 SQL 一致，无需变更");
            return;
        }

        // 1. Guard against copying static examples verbatim from the unrendered prompt template
        if (StringUtils.isNotBlank(staticTemplate)
                && StringUtils.normalizeSpace(staticTemplate).contains(normalizedCandidate)) {
            log.warn("LLMSqlCorrector: proposed SQL appears to be copied verbatim from prompt "
                    + "examples. Rejecting: {}", candidateSql);
            PipelineTrace.summary("护栏拦截：候选 SQL 疑似照抄模板示例，已拒绝");
            return;
        }

        // 2. Validate SQL is a parseable SELECT and all referenced base tables match dataset/original
        Set<String> validTables = collectValidTables(semanticParseInfo, originalSql);
        Set<String> candidateTables;
        try {
            candidateTables = SqlSelectHelper.getAllTableNames(candidateSql);
        } catch (Exception e) {
            log.warn("LLMSqlCorrector: failed to parse proposed SQL as SELECT: {}, error: {}",
                    candidateSql, e.getMessage());
            PipelineTrace.summary("护栏拦截：候选 SQL 语法解析失败或非查询语句，已拒绝");
            return;
        }

        if (candidateTables.isEmpty() && !validTables.isEmpty()) {
            log.warn("LLMSqlCorrector: proposed SQL references no base table (valid: {}). "
                    + "Rejecting correction. Proposed SQL: {}", validTables, candidateSql);
            PipelineTrace.summary("护栏拦截：候选 SQL 未引用有效基表，已拒绝");
            return;
        }

        if (!validTables.isEmpty()) {
            for (String candidateTable : candidateTables) {
                if (!validTables.contains(cleanTableName(candidateTable))) {
                    log.warn("LLMSqlCorrector: proposed SQL table [{}] does not match dataset [{}] "
                                    + "or original table (valid: {}). Rejecting correction. "
                                    + "Proposed SQL: {}",
                            candidateTable,
                            semanticParseInfo.getDataSet() != null
                                    ? semanticParseInfo.getDataSet().getName()
                                    : semanticParseInfo.getDataSetId(),
                            validTables, candidateSql);
                    PipelineTrace.summary("护栏拦截：候选 SQL 引用了非法表 [" + candidateTable + "]，已拒绝");
                    return;
                }
            }
        }

        // 3. Validate candidate SQL does not introduce hallucinated/translated columns
        DataSetSchema dsSchema = resolveDataSetSchema(chatQueryContext, semanticParseInfo);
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
                                ? java.util.Collections.emptyList()
                                : originalValidation.getUnmatchedFields());
                List<String> newlyIntroduced = new ArrayList<>();
                for (String field : candidateValidation.getUnmatchedFields()) {
                    if (!originalUnmatched.contains(field)) {
                        newlyIntroduced.add(field);
                    }
                }
                if (!newlyIntroduced.isEmpty()) {
                    log.warn("LLMSqlCorrector: proposed SQL introduced invalid column(s) {} not "
                                    + "found in dataset schema. Rejecting correction. Proposed SQL: {}",
                            newlyIntroduced, candidateSql);
                    PipelineTrace.summary("护栏拦截：候选 SQL 引入非法列名 " + newlyIntroduced + "，已拒绝");
                    return;
                }
            }
        }

        // 4. Validate S2SQL semantic/aggregate structure (no metrics or aggregates in WHERE,
        //    no HAVING with unaggregated SELECT columns when GROUP BY is absent)
        Set<String> candidateViolations =
                findSemanticViolations(candidateSql, dsSchema, validTables);
        if (!candidateViolations.isEmpty()) {
            Set<String> originalViolations =
                    findSemanticViolations(originalSql, dsSchema, validTables);
            List<String> newlyIntroducedViolations = new ArrayList<>();
            for (String violation : candidateViolations) {
                if (!originalViolations.contains(violation)) {
                    newlyIntroducedViolations.add(violation);
                }
            }
            if (!newlyIntroducedViolations.isEmpty()) {
                log.warn("LLMSqlCorrector: proposed SQL introduced invalid S2SQL "
                                + "semantic/aggregate construct(s) {}. Rejecting correction. "
                                + "Proposed SQL: {}",
                        newlyIntroducedViolations, candidateSql);
                PipelineTrace.summary("护栏拦截：候选 SQL 引入非法语义/聚合用法 "
                        + newlyIntroducedViolations + "，已拒绝");
                return;
            }
        }

        log.info("LLMSqlCorrector: successfully corrected SQL from [{}] to [{}]",
                originalSql, candidateSql);
        semanticParseInfo.getSqlInfo().setCorrectedS2SQL(candidateSql);
        syncExemplarSql(semanticParseInfo, exemplar, candidateSql);
        PipelineTrace.summary("语义 SQL 已修正");
    }

    private SemanticSql invokeRawFallback(ChatQueryContext chatQueryContext,
            ChatLanguageModel chatLanguageModel, RenderedPrompt renderedPrompt) {
        String fallbackPrompt = renderedPrompt.getText()
                + "\n\nPlease respond ONLY with a valid JSON object matching "
                + "{\"opinion\": \"POSITIVE\" or \"NEGATIVE\", \"sql\": \"...\"}.";
        long fallbackStart = System.currentTimeMillis();
        try {
            String rawText = chatLanguageModel.generate(fallbackPrompt);
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "LLMSqlCorrectorFallback",
                    chatQueryContext.getRequest().getQueryText(), fallbackPrompt, rawText,
                    fallbackStart);
            return parseRawResponse(rawText);
        } catch (Exception ex) {
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "LLMSqlCorrectorFallback",
                    chatQueryContext.getRequest().getQueryText(), fallbackPrompt,
                    "EXCEPTION: " + ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                    fallbackStart);
            log.error("chatLanguageModel.generate fallback failed: {}", ex.getMessage());
            return null;
        }
    }

    static SemanticSql parseRawResponse(String rawText) {
        if (StringUtils.isBlank(rawText)) {
            return null;
        }
        String cleaned = THINK_BLOCK_PATTERN.matcher(rawText).replaceAll("").trim();
        if (StringUtils.isBlank(cleaned)) {
            return null;
        }

        // 1. Try JSON extraction (from fenced block or raw JSON object)
        SemanticSql fromJson = tryParseJsonResponse(cleaned);
        if (fromJson != null) {
            return fromJson;
        }

        // 2. Check explicit POSITIVE signal before attempting bare SQL extraction
        if (POSITIVE_OPINION_PATTERN.matcher(cleaned).find()) {
            SemanticSql positive = new SemanticSql();
            positive.setOpinion("POSITIVE");
            return positive;
        }

        // 3. Try bare SQL extraction (fenced or plain SELECT/WITH) and verify it parses cleanly
        String candidate = extractCandidateSqlFromRawText(cleaned);
        if (StringUtils.isNotBlank(candidate) && SqlValidHelper.isValidSQL(candidate)) {
            SemanticSql negative = new SemanticSql();
            negative.setOpinion("NEGATIVE");
            negative.setSql(candidate);
            return negative;
        }
        return null;
    }

    private static SemanticSql tryParseJsonResponse(String text) {
        List<String> candidates = new ArrayList<>();
        Matcher fenceMatcher = CODE_FENCE_PATTERN.matcher(text);
        while (fenceMatcher.find()) {
            String block = fenceMatcher.group(1).trim();
            if (block.startsWith("{") && block.endsWith("}")) {
                candidates.add(block);
            }
        }
        List<String> balancedObjects = extractBalancedJsonObjects(text);
        for (int i = balancedObjects.size() - 1; i >= 0; i--) {
            candidates.add(balancedObjects.get(i));
        }
        for (String jsonCandidate : candidates) {
            try {
                SemanticSql parsed = JsonUtil.toObject(jsonCandidate, SemanticSql.class);
                if (parsed != null
                        && (StringUtils.isNotBlank(parsed.getOpinion())
                                || StringUtils.isNotBlank(parsed.getSql()))) {
                    return parsed;
                }
            } catch (Exception ignored) {
                // try next candidate
            }
        }
        return null;
    }

    private static List<String> extractBalancedJsonObjects(String text) {
        List<String> objects = new ArrayList<>();
        if (StringUtils.isBlank(text)) {
            return objects;
        }
        int depth = 0;
        int start = -1;
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\' && inQuotes) {
                escaped = true;
                continue;
            }
            if (ch == '"') {
                inQuotes = !inQuotes;
                continue;
            }
            if (inQuotes) {
                continue;
            }
            if (ch == '{') {
                if (depth == 0) {
                    start = i;
                }
                depth++;
            } else if (ch == '}' && depth > 0) {
                depth--;
                if (depth == 0 && start >= 0) {
                    objects.add(text.substring(start, i + 1).trim());
                    start = -1;
                }
            }
        }
        return objects;
    }

    private static String cleanCandidateSql(String rawSql) {
        if (StringUtils.isBlank(rawSql)) {
            return "";
        }
        Matcher fenceMatcher = CODE_FENCE_PATTERN.matcher(rawSql);
        while (fenceMatcher.find()) {
            String block = fenceMatcher.group(1).trim();
            String upper = block.toUpperCase();
            if (upper.startsWith("SELECT") || upper.startsWith("WITH")) {
                return stripTrailingSemicolon(block);
            }
        }
        return stripTrailingSemicolon(stripSqlCodeFence(rawSql));
    }

    private static String extractCandidateSqlFromRawText(String text) {
        Matcher fenceMatcher = CODE_FENCE_PATTERN.matcher(text);
        while (fenceMatcher.find()) {
            String block = fenceMatcher.group(1).trim();
            String upper = block.toUpperCase();
            if (upper.startsWith("SELECT") || upper.startsWith("WITH")) {
                return stripTrailingSemicolon(block);
            }
        }
        String trimmed = stripSqlCodeFence(text);
        String upper = trimmed.toUpperCase();
        if (upper.startsWith("SELECT") || upper.startsWith("WITH")) {
            return stripTrailingSemicolon(trimmed);
        }
        return null;
    }

    private static String stripSqlCodeFence(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            trimmed = trimmed.replaceAll("^```[a-zA-Z]*\\s*", "")
                    .replaceAll("\\s*```$", "").trim();
        }
        return trimmed;
    }

    private static String stripTrailingSemicolon(String sql) {
        if (sql == null) {
            return "";
        }
        String trimmed = sql.trim();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private Set<String> collectValidTables(SemanticParseInfo semanticParseInfo, String originalSql) {
        Set<String> validTables = new HashSet<>();
        if (semanticParseInfo.getDataSet() != null) {
            if (StringUtils.isNotBlank(semanticParseInfo.getDataSet().getName())) {
                validTables.add(cleanTableName(semanticParseInfo.getDataSet().getName()));
            }
            if (StringUtils.isNotBlank(semanticParseInfo.getDataSet().getBizName())) {
                validTables.add(cleanTableName(semanticParseInfo.getDataSet().getBizName()));
            }
        }
        if (semanticParseInfo.getDataSetId() != null) {
            validTables.add(cleanTableName(Constants.TABLE_PREFIX + semanticParseInfo.getDataSetId()));
            validTables.add(cleanTableName("tb_" + semanticParseInfo.getDataSetId()));
            validTables.add(cleanTableName("t_" + semanticParseInfo.getDataSetId()));
        }
        try {
            Set<String> origTables = SqlSelectHelper.getAllTableNames(originalSql);
            for (String origTable : origTables) {
                if (StringUtils.isNotBlank(origTable)) {
                    validTables.add(cleanTableName(origTable));
                }
            }
        } catch (Exception ignored) {
            try {
                String origTable = SqlSelectHelper.getTableName(originalSql);
                if (StringUtils.isNotBlank(origTable)) {
                    validTables.add(cleanTableName(origTable));
                }
            } catch (Exception ignoredAgain) {
                // original SQL could not be parsed for table extraction
            }
        }
        return validTables;
    }

    private Prompt generatePrompt(ChatQueryContext chatQueryContext,
            SemanticParseInfo semanticParseInfo, String promptTemplate,
            Text2SQLExemplar exemplar) {
        String datasetProfile = resolveDatasetProfile(chatQueryContext, semanticParseInfo);
        return generateRenderedPrompt(chatQueryContext, semanticParseInfo, promptTemplate, exemplar,
                datasetProfile).toLangChainPrompt();
    }

    private RenderedPrompt generateRenderedPrompt(ChatQueryContext chatQueryContext,
            SemanticParseInfo semanticParseInfo, String promptTemplate, Text2SQLExemplar exemplar,
            String datasetProfile) {
        String queryText = chatQueryContext.getRequest() != null
                ? StringUtils.defaultString(chatQueryContext.getRequest().getQueryText())
                : "";
        String currentSql = semanticParseInfo.getSqlInfo().getCorrectedS2SQL();
        if (StringUtils.isBlank(currentSql)) {
            currentSql = semanticParseInfo.getSqlInfo().getParsedS2SQL();
        }
        String schema = (exemplar != null && StringUtils.isNotBlank(exemplar.getDbSchema()))
                ? exemplar.getDbSchema() : "";
        if (StringUtils.isBlank(schema)) {
            DataSetSchema dsSchema = resolveDataSetSchema(chatQueryContext, semanticParseInfo);
            schema = buildFallbackSchema(semanticParseInfo, dsSchema);
        }

        String sideInfo = resolveSideInfo(chatQueryContext, semanticParseInfo, exemplar);
        String schemaWithSideInfo = StringUtils.isNotBlank(sideInfo)
                ? (StringUtils.isNotBlank(schema) ? schema + ", SideInfo:" + sideInfo : "SideInfo:" + sideInfo)
                : schema;

        Map<String, Object> variable = new HashMap<>();
        variable.put("question", queryText);
        variable.put("query", queryText);
        variable.put("sql", currentSql);
        variable.put("inputSql", currentSql);
        variable.put("input_sql", currentSql);
        variable.put("schema", schemaWithSideInfo);
        variable.put("sideInfo", sideInfo);
        variable.put("currentDate", LocalDate.now().toString());

        String effectiveTemplate = normalizeCustomTemplate(promptTemplate);
        return PromptRegistry.getInstance()
                .render(APP_KEY, datasetProfile, effectiveTemplate, variable);
    }

    private String normalizeCustomTemplate(String promptTemplate) {
        if (StringUtils.isBlank(promptTemplate)) {
            return promptTemplate;
        }
        String normalized = LEGACY_SINGLE_BRACE_PATTERN.matcher(promptTemplate).replaceAll("{{$1}}");
        boolean hasSql = normalized.contains("{{sql}}")
                || normalized.contains("{{inputSql}}")
                || normalized.contains("{{input_sql}}");
        if (!hasSql) {
            normalized = normalized
                    + "\n\n# 输入\n- **用户问题**：{{question}}\n- **Schema**：{{schema}}\n- **待修正SQL**：{{sql}}\n";
        }
        return normalized;
    }

    private String resolveStaticTemplate(String rawTemplate, String datasetProfile,
            RenderedPrompt renderedPrompt) {
        if (renderedPrompt != null && PromptSource.AGENT_DB.equals(renderedPrompt.getSource())) {
            return StringUtils.defaultString(normalizeCustomTemplate(rawTemplate));
        }
        return PromptRegistry.getInstance()
                .find(APP_KEY, datasetProfile)
                .map(PromptDefinition::getTemplate)
                .orElseGet(() -> StringUtils.defaultString(normalizeCustomTemplate(rawTemplate)));
    }

    private String buildFallbackSchema(SemanticParseInfo semanticParseInfo,
            DataSetSchema dsSchema) {
        if (dsSchema == null) {
            if (semanticParseInfo != null && semanticParseInfo.getDataSet() != null
                    && StringUtils.isNotBlank(semanticParseInfo.getDataSet().getName())) {
                return "Table=[" + semanticParseInfo.getDataSet().getName() + "]";
            }
            return "";
        }
        String tableName = semanticParseInfo != null && semanticParseInfo.getDataSet() != null
                && StringUtils.isNotBlank(semanticParseInfo.getDataSet().getName())
                ? semanticParseInfo.getDataSet().getName()
                : (dsSchema.getDataSet() != null
                        && StringUtils.isNotBlank(dsSchema.getDataSet().getName())
                        ? dsSchema.getDataSet().getName()
                        : String.valueOf(dsSchema.getDataSetId()));

        StringBuilder sb = new StringBuilder();
        sb.append("Table=[").append(tableName).append("]");
        if (dsSchema.getDataSet() != null
                && StringUtils.isNotBlank(dsSchema.getDataSet().getDescription())) {
            sb.append(", TableDescription=[")
                    .append(dsSchema.getDataSet().getDescription().trim()).append("]");
        }
        if (dsSchema.getPartitionDimension() != null
                && StringUtils.isNotBlank(dsSchema.getPartitionDimension().getName())) {
            sb.append(", PartitionTimeField=[").append(dsSchema.getPartitionDimension().getName());
            if (StringUtils.isNotBlank(dsSchema.getPartitionTimeFormat())) {
                sb.append(" FORMAT '").append(dsSchema.getPartitionTimeFormat()).append("'");
            }
            sb.append("]");
        }

        List<String> metrics = new ArrayList<>();
        if (dsSchema.getMetrics() != null) {
            for (SchemaElement metric : dsSchema.getMetrics()) {
                if (metric == null || StringUtils.isBlank(metric.getName())) {
                    continue;
                }
                StringBuilder m = new StringBuilder("<").append(metric.getName());
                if (!CollectionUtils.isEmpty(metric.getAlias())) {
                    m.append(" ALIAS '").append(String.join(",", metric.getAlias())).append("'");
                }
                if (StringUtils.isNotBlank(metric.getDataFormatType())
                        && (DataFormatTypeEnum.DECIMAL.getName()
                                .equalsIgnoreCase(metric.getDataFormatType())
                                || DataFormatTypeEnum.PERCENT.getName()
                                        .equalsIgnoreCase(metric.getDataFormatType()))) {
                    m.append(" FORMAT '").append(metric.getDataFormatType()).append("'");
                }
                if (StringUtils.isNotBlank(metric.getDescription())) {
                    m.append(" COMMENT '").append(metric.getDescription()).append("'");
                }
                if (StringUtils.isNotBlank(metric.getDefaultAgg())) {
                    m.append(" AGGREGATE '").append(metric.getDefaultAgg().toUpperCase())
                            .append("'");
                }
                m.append(">");
                metrics.add(m.toString());
            }
        }
        sb.append(", Metrics=[").append(String.join(",", metrics)).append("]");

        List<String> dimensions = new ArrayList<>();
        if (dsSchema.getDimensions() != null) {
            for (SchemaElement dim : dsSchema.getDimensions()) {
                if (dim == null || StringUtils.isBlank(dim.getName())) {
                    continue;
                }
                StringBuilder d = new StringBuilder("<").append(dim.getName());
                if (!CollectionUtils.isEmpty(dim.getAlias())) {
                    d.append(" ALIAS '").append(String.join(";", dim.getAlias())).append("'");
                }
                if (StringUtils.isNotBlank(dim.getTimeFormat())) {
                    d.append(" FORMAT '").append(dim.getTimeFormat()).append("'");
                }
                if (StringUtils.isNotBlank(dim.getDescription())) {
                    d.append(" COMMENT '").append(dim.getDescription()).append("'");
                }
                d.append(">");
                dimensions.add(d.toString());
            }
        }
        sb.append(", Dimensions=[").append(String.join(",", dimensions)).append("]");

        Set<String> values = new LinkedHashSet<>();
        if (semanticParseInfo != null && !CollectionUtils.isEmpty(semanticParseInfo.getElementMatches())) {
            for (SchemaElementMatch match : semanticParseInfo.getElementMatches()) {
                if (match == null || match.getElement() == null
                        || (!SchemaElementType.VALUE.equals(match.getElement().getType())
                                && !SchemaElementType.ID.equals(match.getElement().getType()))) {
                    continue;
                }
                String fieldName = match.getElement().getName();
                String fieldValue = match.getWord();
                if (StringUtils.isNotBlank(fieldName) && StringUtils.isNotBlank(fieldValue)) {
                    values.add(String.format("<%s='%s'>", fieldName, fieldValue));
                }
            }
        }
        sb.append(", Values=[").append(String.join(",", values)).append("]");
        return sb.toString();
    }

    private Text2SQLExemplar resolveExemplar(SemanticParseInfo semanticParseInfo) {
        if (semanticParseInfo == null || semanticParseInfo.getProperties() == null) {
            return null;
        }
        Object raw = semanticParseInfo.getProperties().get(Text2SQLExemplar.PROPERTY_KEY);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Text2SQLExemplar) {
            return (Text2SQLExemplar) raw;
        }
        if (raw instanceof Map) {
            try {
                return JsonUtil.toObject(JsonUtil.toString(raw), Text2SQLExemplar.class);
            } catch (Exception e) {
                log.warn("LLMSqlCorrector: failed to deserialize Text2SQLExemplar from Map: {}",
                        e.getMessage());
                return null;
            }
        }
        return null;
    }

    private void syncExemplarSql(SemanticParseInfo semanticParseInfo, Text2SQLExemplar exemplar,
            String correctedSql) {
        if (semanticParseInfo == null || exemplar == null || StringUtils.isBlank(correctedSql)) {
            return;
        }
        exemplar.setSql(correctedSql);
        if (semanticParseInfo.getProperties() != null) {
            semanticParseInfo.getProperties().put(Text2SQLExemplar.PROPERTY_KEY, exemplar);
        }
    }

    private DataSetSchema resolveDataSetSchema(ChatQueryContext chatQueryContext,
            SemanticParseInfo semanticParseInfo) {
        if (chatQueryContext == null || chatQueryContext.getSemanticSchema() == null
                || semanticParseInfo == null || semanticParseInfo.getDataSetId() == null) {
            return null;
        }
        return chatQueryContext.getDataSetSchema(semanticParseInfo.getDataSetId());
    }

    private boolean hasValidModelConfig(ChatModelConfig modelConfig) {
        return modelConfig != null
                && StringUtils.isNotBlank(modelConfig.getProvider())
                && StringUtils.isNotBlank(modelConfig.getBaseUrl())
                && StringUtils.isNotBlank(modelConfig.getModelName());
    }

    private ChatModelConfig buildEffectiveModelConfig(ChatApp chatApp,
            ChatModelConfig rawModelConfig) {
        ChatModelConfig copy = new ChatModelConfig();
        BeanUtils.copyProperties(rawModelConfig, copy);
        if (chatApp.getTemperature() != null) {
            copy.setTemperature(chatApp.getTemperature());
        }
        String jsonFormatType = getParserConfigValue(PARSER_FORMAT_JSON_TYPE);
        if (StringUtils.isNotBlank(jsonFormatType)) {
            copy.setJsonFormat(true);
            copy.setJsonFormatType(jsonFormatType.trim());
        }
        return copy;
    }

    private ChatModelConfig buildFallbackModelConfig(ChatApp chatApp,
            ChatModelConfig rawModelConfig) {
        ChatModelConfig copy = new ChatModelConfig();
        BeanUtils.copyProperties(rawModelConfig, copy);
        if (chatApp.getTemperature() != null) {
            copy.setTemperature(chatApp.getTemperature());
        }
        copy.setJsonFormat(false);
        copy.setJsonFormatType(null);
        return copy;
    }

    private boolean isNonRetryableTransportFailure(Throwable throwable) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        while (current != null && visited.add(current)) {
            if (current instanceof SocketTimeoutException
                    || current instanceof InterruptedIOException
                    || current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof NoRouteToHostException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isRuleCorrectorEnabled() {
        return Boolean.parseBoolean(getParserConfigValue(PARSER_RULE_CORRECTOR_ENABLE));
    }

    private String getParserConfigValue(com.tencent.supersonic.common.pojo.Parameter parameter) {
        try {
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            return parserConfig == null ? null : parserConfig.getParameterValue(parameter);
        } catch (Exception ignored) {
            return null;
        }
    }

    private String resolveDatasetProfile(ChatQueryContext chatQueryContext,
            SemanticParseInfo semanticParseInfo) {
        if (!PromptScopeContext.isAutoDetectBySchema() || semanticParseInfo == null
                || semanticParseInfo.getDataSetId() == null) {
            return null;
        }
        DataSetSchema dsSchema = resolveDataSetSchema(chatQueryContext, semanticParseInfo);
        if (dsSchema == null) {
            return null;
        }
        List<String> terms = new ArrayList<>();
        if (dsSchema.getDataSet() != null && StringUtils.isNotBlank(dsSchema.getDataSet().getName())) {
            terms.add(dsSchema.getDataSet().getName());
        }
        if (dsSchema.getMetrics() != null) {
            dsSchema.getMetrics().forEach(m -> {
                if (m != null && StringUtils.isNotBlank(m.getName())) {
                    terms.add(m.getName());
                }
            });
        }
        if (dsSchema.getDimensions() != null) {
            dsSchema.getDimensions().forEach(d -> {
                if (d != null && StringUtils.isNotBlank(d.getName())) {
                    terms.add(d.getName());
                }
            });
        }
        return SchemaLanguageDetector.detectProfile(terms);
    }

    private String resolveSideInfo(ChatQueryContext chatQueryContext,
            SemanticParseInfo semanticParseInfo, Text2SQLExemplar exemplar) {
        if (exemplar != null && StringUtils.isNotBlank(exemplar.getSideInfo())) {
            return exemplar.getSideInfo().trim();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("CurrentDate=[").append(LocalDate.now()).append("]");
        if (chatQueryContext != null && semanticParseInfo != null
                && semanticParseInfo.getDataSetId() != null) {
            String latestDataTime = chatQueryContext.getLatestDataTime(semanticParseInfo.getDataSetId());
            if (StringUtils.isNotBlank(latestDataTime)) {
                sb.append(", LatestDataTime=[").append(latestDataTime).append("]");
            }
        }
        return sb.toString();
    }

    Set<String> findSemanticViolations(String sql, DataSetSchema dsSchema,
            Set<String> validTables) {
        Set<String> violations = new LinkedHashSet<>();
        if (StringUtils.isBlank(sql)) {
            return violations;
        }
        Statement statement;
        try {
            statement = CCJSqlParserUtil.parse(sql);
        } catch (Exception e) {
            return violations;
        }
        Select rootSelect = null;
        if (statement instanceof ParenthesedSelect) {
            rootSelect = ((ParenthesedSelect) statement).getSelect();
        } else if (statement instanceof Select) {
            rootSelect = (Select) statement;
        }
        if (rootSelect == null) {
            return violations;
        }

        Set<String> pureMetricNames = collectPureMetricNames(dsSchema);
        List<PlainSelect> plainSelects = new ArrayList<>();
        Set<String> cteNames = new HashSet<>();
        collectPlainSelectsAndCtes(rootSelect, plainSelects, cteNames);

        for (PlainSelect plainSelect : plainSelects) {
            if (plainSelect == null) {
                continue;
            }
            boolean queriesDatasetTable =
                    directlyQueriesDatasetTable(plainSelect, cteNames, validTables);

            if (plainSelect.getWhere() != null) {
                plainSelect.getWhere().accept(new ExpressionVisitorAdapter() {
                    @Override
                    public void visit(Function function) {
                        String fn = function.getName() == null
                                ? "" : function.getName().trim().toLowerCase();
                        if (AGGREGATE_FUNCTIONS.contains(fn)) {
                            violations.add("AGG_IN_WHERE:" + fn.toUpperCase());
                            return;
                        }
                        super.visit(function);
                    }

                    @Override
                    public void visit(AnalyticExpression expr) {
                        violations.add("WINDOW_IN_WHERE");
                    }

                    @Override
                    public void visit(Column column) {
                        if (!queriesDatasetTable || pureMetricNames.isEmpty()) {
                            return;
                        }
                        String colNorm = SqlSelectHelper.normalizeIdentifier(
                                column.getColumnName());
                        if (StringUtils.isNotBlank(colNorm)
                                && pureMetricNames.contains(cleanTableName(colNorm))) {
                            violations.add("METRIC_IN_WHERE:" + colNorm);
                        }
                    }

                    @Override
                    public void visit(ParenthesedSelect subSelect) {
                        // Do not descend into subqueries; each subquery PlainSelect is checked on
                        // its own clause scope.
                    }

                    @Override
                    public void visit(Select subSelect) {
                        // Do not descend into subqueries.
                    }
                });
            }

            if (plainSelect.getGroupBy() != null
                    && plainSelect.getGroupBy().getGroupByExpressionList() != null) {
                List<?> groupByExprs =
                        plainSelect.getGroupBy().getGroupByExpressionList().getExpressions();
                if (!CollectionUtils.isEmpty(groupByExprs)) {
                    for (Object obj : groupByExprs) {
                        if (!(obj instanceof Expression expr)) {
                            continue;
                        }
                        expr.accept(new ExpressionVisitorAdapter() {
                            @Override
                            public void visit(Function function) {
                                String fn = function.getName() == null
                                        ? "" : function.getName().trim().toLowerCase();
                                if (AGGREGATE_FUNCTIONS.contains(fn)) {
                                    violations.add("AGG_IN_GROUP_BY:" + fn.toUpperCase());
                                    return;
                                }
                                super.visit(function);
                            }

                            @Override
                            public void visit(AnalyticExpression analyticExpr) {
                                violations.add("WINDOW_IN_GROUP_BY");
                            }

                            @Override
                            public void visit(Column column) {
                                if (!queriesDatasetTable || pureMetricNames.isEmpty()) {
                                    return;
                                }
                                String colNorm = SqlSelectHelper.normalizeIdentifier(
                                        column.getColumnName());
                                if (StringUtils.isNotBlank(colNorm)
                                        && pureMetricNames.contains(cleanTableName(colNorm))) {
                                    violations.add("METRIC_IN_GROUP_BY:" + colNorm);
                                }
                            }

                            @Override
                            public void visit(ParenthesedSelect subSelect) {
                                // Do not descend into subqueries.
                            }

                            @Override
                            public void visit(Select subSelect) {
                                // Do not descend into subqueries.
                            }
                        });
                    }
                }
            }

            if (plainSelect.getHaving() != null && plainSelect.getGroupBy() == null
                    && hasUnaggregatedSelectColumn(plainSelect)) {
                violations.add("HAVING_WITHOUT_GROUP_BY");
            }
        }
        return violations;
    }

    private void collectPlainSelectsAndCtes(Select select, List<PlainSelect> plainSelects,
            Set<String> cteNames) {
        if (select == null) {
            return;
        }
        if (!CollectionUtils.isEmpty(select.getWithItemsList())) {
            for (WithItem withItem : select.getWithItemsList()) {
                if (withItem == null) {
                    continue;
                }
                if (withItem.getAlias() != null
                        && StringUtils.isNotBlank(withItem.getAlias().getName())) {
                    cteNames.add(cleanTableName(
                            SqlSelectHelper.normalizeIdentifier(withItem.getAlias().getName())));
                }
                collectPlainSelectsAndCtes(withItem.getSelect(), plainSelects, cteNames);
            }
        }
        if (select instanceof ParenthesedSelect parenthesed) {
            collectPlainSelectsAndCtes(parenthesed.getSelect(), plainSelects, cteNames);
            return;
        }
        if (select instanceof SetOperationList setOp) {
            if (!CollectionUtils.isEmpty(setOp.getSelects())) {
                for (Select branch : setOp.getSelects()) {
                    collectPlainSelectsAndCtes(branch, plainSelects, cteNames);
                }
            }
            return;
        }
        if (select instanceof PlainSelect plain) {
            plainSelects.add(plain);
            collectSubqueryFromItem(plain.getFromItem(), plainSelects, cteNames);
            if (!CollectionUtils.isEmpty(plain.getJoins())) {
                for (Join join : plain.getJoins()) {
                    if (join != null) {
                        collectSubqueryFromItem(join.getRightItem(), plainSelects, cteNames);
                    }
                }
            }
            ExpressionVisitorAdapter subQueryCollector = new ExpressionVisitorAdapter() {
                @Override
                public void visit(ParenthesedSelect subSelect) {
                    collectPlainSelectsAndCtes(subSelect.getSelect(), plainSelects, cteNames);
                }

                @Override
                public void visit(Select subSelect) {
                    if (subSelect instanceof ParenthesedSelect ps) {
                        collectPlainSelectsAndCtes(ps.getSelect(), plainSelects, cteNames);
                    } else {
                        collectPlainSelectsAndCtes(subSelect, plainSelects, cteNames);
                    }
                }
            };
            if (!CollectionUtils.isEmpty(plain.getSelectItems())) {
                for (SelectItem<?> item : plain.getSelectItems()) {
                    if (item != null && item.getExpression() != null) {
                        item.getExpression().accept(subQueryCollector);
                    }
                }
            }
            if (plain.getWhere() != null) {
                plain.getWhere().accept(subQueryCollector);
            }
            if (plain.getHaving() != null) {
                plain.getHaving().accept(subQueryCollector);
            }
            if (!CollectionUtils.isEmpty(plain.getOrderByElements())) {
                for (OrderByElement orderBy : plain.getOrderByElements()) {
                    if (orderBy != null && orderBy.getExpression() != null) {
                        orderBy.getExpression().accept(subQueryCollector);
                    }
                }
            }
        }
    }

    private void collectSubqueryFromItem(FromItem fromItem, List<PlainSelect> plainSelects,
            Set<String> cteNames) {
        if (fromItem instanceof ParenthesedSelect sub) {
            collectPlainSelectsAndCtes(sub.getSelect(), plainSelects, cteNames);
        }
    }

    private boolean directlyQueriesDatasetTable(PlainSelect plainSelect, Set<String> cteNames,
            Set<String> validTables) {
        List<FromItem> directItems = new ArrayList<>();
        if (plainSelect.getFromItem() != null) {
            directItems.add(plainSelect.getFromItem());
        }
        if (!CollectionUtils.isEmpty(plainSelect.getJoins())) {
            for (Join join : plainSelect.getJoins()) {
                if (join != null && join.getRightItem() != null) {
                    directItems.add(join.getRightItem());
                }
            }
        }
        for (FromItem item : directItems) {
            if (item instanceof Table table) {
                String clean = cleanTableName(
                        SqlSelectHelper.normalizeIdentifier(table.getName()));
                if (StringUtils.isNotBlank(clean) && !cteNames.contains(clean)
                        && (CollectionUtils.isEmpty(validTables) || validTables.contains(clean))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasUnaggregatedSelectColumn(PlainSelect plainSelect) {
        if (CollectionUtils.isEmpty(plainSelect.getSelectItems())) {
            return false;
        }
        boolean[] found = new boolean[] {false};
        ExpressionVisitorAdapter visitor = new ExpressionVisitorAdapter() {
            @Override
            public void visit(Function function) {
                String fn = function.getName() == null
                        ? "" : function.getName().trim().toLowerCase();
                if (AGGREGATE_FUNCTIONS.contains(fn)) {
                    return;
                }
                super.visit(function);
            }

            @Override
            public void visit(ParenthesedSelect subSelect) {
                // ignore scalar subquery
            }

            @Override
            public void visit(Select subSelect) {
                // ignore scalar subquery
            }

            @Override
            public void visit(Column column) {
                found[0] = true;
            }
        };
        for (SelectItem<?> item : plainSelect.getSelectItems()) {
            if (item != null && item.getExpression() != null) {
                item.getExpression().accept(visitor);
                if (found[0]) {
                    return true;
                }
            }
        }
        return false;
    }

    private Set<String> collectPureMetricNames(DataSetSchema dsSchema) {
        if (dsSchema == null) {
            return Collections.emptySet();
        }
        Set<String> dimensionNames = new HashSet<>();
        addElementIdentifiers(dsSchema.getDimensions(), dimensionNames);
        addElementIdentifiers(dsSchema.getTags(), dimensionNames);

        Set<String> metricNames = new HashSet<>();
        addElementIdentifiers(dsSchema.getMetrics(), metricNames);
        metricNames.removeAll(dimensionNames);
        return metricNames;
    }

    private void addElementIdentifiers(Collection<SchemaElement> elements, Set<String> target) {
        if (CollectionUtils.isEmpty(elements)) {
            return;
        }
        for (SchemaElement element : elements) {
            if (element == null) {
                continue;
            }
            if (StringUtils.isNotBlank(element.getName())) {
                target.add(cleanTableName(SqlSelectHelper.normalizeIdentifier(element.getName())));
            }
            if (StringUtils.isNotBlank(element.getBizName())) {
                target.add(cleanTableName(
                        SqlSelectHelper.normalizeIdentifier(element.getBizName())));
            }
            if (!CollectionUtils.isEmpty(element.getAlias())) {
                for (String alias : element.getAlias()) {
                    if (StringUtils.isBlank(alias)) {
                        continue;
                    }
                    target.add(cleanTableName(SqlSelectHelper.normalizeIdentifier(alias)));
                    List<String> subAliases = SchemaItem.getAliasList(alias);
                    if (!CollectionUtils.isEmpty(subAliases)) {
                        for (String sub : subAliases) {
                            if (StringUtils.isNotBlank(sub)) {
                                target.add(cleanTableName(
                                        SqlSelectHelper.normalizeIdentifier(sub.trim())));
                            }
                        }
                    }
                }
            }
        }
    }

    private String cleanTableName(String table) {
        if (table == null) {
            return "";
        }
        return table.replace("`", "").replace("\"", "").replace("'", "").trim().toLowerCase();
    }
}
