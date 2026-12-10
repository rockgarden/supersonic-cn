package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.pojo.Constants;
import com.tencent.supersonic.common.pojo.enums.DataFormatTypeEnum;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaItem;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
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
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared stateless S2SQL cleaning, guardrail validation, and schema formatting helpers reused by
 * both parse-phase {@link LLMSqlCorrector} and execute-phase feedback correction.
 */
public final class S2SqlGuardrailHelper {

    public static final Pattern THINK_BLOCK_PATTERN =
            Pattern.compile("(?is)<think>.*?</think>");
    public static final Pattern CODE_FENCE_PATTERN =
            Pattern.compile("(?is)```(?:json|sql)?\\s*(.*?)\\s*```");
    private static final Set<String> AGGREGATE_FUNCTIONS = Set.of(
            "sum", "count", "avg", "min", "max", "count_distinct",
            "stddev", "stddev_pop", "stddev_samp", "variance", "var_pop", "var_samp",
            "group_concat", "string_agg", "array_agg", "listagg");

    private S2SqlGuardrailHelper() {
    }

    public static String cleanCandidateSql(String rawSql) {
        if (StringUtils.isBlank(rawSql)) {
            return "";
        }
        String withoutThink = THINK_BLOCK_PATTERN.matcher(rawSql).replaceAll("").trim();
        if (StringUtils.isBlank(withoutThink)) {
            return "";
        }
        Matcher fenceMatcher = CODE_FENCE_PATTERN.matcher(withoutThink);
        while (fenceMatcher.find()) {
            String block = fenceMatcher.group(1).trim();
            String upper = block.toUpperCase();
            if (upper.startsWith("SELECT") || upper.startsWith("WITH")) {
                return stripTrailingSemicolon(block);
            }
        }
        return stripTrailingSemicolon(stripSqlCodeFence(withoutThink));
    }

    public static String extractCandidateSqlFromRawText(String text) {
        if (StringUtils.isBlank(text)) {
            return null;
        }
        String cleaned = THINK_BLOCK_PATTERN.matcher(text).replaceAll("").trim();
        if (StringUtils.isBlank(cleaned)) {
            return null;
        }
        Matcher fenceMatcher = CODE_FENCE_PATTERN.matcher(cleaned);
        while (fenceMatcher.find()) {
            String block = fenceMatcher.group(1).trim();
            String upper = block.toUpperCase();
            if (upper.startsWith("SELECT") || upper.startsWith("WITH")) {
                return stripTrailingSemicolon(block);
            }
        }
        String trimmed = stripSqlCodeFence(cleaned);
        String upper = trimmed.toUpperCase();
        if (upper.startsWith("SELECT") || upper.startsWith("WITH")) {
            return stripTrailingSemicolon(trimmed);
        }
        return null;
    }

    public static boolean isAbstentionResponse(String rawText) {
        if (StringUtils.isBlank(rawText)) {
            return true;
        }
        String cleaned = THINK_BLOCK_PATTERN.matcher(rawText).replaceAll("").trim();
        cleaned = stripSqlCodeFence(cleaned).replaceAll("^[\"'`*]+|[\"'`*]+$", "").trim();
        return StringUtils.isBlank(cleaned)
                || "NONE".equalsIgnoreCase(cleaned)
                || "N/A".equalsIgnoreCase(cleaned)
                || "NULL".equalsIgnoreCase(cleaned)
                || "NO_CHANGE".equalsIgnoreCase(cleaned)
                || "NO CHANGE".equalsIgnoreCase(cleaned)
                || "无".equals(cleaned);
    }

    /**
     * Validate that the SQL parses cleanly and is strictly a read-only SELECT statement.
     */
    public static boolean isReadOnlySelect(String sql) {
        if (StringUtils.isBlank(sql)) {
            return false;
        }
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            return statement instanceof Select;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Whitespace-normalized case-insensitive SQL equivalence check.
     * Preferred over SqlValidHelper.equals because SqlValidHelper.equals ignores LIMIT, GROUP BY,
     * ORDER BY direction, and CTE structure.
     */
    public static boolean isEquivalentSql(String sqlA, String sqlB) {
        if (StringUtils.isBlank(sqlA) && StringUtils.isBlank(sqlB)) {
            return true;
        }
        if (StringUtils.isBlank(sqlA) || StringUtils.isBlank(sqlB)) {
            return false;
        }
        String normA = StringUtils.normalizeSpace(stripTrailingSemicolon(sqlA));
        String normB = StringUtils.normalizeSpace(stripTrailingSemicolon(sqlB));
        return normA.equalsIgnoreCase(normB);
    }

    public static Set<String> collectValidTables(SemanticParseInfo semanticParseInfo,
            String originalSql) {
        Set<String> validTables = new HashSet<>();
        if (semanticParseInfo != null) {
            if (semanticParseInfo.getDataSet() != null) {
                if (StringUtils.isNotBlank(semanticParseInfo.getDataSet().getName())) {
                    validTables.add(cleanTableName(semanticParseInfo.getDataSet().getName()));
                }
                if (StringUtils.isNotBlank(semanticParseInfo.getDataSet().getBizName())) {
                    validTables.add(cleanTableName(semanticParseInfo.getDataSet().getBizName()));
                }
            }
            if (semanticParseInfo.getDataSetId() != null) {
                validTables.add(
                        cleanTableName(Constants.TABLE_PREFIX + semanticParseInfo.getDataSetId()));
                validTables.add(cleanTableName("tb_" + semanticParseInfo.getDataSetId()));
                validTables.add(cleanTableName("t_" + semanticParseInfo.getDataSetId()));
            }
        }
        if (StringUtils.isNotBlank(originalSql)) {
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
        }
        return validTables;
    }

    public static String buildFallbackSchema(SemanticParseInfo semanticParseInfo,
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
        if (semanticParseInfo != null
                && !CollectionUtils.isEmpty(semanticParseInfo.getElementMatches())) {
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

    public static Set<String> findSemanticViolations(String sql, DataSetSchema dsSchema,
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
                        // Do not descend into subqueries.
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

    public static String cleanTableName(String table) {
        if (table == null) {
            return "";
        }
        return table.replace("`", "").replace("\"", "").replace("'", "").trim().toLowerCase();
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

    private static void collectPlainSelectsAndCtes(Select select, List<PlainSelect> plainSelects,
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

    private static void collectSubqueryFromItem(FromItem fromItem, List<PlainSelect> plainSelects,
            Set<String> cteNames) {
        if (fromItem instanceof ParenthesedSelect sub) {
            collectPlainSelectsAndCtes(sub.getSelect(), plainSelects, cteNames);
        }
    }

    private static boolean directlyQueriesDatasetTable(PlainSelect plainSelect,
            Set<String> cteNames, Set<String> validTables) {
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

    private static boolean hasUnaggregatedSelectColumn(PlainSelect plainSelect) {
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

    private static Set<String> collectPureMetricNames(DataSetSchema dsSchema) {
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

    private static void addElementIdentifiers(Collection<SchemaElement> elements,
            Set<String> target) {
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
}
