package com.tencent.supersonic.chat.server.processor.execute;

import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.util.ResultFormatter;
import com.tencent.supersonic.common.pojo.DateConf;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Helper utilities for DataInterpretProcessor: input extraction, deterministic rule checks,
 * structured response parsing, and streaming state management.
 */
public final class DataInterpretHelper {

    public static final String STATUS_PASS = "PASS";
    public static final String STATUS_WARNING = "WARNING";
    public static final String STATUS_MISMATCH = "MISMATCH";

    public static final String RELEVANCE_HIGH = "HIGH";
    public static final String RELEVANCE_PARTIAL = "PARTIAL";
    public static final String RELEVANCE_LOW = "LOW";

    public static final String STREAMING_TIP = "AI 分析校验中...\r\n";
    private static final int LEGACY_FALLBACK_THRESHOLD = 160;
    private static final int MAX_WHERE_SNIPPET_LENGTH = 160;

    private static final Pattern STATUS_LINE_PATTERN = Pattern.compile(
            "(?im)^\\s*(?:\\*{0,2})STATUS(?:\\*{0,2})\\s*[:：]\\s*(.+?)\\s*$");
    private static final Pattern RELEVANCE_LINE_PATTERN = Pattern.compile(
            "(?im)^\\s*(?:\\*{0,2})RELEVANCE(?:\\*{0,2})\\s*[:：]\\s*(.+?)\\s*$");
    private static final Pattern WARNING_LINE_PATTERN = Pattern.compile(
            "(?im)^\\s*(?:\\*{0,2})WARNING(?:\\*{0,2})\\s*[:：]\\s*(.+?)\\s*$");
    private static final Pattern SUMMARY_MARKER_PATTERN = Pattern.compile(
            "(?im)^\\s*(?:\\*{0,2})SUMMARY(?:\\*{0,2})\\s*[:：][ \\t]*\\r?\\n?");
    private static final Pattern WHERE_CLAUSE_PATTERN = Pattern.compile(
            "(?is)\\bWHERE\\b\\s+(.+?)(?=\\bGROUP\\s+BY\\b|\\bORDER\\s+BY\\b|\\bHAVING\\b|\\bLIMIT\\b|$)");
    private static final Pattern EXPLICIT_YEAR_PATTERN = Pattern.compile(
            "(?:(?<!\\d)(?:19|20)\\d{2}\\s*年|\\b(?:19|20)\\d{2}\\b)");
    private static final Pattern FOUR_DIGIT_YEAR_PATTERN = Pattern.compile(
            "(?<!\\d)(?:19|20)\\d{2}(?!\\d)");
    private static final Pattern RELATIVE_TIME_PATTERN = Pattern.compile(
            "(?i)(?:去年|前年|今年|上个月|上月|本月|这个月|昨天|前天|今天|近\\s*\\d+\\s*[天日月周季年]|最近\\s*\\d+\\s*[天日月周季年]"
                    + "|\\blast\\s+(?:year|month|week|quarter|day)\\b"
                    + "|\\bthis\\s+(?:year|month|week|quarter)\\b|\\byesterday\\b|\\btoday\\b)");
    private static final Pattern CJK_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]");
    private static final Pattern WRAPPED_AGG_METRIC_PATTERN = Pattern.compile(
            "(?i)\\b(?:SUM|AVG)\\s*\\(\\s*`?([^)`(,]+?)`?\\s*\\)");
    private static final Pattern DERIVED_RATIO_NAME_PATTERN = Pattern.compile(
            "(?i)(?:人均|平均|同比|环比|占比|比率|比例|率\\b|avg|ratio|rate|per_)");
    private static final Pattern PHYSICAL_DERIVED_EXPANSION_PATTERN = Pattern.compile(
            "(?i)(?:/|count\\s*\\(\\s*distinct\\b)");

    private DataInterpretHelper() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class InterpretOutcome {
        private String status;
        private String relevance;
        private String warning;
        private String summary;
        private boolean structured;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StreamingSnapshot {
        private boolean inProgress;
        private String textSummary;
        private String interpretStatus;
        private String interpretRelevance;
        private String interpretWarning;
    }

    public static class StreamingInterpretState {
        private final StringBuilder rawBuffer = new StringBuilder();
        private final long createdAtMs = System.currentTimeMillis();
        private final CountDownLatch savedLatch = new CountDownLatch(1);
        private volatile boolean completed = false;
        private volatile InterpretOutcome outcome;

        public synchronized void appendToken(String token) {
            if (token != null) {
                rawBuffer.append(token);
            }
        }

        public synchronized String getRawText() {
            return rawBuffer.toString();
        }

        public synchronized String getVisibleText() {
            if (completed && outcome != null) {
                return StringUtils.defaultString(outcome.getSummary());
            }
            String current = rawBuffer.toString();
            if (StringUtils.isEmpty(current)) {
                return STREAMING_TIP;
            }
            Matcher summaryMatcher = SUMMARY_MARKER_PATTERN.matcher(current);
            if (summaryMatcher.find()) {
                String body = current.substring(summaryMatcher.end());
                return StringUtils.isEmpty(body) ? STREAMING_TIP : body;
            }
            if (current.length() > LEGACY_FALLBACK_THRESHOLD
                    && !STATUS_LINE_PATTERN.matcher(current).find()) {
                return current;
            }
            return STREAMING_TIP;
        }

        public void markSaved() {
            savedLatch.countDown();
        }

        public void awaitSaved(long timeout, TimeUnit unit) {
            try {
                savedLatch.await(timeout, unit);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        public void complete(InterpretOutcome interpretOutcome) {
            this.outcome = interpretOutcome;
            this.completed = true;
        }

        public boolean isCompleted() {
            return completed;
        }

        public InterpretOutcome getOutcome() {
            return outcome;
        }

        public boolean isExpired(long ttlMs) {
            return System.currentTimeMillis() - createdAtMs > ttlMs;
        }

        public StreamingSnapshot toSnapshot() {
            if (completed && outcome != null) {
                return StreamingSnapshot.builder()
                        .inProgress(false)
                        .textSummary(outcome.getSummary())
                        .interpretStatus(outcome.getStatus())
                        .interpretRelevance(outcome.getRelevance())
                        .interpretWarning(outcome.getWarning())
                        .build();
            }
            return StreamingSnapshot.builder()
                    .inProgress(true)
                    .textSummary(getVisibleText())
                    .build();
        }
    }

    /**
     * Resolve the user's question: prefer rewritten question from Text2SQLExemplar,
     * then fall back to original request queryText.
     */
    public static String resolveQuestion(ExecuteContext executeContext) {
        if (executeContext == null) {
            return "";
        }
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        if (parseInfo != null && parseInfo.getProperties() != null) {
            Object exemplarObj = parseInfo.getProperties().get(Text2SQLExemplar.PROPERTY_KEY);
            String exemplarQuestion = extractExemplarQuestion(exemplarObj);
            if (StringUtils.isNotBlank(exemplarQuestion)) {
                return exemplarQuestion.trim();
            }
        }
        if (executeContext.getRequest() != null
                && StringUtils.isNotBlank(executeContext.getRequest().getQueryText())) {
            return executeContext.getRequest().getQueryText().trim();
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static String extractExemplarQuestion(Object exemplarObj) {
        if (exemplarObj instanceof Text2SQLExemplar) {
            return ((Text2SQLExemplar) exemplarObj).getQuestion();
        }
        if (exemplarObj instanceof Map) {
            Object q = ((Map<String, Object>) exemplarObj).get("question");
            return q == null ? null : String.valueOf(q);
        }
        return null;
    }

    public static String resolveSql(ExecuteContext executeContext) {
        if (executeContext == null) {
            return "";
        }
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        if (parseInfo != null && parseInfo.getSqlInfo() != null) {
            if (StringUtils.isNotBlank(parseInfo.getSqlInfo().getCorrectedS2SQL())) {
                return parseInfo.getSqlInfo().getCorrectedS2SQL().trim();
            }
            if (StringUtils.isNotBlank(parseInfo.getSqlInfo().getParsedS2SQL())) {
                return parseInfo.getSqlInfo().getParsedS2SQL().trim();
            }
        }
        QueryResult response = executeContext.getResponse();
        if (response != null && StringUtils.isNotBlank(response.getQuerySql())) {
            return response.getQuerySql().trim();
        }
        return "";
    }

    public static String buildSchemaContext(ExecuteContext executeContext) {
        if (executeContext == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        if (parseInfo != null && parseInfo.getDataSet() != null
                && StringUtils.isNotBlank(parseInfo.getDataSet().getName())) {
            parts.add("DataSet: " + parseInfo.getDataSet().getName());
        }
        String currentDate = resolveCurrentDate(parseInfo);
        if (StringUtils.isNotBlank(currentDate)) {
            parts.add("CurrentDate: " + currentDate);
        }
        String latestDataTime = resolveLatestDataTime(parseInfo);
        if (StringUtils.isNotBlank(latestDataTime)) {
            parts.add("LatestDataTime: " + latestDataTime);
        }
        QueryResult response = executeContext.getResponse();
        if (response != null && CollectionUtils.isNotEmpty(response.getQueryColumns())) {
            List<String> cols = new ArrayList<>();
            for (QueryColumn col : response.getQueryColumns()) {
                if (col == null) {
                    continue;
                }
                StringBuilder sb = new StringBuilder();
                sb.append(StringUtils.defaultIfBlank(col.getName(), col.getBizName()));
                if (StringUtils.isNotBlank(col.getUnit())) {
                    sb.append("[unit=").append(col.getUnit().trim()).append("]");
                }
                if (StringUtils.isNotBlank(col.getComment())) {
                    sb.append("(").append(StringUtils.abbreviate(col.getComment().trim(), 60))
                            .append(")");
                }
                cols.add(sb.toString());
            }
            if (!cols.isEmpty()) {
                parts.add("Columns: " + String.join(", ", cols));
            }
        }
        return String.join("; ", parts);
    }

    @SuppressWarnings("unchecked")
    private static String extractExemplarSideInfo(SemanticParseInfo parseInfo) {
        if (parseInfo == null || parseInfo.getProperties() == null) {
            return null;
        }
        Object exemplarObj = parseInfo.getProperties().get(Text2SQLExemplar.PROPERTY_KEY);
        if (exemplarObj instanceof Text2SQLExemplar exemplar) {
            return exemplar.getSideInfo();
        }
        if (exemplarObj instanceof Map) {
            Object raw = ((Map<String, Object>) exemplarObj).get("sideInfo");
            return raw == null ? null : String.valueOf(raw);
        }
        return null;
    }

    private static String extractSideInfoTag(String sideInfo, String key) {
        if (StringUtils.isBlank(sideInfo)) {
            return null;
        }
        String prefix = key + "=[";
        int idx = sideInfo.indexOf(prefix);
        if (idx >= 0) {
            int start = idx + prefix.length();
            int end = sideInfo.indexOf(']', start);
            if (end > start) {
                return sideInfo.substring(start, end).trim();
            }
        }
        return null;
    }

    static String resolveCurrentDate(SemanticParseInfo parseInfo) {
        String extracted = extractSideInfoTag(extractExemplarSideInfo(parseInfo), "CurrentDate");
        if (StringUtils.isNotBlank(extracted)) {
            return extracted;
        }
        return java.time.LocalDate.now().toString();
    }

    static String resolveLatestDataTime(SemanticParseInfo parseInfo) {
        return extractSideInfoTag(extractExemplarSideInfo(parseInfo), "LatestDataTime");
    }

    public static String formatDataForInterpret(ExecuteContext executeContext, int maxRows) {
        QueryResult response = executeContext.getResponse();
        if (response == null) {
            return "";
        }
        if (CollectionUtils.isNotEmpty(response.getQueryColumns())) {
            Long queryLimit = resolveEffectiveLimit(executeContext);
            return ResultFormatter.transformForInterpret(response.getQueryColumns(),
                    response.getQueryResults(), maxRows, queryLimit);
        }
        return StringUtils.defaultString(response.getTextResult());
    }

    public static Long resolveEffectiveLimit(ExecuteContext executeContext) {
        if (executeContext == null || Boolean.FALSE.equals(executeContext.getIsLimit())) {
            return null;
        }
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        if (parseInfo != null && parseInfo.getLimit() > 0) {
            return parseInfo.getLimit();
        }
        return null;
    }

    public static boolean isEmptyTabularResult(QueryResult queryResult) {
        return queryResult != null
                && CollectionUtils.isNotEmpty(queryResult.getQueryColumns())
                && CollectionUtils.isEmpty(queryResult.getQueryResults());
    }

    /**
     * Build a deterministic 0ms WARNING outcome for empty (0-row) SQL results.
     */
    public static InterpretOutcome buildEmptyResultOutcome(String question, String sql,
            ExecuteContext executeContext) {
        boolean zh = isChineseText(question);
        String conditionHint = extractConditionHint(sql, executeContext);
        if (zh) {
            String warning = StringUtils.isNotBlank(conditionHint)
                    ? "当前查询未返回任何数据（筛选条件：" + conditionHint + "）。"
                    : "当前查询未返回任何数据。";
            String summary = StringUtils.isNotBlank(conditionHint)
                    ? "未查询到符合条件的数据（当前筛选条件：" + conditionHint
                            + "）。建议检查时间范围或筛选值是否过严，或确认该条件下是否存在业务记录。"
                    : "未查询到符合条件的数据。建议检查提问中的筛选条件或时间范围，或确认数据集中是否存在相关记录。";
            return InterpretOutcome.builder()
                    .status(STATUS_WARNING)
                    .relevance(RELEVANCE_PARTIAL)
                    .warning(warning)
                    .summary(summary)
                    .structured(true)
                    .build();
        }
        String warning = StringUtils.isNotBlank(conditionHint)
                ? "The query returned 0 rows (filter: " + conditionHint + ")."
                : "The query returned 0 rows.";
        String summary = StringUtils.isNotBlank(conditionHint)
                ? "No matching records were found for this query (applied filter: " + conditionHint
                        + "). Please verify whether the time range or filter criteria are too restrictive."
                : "No matching records were found for this query. Please check the filter criteria or time range.";
        return InterpretOutcome.builder()
                .status(STATUS_WARNING)
                .relevance(RELEVANCE_PARTIAL)
                .warning(warning)
                .summary(summary)
                .structured(true)
                .build();
    }

    public static String buildRuleHints(ExecuteContext executeContext, int maxRows) {
        if (executeContext == null || executeContext.getResponse() == null) {
            return "";
        }
        QueryResult response = executeContext.getResponse();
        List<QueryColumn> columns = response.getQueryColumns();
        List<Map<String, Object>> rows = response.getQueryResults();
        List<String> hints = new ArrayList<>();

        if (CollectionUtils.isNotEmpty(rows)) {
            int totalRows = rows.size();
            if (totalRows > maxRows) {
                hints.add("Only the first " + maxRows + " of " + totalRows
                        + " returned rows are shown; do not claim these rows are the full dataset.");
            }
            Long limit = resolveEffectiveLimit(executeContext);
            if (limit != null && limit > 0 && totalRows >= limit) {
                hints.add("Returned row count reached query LIMIT (" + limit
                        + "); data may be truncated and should not be treated as complete totals.");
            }
            if (CollectionUtils.isNotEmpty(columns)) {
                List<String> allNullCols = findAllNullMetricColumns(columns, rows);
                if (!allNullCols.isEmpty()) {
                    hints.add("All values are NULL for column(s): "
                            + String.join(", ", allNullCols)
                            + ". NULL indicates no matching records/values were found; "
                            + "do NOT report NULL as 0, and classify as STATUS: WARNING.");
                }
            }
        }
        String missingTimeHint = detectMissingTimeFilterHint(
                resolveQuestion(executeContext), resolveSql(executeContext));
        if (StringUtils.isNotBlank(missingTimeHint)) {
            hints.add(missingTimeHint);
        }
        String semanticExpansionHint = detectSemanticMetricExpansionHint(executeContext);
        if (StringUtils.isNotBlank(semanticExpansionHint)) {
            hints.add(semanticExpansionHint);
        }
        return String.join(" ", hints);
    }

    static String detectSemanticMetricExpansionHint(ExecuteContext executeContext) {
        if (executeContext == null) {
            return "";
        }
        String s2sql = resolveSql(executeContext);
        String physicalSql = resolvePhysicalSql(executeContext);
        if (StringUtils.isBlank(s2sql) || StringUtils.isBlank(physicalSql)
                || StringUtils.equals(s2sql, physicalSql)) {
            return "";
        }
        if (!PHYSICAL_DERIVED_EXPANSION_PATTERN.matcher(physicalSql).find()) {
            return "";
        }
        List<QueryColumn> columns = executeContext.getResponse() != null
                ? executeContext.getResponse().getQueryColumns() : null;
        List<String> expandedMetrics = new ArrayList<>();
        Matcher matcher = WRAPPED_AGG_METRIC_PATTERN.matcher(s2sql);
        while (matcher.find()) {
            String metricRef = matcher.group(1).trim();
            if (StringUtils.isBlank(metricRef)) {
                continue;
            }
            if (isDerivedRatioMetric(metricRef, columns) && !expandedMetrics.contains(metricRef)) {
                expandedMetrics.add(metricRef);
            }
        }
        if (expandedMetrics.isEmpty()) {
            return "";
        }
        return "Semantic SQL note: #SQL is semantic-layer S2SQL; during physical SQL execution, "
                + "derived/ratio metric(s) [" + String.join(", ", expandedMetrics)
                + "] were automatically expanded to their canonical semantic formula "
                + "(e.g., division / distinct count) rather than naively summed or double-averaged. "
                + "Do NOT emit a WARNING solely because #SQL wraps them in SUM() or AVG().";
    }

    private static String resolvePhysicalSql(ExecuteContext executeContext) {
        SemanticParseInfo parseInfo = executeContext.getParseInfo();
        if (parseInfo != null && parseInfo.getSqlInfo() != null
                && StringUtils.isNotBlank(parseInfo.getSqlInfo().getQuerySQL())) {
            return parseInfo.getSqlInfo().getQuerySQL().trim();
        }
        QueryResult response = executeContext.getResponse();
        if (response != null && StringUtils.isNotBlank(response.getQuerySql())) {
            return response.getQuerySql().trim();
        }
        return "";
    }

    private static boolean isDerivedRatioMetric(String metricRef, List<QueryColumn> columns) {
        if (DERIVED_RATIO_NAME_PATTERN.matcher(metricRef).find()) {
            return true;
        }
        if (CollectionUtils.isEmpty(columns)) {
            return false;
        }
        for (QueryColumn col : columns) {
            if (col == null) {
                continue;
            }
            boolean matched = metricRef.equalsIgnoreCase(col.getName())
                    || metricRef.equalsIgnoreCase(col.getBizName())
                    || metricRef.equalsIgnoreCase(col.getMetricBizName());
            if (matched) {
                if (StringUtils.isNotBlank(col.getMetricBizName())
                        && DERIVED_RATIO_NAME_PATTERN.matcher(col.getMetricBizName()).find()) {
                    return true;
                }
                if (StringUtils.isNotBlank(col.getComment())
                        && DERIVED_RATIO_NAME_PATTERN.matcher(col.getComment()).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    static String detectMissingTimeFilterHint(String question, String sql) {
        if (StringUtils.isBlank(question) || StringUtils.isBlank(sql)) {
            return "";
        }
        Matcher yearMatcher = EXPLICIT_YEAR_PATTERN.matcher(question);
        String explicitYearExpr = yearMatcher.find() ? yearMatcher.group().trim() : null;
        Matcher relMatcher = RELATIVE_TIME_PATTERN.matcher(question);
        String relativeTimeExpr = relMatcher.find() ? relMatcher.group().trim() : null;
        if (explicitYearExpr == null && relativeTimeExpr == null) {
            return "";
        }
        Matcher whereMatcher = WHERE_CLAUSE_PATTERN.matcher(sql);
        if (!whereMatcher.find()) {
            String timeExpr = explicitYearExpr != null ? explicitYearExpr : relativeTimeExpr;
            return "CRITICAL: The question specifies a time constraint ('" + timeExpr
                    + "'), but the executed SQL has NO WHERE clause to filter by time. "
                    + "The result reflects unfiltered/all-time data, so you MUST classify as "
                    + "STATUS: MISMATCH (RELEVANCE: PARTIAL) and must NOT claim the result is for '"
                    + timeExpr + "'.";
        }
        String whereClause = whereMatcher.group(1);
        if (explicitYearExpr != null && !FOUR_DIGIT_YEAR_PATTERN.matcher(whereClause).find()) {
            return "CRITICAL: The question specifies year '" + explicitYearExpr
                    + "', but the SQL WHERE clause contains no year filter. "
                    + "Verify carefully and classify as STATUS: MISMATCH if the time constraint is missing.";
        }
        return "";
    }

    public static List<String> findAllNullMetricColumns(List<QueryColumn> columns,
            List<Map<String, Object>> rows) {
        List<String> allNull = new ArrayList<>();
        for (QueryColumn column : columns) {
            if (column == null || StringUtils.isBlank(column.getBizName())) {
                continue;
            }
            if (!"NUMBER".equalsIgnoreCase(column.getShowType())
                    && !"METRIC".equalsIgnoreCase(column.getType())) {
                continue;
            }
            boolean hasNonNull = false;
            for (Map<String, Object> row : rows) {
                if (row != null && row.get(column.getBizName()) != null
                        && StringUtils.isNotBlank(String.valueOf(row.get(column.getBizName())))) {
                    hasNonNull = true;
                    break;
                }
            }
            if (!hasNonNull) {
                allNull.add(StringUtils.defaultIfBlank(column.getName(), column.getBizName()));
            }
        }
        return allNull;
    }

    public static String extractConditionHint(String sql, ExecuteContext executeContext) {
        if (StringUtils.isNotBlank(sql)) {
            Matcher matcher = WHERE_CLAUSE_PATTERN.matcher(sql);
            if (matcher.find()) {
                String where = matcher.group(1).replaceAll("\\s+", " ").trim();
                if (StringUtils.isNotBlank(where)) {
                    return StringUtils.abbreviate(where, MAX_WHERE_SNIPPET_LENGTH);
                }
            }
        }
        if (executeContext != null && executeContext.getParseInfo() != null) {
            DateConf dateInfo = executeContext.getParseInfo().getDateInfo();
            if (dateInfo != null && StringUtils.isNotBlank(dateInfo.getStartDate())
                    && StringUtils.isNotBlank(dateInfo.getEndDate())) {
                return dateInfo.getStartDate() + " ~ " + dateInfo.getEndDate();
            }
        }
        return "";
    }

    public static boolean isChineseText(String text) {
        return StringUtils.isNotBlank(text) && CJK_PATTERN.matcher(text).find();
    }

    /**
     * Parse structured STATUS/RELEVANCE/WARNING/SUMMARY output.
     * Gracefully degrades to PASS + plain summary when a legacy custom prompt is used.
     */
    public static InterpretOutcome parseResponse(String rawText) {
        if (StringUtils.isBlank(rawText)) {
            return InterpretOutcome.builder()
                    .status(STATUS_PASS)
                    .relevance(RELEVANCE_HIGH)
                    .summary("")
                    .structured(false)
                    .build();
        }
        String trimmed = rawText.trim();
        Matcher statusMatcher = STATUS_LINE_PATTERN.matcher(trimmed);
        Matcher summaryMatcher = SUMMARY_MARKER_PATTERN.matcher(trimmed);
        if (!statusMatcher.find() && !summaryMatcher.find()) {
            return InterpretOutcome.builder()
                    .status(STATUS_PASS)
                    .relevance(RELEVANCE_HIGH)
                    .warning(null)
                    .summary(trimmed)
                    .structured(false)
                    .build();
        }

        statusMatcher.reset();
        String status = STATUS_PASS;
        if (statusMatcher.find()) {
            status = normalizeStatus(statusMatcher.group(1));
        }

        Matcher relevanceMatcher = RELEVANCE_LINE_PATTERN.matcher(trimmed);
        String relevance = defaultRelevanceForStatus(status);
        if (relevanceMatcher.find()) {
            relevance = normalizeRelevance(relevanceMatcher.group(1), relevance);
        }

        Matcher warningMatcher = WARNING_LINE_PATTERN.matcher(trimmed);
        String warning = null;
        if (warningMatcher.find()) {
            warning = normalizeWarning(warningMatcher.group(1));
        }
        if (STATUS_PASS.equals(status)) {
            warning = null;
        }

        summaryMatcher.reset();
        String summary;
        if (summaryMatcher.find()) {
            summary = trimmed.substring(summaryMatcher.end()).trim();
        } else {
            summary = stripHeaderLines(trimmed);
        }
        if (StringUtils.isBlank(summary) && StringUtils.isNotBlank(warning)) {
            summary = warning;
        }

        return InterpretOutcome.builder()
                .status(status)
                .relevance(relevance)
                .warning(warning)
                .summary(summary)
                .structured(true)
                .build();
    }

    private static String normalizeStatus(String raw) {
        if (StringUtils.isBlank(raw)) {
            return STATUS_PASS;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (upper.contains(STATUS_MISMATCH)) {
            return STATUS_MISMATCH;
        }
        if (upper.contains(STATUS_WARNING)) {
            return STATUS_WARNING;
        }
        return STATUS_PASS;
    }

    private static String defaultRelevanceForStatus(String status) {
        if (STATUS_MISMATCH.equals(status)) {
            return RELEVANCE_LOW;
        }
        if (STATUS_WARNING.equals(status)) {
            return RELEVANCE_PARTIAL;
        }
        return RELEVANCE_HIGH;
    }

    private static String normalizeRelevance(String raw, String fallback) {
        if (StringUtils.isBlank(raw)) {
            return fallback;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (upper.contains(RELEVANCE_LOW)) {
            return RELEVANCE_LOW;
        }
        if (upper.contains(RELEVANCE_PARTIAL)) {
            return RELEVANCE_PARTIAL;
        }
        if (upper.contains(RELEVANCE_HIGH)) {
            return RELEVANCE_HIGH;
        }
        return fallback;
    }

    private static String normalizeWarning(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        String cleaned = raw.trim().replaceAll("^\\*+|\\*+$", "").trim();
        if (StringUtils.isBlank(cleaned)
                || "NONE".equalsIgnoreCase(cleaned)
                || "N/A".equalsIgnoreCase(cleaned)
                || "NULL".equalsIgnoreCase(cleaned)
                || "无".equals(cleaned)) {
            return null;
        }
        return cleaned;
    }

    private static String stripHeaderLines(String text) {
        String[] lines = text.split("\\r?\\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (STATUS_LINE_PATTERN.matcher(line).matches()
                    || RELEVANCE_LINE_PATTERN.matcher(line).matches()
                    || WARNING_LINE_PATTERN.matcher(line).matches()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(line);
        }
        return sb.toString().trim();
    }
}
