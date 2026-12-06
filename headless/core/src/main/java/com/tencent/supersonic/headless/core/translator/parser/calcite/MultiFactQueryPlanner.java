package com.tencent.supersonic.headless.core.translator.parser.calcite;

import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.pojo.enums.AggOperatorEnum;
import com.tencent.supersonic.headless.api.pojo.Dimension;
import com.tencent.supersonic.headless.api.pojo.Identify;
import com.tencent.supersonic.headless.api.pojo.enums.IdentifyType;
import com.tencent.supersonic.headless.api.pojo.response.DimSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.core.pojo.JoinRelation;
import com.tencent.supersonic.headless.core.pojo.Ontology;
import com.tencent.supersonic.headless.core.pojo.OntologyQuery;
import com.tencent.supersonic.headless.core.pojo.QueryStatement;
import com.tencent.supersonic.headless.core.pojo.SqlQuery;
import com.tencent.supersonic.headless.core.pojo.StructQuery;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.WithItem;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Triple;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Detects fan-out multi-fact queries (e.g., N:1:M Chasm Trap or 1:N Fan Trap) and validates
 * whether the query can be safely rewritten via Split-Aggregate-Join without losing any WHERE
 * filter (including RLS row-permission filters) or changing outer column names/order.
 */
@Slf4j
public class MultiFactQueryPlanner {

    private static final Set<String> AGG_FUNCTIONS = new HashSet<>(Arrays.asList(
            "sum", "count", "avg", "min", "max", "stddev", "stddev_pop", "stddev_samp",
            "var_pop", "var_samp", "variance", "group_concat", "array_agg", "string_agg",
            "median", "percentile", "percentile_cont", "percentile_disc", "approx_distinct",
            "count_distinct"));

    public enum DecisionStatus {
        NOT_APPLICABLE,
        SPLITTABLE,
        SKIPPED_UNSAFE,
        UNSPLITTABLE_CROSS_FACT_AGG
    }

    @Data
    @Builder
    public static class GroupByItem {
        private String alias;
        private String exprSql;
        /** Original column name if the group-by expression is a simple Column, else null. */
        private String columnName;
    }

    @Data
    @Builder
    public static class FactMetricItem {
        private String alias;
        private String exprSql;
    }

    @Data
    @Builder
    public static class FactBranchPlan {
        private String factModelName;
        private String baseCteName;
        private String factCteName;
        /** Reachable models in BFS order (fact model + N:1 / 1:1 dimension models). */
        private LinkedHashSet<String> reachableModels;
        /** Models actually required for this branch's metrics, GROUP BY, and WHERE. */
        private LinkedHashSet<String> requiredModels;
        /** Dimensions resolved per model for this branch. */
        private Map<String, Set<DimSchemaResp>> requiredDimensions;
        /** Metrics owned by this fact model. */
        private Set<MetricSchemaResp> metrics;
        /** Atomic metric expressions pushed into this fact CTE. */
        private List<FactMetricItem> metricItems;
    }

    @Data
    @Builder
    public static class MultiFactPlan {
        private DecisionStatus status;
        private String reason;
        private List<FactBranchPlan> branches;
        private List<GroupByItem> groupByItems;
        private String whereSql;
        private List<String> outerSelectItems;
        private String outerHavingSql;
        private List<String> outerOrderByItems;
        private String outerLimitSql;
        private boolean supportWith;
        /** Non-null when rewriting an aggregated CTE in-place: name of the rewritten CTE. */
        private String wrappedCteName;
        /** Non-null when rewriting an aggregated CTE in-place: outer SELECT kept verbatim. */
        private String wrappedOuterSql;
    }

    public MultiFactPlan plan(QueryStatement queryStatement) {
        if (queryStatement == null || queryStatement.getOntologyQuery() == null
                || queryStatement.getOntology() == null || queryStatement.getSqlQuery() == null) {
            return notApplicable("missing query components");
        }
        SqlQuery sqlQuery = queryStatement.getSqlQuery();
        if (isMetricRatioQuery(queryStatement)) {
            return notApplicable("metric ratio query");
        }
        String candidateSql = StringUtils.defaultIfBlank(
                sqlQuery.getPreMetricExprSql(), sqlQuery.getSql());
        if (StringUtils.isBlank(candidateSql)) {
            return notApplicable("empty sql");
        }

        Ontology ontology = queryStatement.getOntology();
        OntologyQuery ontologyQuery = queryStatement.getOntologyQuery();
        List<String> metricModelNames = ontologyQuery.getMetricMap().entrySet().stream()
                .filter(e -> CollectionUtils.isNotEmpty(e.getValue()))
                .map(Map.Entry::getKey)
                .filter(name -> ontology.getModelMap().containsKey(name))
                .sorted()
                .collect(Collectors.toList());
        if (metricModelNames.size() <= 1) {
            return notApplicable("single or zero metric model");
        }
        if (CollectionUtils.isEmpty(ontology.getJoinRelations())) {
            return notApplicable("no join relations");
        }
        if (!hasFanOutAmongMetricModels(metricModelNames, ontology)) {
            return notApplicable("strict 1:1 metric models without fan-out");
        }

        PreparedSelect prepared = preparePlainSelect(candidateSql, sqlQuery.getTable(),
                sqlQuery.isSupportWith());
        if (prepared == null) {
            return skipped("complex SQL structure (multi-CTE/UNION/JOIN/subquery/window/DISTINCT)");
        }
        PlainSelect plainSelect = prepared.plainSelect;

        // Build metric bizName/name -> owning fact model map
        Map<String, String> metricColumnToModel = new HashMap<>();
        for (String modelName : metricModelNames) {
            Set<MetricSchemaResp> metrics = ontologyQuery.getMetricsByModel(modelName);
            if (CollectionUtils.isEmpty(metrics)) {
                continue;
            }
            for (MetricSchemaResp metric : metrics) {
                if (StringUtils.isNotBlank(metric.getBizName())) {
                    metricColumnToModel.put(normalize(metric.getBizName()), modelName);
                }
                if (StringUtils.isNotBlank(metric.getName())) {
                    metricColumnToModel.put(normalize(metric.getName()), modelName);
                }
            }
        }

        // Compute safe N:1 / 1:1 reachable models for each fact model
        Map<String, LinkedHashSet<String>> safeReachableMap = new LinkedHashMap<>();
        Map<String, Map<String, List<String>>> parentPathMap = new HashMap<>();
        for (String factModel : metricModelNames) {
            Map<String, List<String>> paths = new LinkedHashMap<>();
            LinkedHashSet<String> reachable = computeSafeReachableModels(factModel, ontology, paths);
            safeReachableMap.put(factModel, reachable);
            parentPathMap.put(factModel, paths);
        }

        // Validate WHERE safety across EVERY fact branch (hard RLS & filter guarantee)
        Expression whereExpr = plainSelect.getWhere();
        Set<String> whereColumns = new LinkedHashSet<>();
        if (whereExpr != null) {
            if (containsSubqueryOrWindow(whereExpr)) {
                return skipped("WHERE contains subquery or window expression");
            }
            collectColumnNames(whereExpr, whereColumns);
            for (String col : whereColumns) {
                if (metricColumnToModel.containsKey(normalize(col))) {
                    return skipped("WHERE references metric column: " + col);
                }
            }
        }

        // Extract and validate GROUP BY expressions across EVERY fact branch
        List<GroupByItem> groupByItems = new ArrayList<>();
        Map<String, String> groupByKeyToAlias = new LinkedHashMap<>();
        Map<String, String> groupByColToAlias = new LinkedHashMap<>();
        Set<String> groupByColumns = new LinkedHashSet<>();
        GroupByElement groupBy = plainSelect.getGroupBy();
        if (groupBy != null && groupBy.getGroupByExpressionList() != null) {
            int gIdx = 1;
            for (Object obj : groupBy.getGroupByExpressionList()) {
                Expression gExpr = (Expression) obj;
                if (containsAggregateOrSubqueryOrWindow(gExpr)) {
                    return skipped("GROUP BY contains aggregate/subquery/window");
                }
                Set<String> cols = new LinkedHashSet<>();
                collectColumnNames(gExpr, cols);
                for (String c : cols) {
                    if (metricColumnToModel.containsKey(normalize(c))) {
                        return skipped("GROUP BY references metric column: " + c);
                    }
                }
                groupByColumns.addAll(cols);
                String alias = "_g_" + gIdx++;
                String colName = gExpr instanceof Column
                        ? normalize(((Column) gExpr).getColumnName()) : null;
                groupByItems.add(GroupByItem.builder()
                        .alias(alias)
                        .exprSql(gExpr.toString())
                        .columnName(colName)
                        .build());
                groupByKeyToAlias.put(normalizeExprKey(gExpr), alias);
                if (colName != null) {
                    groupByColToAlias.put(colName, alias);
                }
            }
        }

        // Initialize per-branch required model & dimension trackers
        Map<String, FactBranchPlan> branchMap = new LinkedHashMap<>();
        int branchSeq = 1;
        for (String factModel : metricModelNames) {
            LinkedHashSet<String> reqModels = new LinkedHashSet<>();
            reqModels.add(factModel);
            branchMap.put(factModel, FactBranchPlan.builder()
                    .factModelName(factModel)
                    .baseCteName("s2_base_" + branchSeq)
                    .factCteName("s2_fact_" + branchSeq)
                    .reachableModels(safeReachableMap.get(factModel))
                    .requiredModels(reqModels)
                    .requiredDimensions(new LinkedHashMap<>())
                    .metrics(new LinkedHashSet<>(ontologyQuery.getMetricsByModel(factModel)))
                    .metricItems(new ArrayList<>())
                    .build());
            branchSeq++;
        }

        // Verify and bind EVERY WHERE and GROUP BY column on EVERY branch
        Set<String> sharedRequiredColumns = new LinkedHashSet<>();
        sharedRequiredColumns.addAll(whereColumns);
        sharedRequiredColumns.addAll(groupByColumns);
        for (FactBranchPlan branch : branchMap.values()) {
            for (String col : sharedRequiredColumns) {
                if (!bindColumnToBranch(col, branch, ontology,
                        parentPathMap.get(branch.getFactModelName()))) {
                    return skipped("column [" + col + "] is not safely reachable in fact branch ["
                            + branch.getFactModelName() + "]");
                }
            }
        }

        // Track deduped pushed metric expressions per branch
        Map<String, Map<String, String>> branchExprToAlias = new HashMap<>();
        for (String factModel : metricModelNames) {
            branchExprToAlias.put(factModel, new LinkedHashMap<>());
        }
        int[] metricSeq = new int[] {1};

        // Split SELECT items
        List<SelectItem<?>> selectItems = plainSelect.getSelectItems();
        if (CollectionUtils.isEmpty(selectItems)) {
            return skipped("empty SELECT items");
        }
        List<String> outerSelectItems = new ArrayList<>(selectItems.size());
        Set<String> outerSelectAliases = new HashSet<>();
        for (SelectItem<?> item : selectItems) {
            Expression expr = item.getExpression();
            if (expr == null || expr instanceof AllColumns) {
                return skipped("wildcard or null SELECT item");
            }
            if (containsSubqueryOrWindow(expr)) {
                return skipped("SELECT item contains subquery or window function");
            }
            RewriteOutcome rewritten = rewriteExpressionForOuter(
                    expr, metricColumnToModel, groupByKeyToAlias, groupByColToAlias,
                    outerSelectAliases, branchMap, branchExprToAlias, metricSeq,
                    ontology, parentPathMap, false);
            if (rewritten.status != DecisionStatus.SPLITTABLE) {
                return MultiFactPlan.builder()
                        .status(rewritten.status)
                        .reason(rewritten.reason)
                        .build();
            }
            Alias alias = item.getAlias();
            if (alias != null && StringUtils.isNotBlank(alias.getName())) {
                outerSelectAliases.add(normalize(alias.getName()));
                outerSelectItems.add(rewritten.sql + " AS " + alias.getName());
            } else if (expr instanceof Column) {
                String rawColName = ((Column) expr).getColumnName();
                outerSelectAliases.add(normalize(rawColName));
                outerSelectItems.add(rewritten.sql + " AS " + rawColName);
            } else {
                String inferredAlias = inferSingleMetricAlias(expr, metricColumnToModel, outerSelectAliases);
                if (inferredAlias != null) {
                    outerSelectAliases.add(normalize(inferredAlias));
                    outerSelectItems.add(rewritten.sql + " AS " + inferredAlias);
                } else {
                    outerSelectItems.add(rewritten.sql);
                }
            }
        }

        // Split HAVING (optional)
        String outerHavingSql = null;
        if (plainSelect.getHaving() != null) {
            if (containsSubqueryOrWindow(plainSelect.getHaving())) {
                return skipped("HAVING contains subquery or window");
            }
            RewriteOutcome havingOutcome = rewriteExpressionForOuter(
                    plainSelect.getHaving(), metricColumnToModel, groupByKeyToAlias,
                    groupByColToAlias, outerSelectAliases, branchMap, branchExprToAlias,
                    metricSeq, ontology, parentPathMap, true);
            if (havingOutcome.status != DecisionStatus.SPLITTABLE) {
                return MultiFactPlan.builder()
                        .status(havingOutcome.status)
                        .reason(havingOutcome.reason)
                        .build();
            }
            outerHavingSql = havingOutcome.sql;
        }

        // Split ORDER BY (optional)
        List<String> outerOrderByItems = new ArrayList<>();
        if (CollectionUtils.isNotEmpty(plainSelect.getOrderByElements())) {
            for (OrderByElement orderBy : plainSelect.getOrderByElements()) {
                Expression orderExpr = orderBy.getExpression();
                String rewrittenOrderExpr;
                if (orderExpr instanceof LongValue) {
                    // Positional ORDER BY (e.g. ORDER BY 1 DESC) stays valid since column order is preserved
                    rewrittenOrderExpr = orderExpr.toString();
                } else {
                    RewriteOutcome orderOutcome = rewriteExpressionForOuter(
                            orderExpr, metricColumnToModel, groupByKeyToAlias, groupByColToAlias,
                            outerSelectAliases, branchMap, branchExprToAlias, metricSeq,
                            ontology, parentPathMap, true);
                    if (orderOutcome.status != DecisionStatus.SPLITTABLE) {
                        return MultiFactPlan.builder()
                                .status(orderOutcome.status)
                                .reason(orderOutcome.reason)
                                .build();
                    }
                    rewrittenOrderExpr = orderOutcome.sql;
                }
                StringBuilder ob = new StringBuilder(rewrittenOrderExpr);
                if (orderBy.isAscDescPresent()) {
                    ob.append(orderBy.isAsc() ? " ASC" : " DESC");
                }
                if (orderBy.getNullOrdering() != null) {
                    ob.append(" NULLS ").append(orderBy.getNullOrdering().name());
                }
                outerOrderByItems.add(ob.toString());
            }
        }

        // Ensure at least 2 branches actually have pushed metric items
        List<FactBranchPlan> activeBranches = branchMap.values().stream()
                .filter(b -> !b.getMetricItems().isEmpty())
                .collect(Collectors.toList());
        if (activeBranches.size() <= 1) {
            return notApplicable("fewer than 2 active metric branches after planning");
        }

        String outerLimitSql = plainSelect.getLimit() != null
                ? plainSelect.getLimit().toString().trim() : null;
        if (plainSelect.getOffset() != null) {
            String offsetStr = plainSelect.getOffset().toString().trim();
            outerLimitSql = outerLimitSql == null ? offsetStr : outerLimitSql + " " + offsetStr;
        }

        return MultiFactPlan.builder()
                .status(DecisionStatus.SPLITTABLE)
                .reason("detected fan-out across " + activeBranches.size() + " fact models")
                .branches(activeBranches)
                .groupByItems(groupByItems)
                .whereSql(whereExpr != null ? whereExpr.toString() : null)
                .outerSelectItems(outerSelectItems)
                .outerHavingSql(outerHavingSql)
                .outerOrderByItems(outerOrderByItems)
                .outerLimitSql(outerLimitSql)
                .supportWith(sqlQuery.isSupportWith())
                .wrappedCteName(prepared.wrappedCteName)
                .wrappedOuterSql(prepared.wrappedOuterSql)
                .build();
    }

    private RewriteOutcome rewriteExpressionForOuter(
            Expression expr,
            Map<String, String> metricColumnToModel,
            Map<String, String> groupByKeyToAlias,
            Map<String, String> groupByColToAlias,
            Set<String> outerSelectAliases,
            Map<String, FactBranchPlan> branchMap,
            Map<String, Map<String, String>> branchExprToAlias,
            int[] metricSeq,
            Ontology ontology,
            Map<String, Map<String, List<String>>> parentPathMap,
            boolean allowSelectAliasReference) {

        String exprKey = normalizeExprKey(expr);
        if (groupByKeyToAlias.containsKey(exprKey)) {
            return RewriteOutcome.ok("s2_dim_spine." + groupByKeyToAlias.get(exprKey));
        }

        if (allowSelectAliasReference && expr instanceof Column) {
            String norm = normalize(((Column) expr).getColumnName());
            if (outerSelectAliases.contains(norm) && !groupByColToAlias.containsKey(norm)) {
                return RewriteOutcome.ok(expr.toString());
            }
        }

        Set<String> referencedMetricModels = collectReferencedMetricModels(expr, metricColumnToModel);
        if (referencedMetricModels.isEmpty()) {
            // Pure dimension / literal / expression over GROUP BY columns
            if (expr instanceof Column) {
                String norm = normalize(((Column) expr).getColumnName());
                if (groupByColToAlias.containsKey(norm)) {
                    return RewriteOutcome.ok("s2_dim_spine." + groupByColToAlias.get(norm));
                }
                return RewriteOutcome.skipped("unaggregated non-GROUP BY column: " + expr);
            }
            if (isAggregateFunction(expr)) {
                return RewriteOutcome.skipped("aggregate over non-metric column without owner: " + expr);
            }
            return rewriteCompositeExpression(expr, metricColumnToModel, groupByKeyToAlias,
                    groupByColToAlias, outerSelectAliases, branchMap, branchExprToAlias,
                    metricSeq, ontology, parentPathMap, allowSelectAliasReference);
        }

        if (referencedMetricModels.size() == 1) {
            String ownerModel = referencedMetricModels.iterator().next();
            FactBranchPlan branch = branchMap.get(ownerModel);
            // Verify all non-metric columns in this expression are reachable in owner branch
            Set<String> allCols = new LinkedHashSet<>();
            collectColumnNames(expr, allCols);
            for (String col : allCols) {
                if (!metricColumnToModel.containsKey(normalize(col))) {
                    if (!bindColumnToBranch(col, branch, ontology, parentPathMap.get(ownerModel))) {
                        return RewriteOutcome.skipped("column [" + col
                                + "] in metric expression not reachable in branch [" + ownerModel + "]");
                    }
                }
            }
            // Push down this single-fact expression into branch CTE
            Map<String, String> exprCache = branchExprToAlias.get(ownerModel);
            String alias = exprCache.get(exprKey);
            if (alias == null) {
                alias = "_m_" + metricSeq[0]++;
                exprCache.put(exprKey, alias);
                branch.getMetricItems().add(FactMetricItem.builder()
                        .alias(alias)
                        .exprSql(expr.toString())
                        .build());
            }
            return RewriteOutcome.ok(branch.getFactCteName() + "." + alias);
        }

        // References >= 2 metric models: cannot split inside an aggregate function
        if (isAggregateFunction(expr)) {
            return RewriteOutcome.unsplittable(
                    "single aggregate function mixes metrics from multiple fact models: " + expr);
        }
        return rewriteCompositeExpression(expr, metricColumnToModel, groupByKeyToAlias,
                groupByColToAlias, outerSelectAliases, branchMap, branchExprToAlias,
                metricSeq, ontology, parentPathMap, allowSelectAliasReference);
    }

    private RewriteOutcome rewriteCompositeExpression(
            Expression expr,
            Map<String, String> metricColumnToModel,
            Map<String, String> groupByKeyToAlias,
            Map<String, String> groupByColToAlias,
            Set<String> outerSelectAliases,
            Map<String, FactBranchPlan> branchMap,
            Map<String, Map<String, String>> branchExprToAlias,
            int[] metricSeq,
            Ontology ontology,
            Map<String, Map<String, List<String>>> parentPathMap,
            boolean allowSelectAliasReference) {

        if (expr instanceof Parenthesis) {
            Parenthesis p = (Parenthesis) expr;
            RewriteOutcome inner = rewriteExpressionForOuter(p.getExpression(), metricColumnToModel,
                    groupByKeyToAlias, groupByColToAlias, outerSelectAliases, branchMap,
                    branchExprToAlias, metricSeq, ontology, parentPathMap, allowSelectAliasReference);
            if (inner.status != DecisionStatus.SPLITTABLE) {
                return inner;
            }
            return RewriteOutcome.ok("(" + inner.sql + ")");
        }
        if (expr instanceof BinaryExpression) {
            BinaryExpression bin = (BinaryExpression) expr;
            RewriteOutcome left = rewriteExpressionForOuter(bin.getLeftExpression(),
                    metricColumnToModel, groupByKeyToAlias, groupByColToAlias, outerSelectAliases,
                    branchMap, branchExprToAlias, metricSeq, ontology, parentPathMap,
                    allowSelectAliasReference);
            if (left.status != DecisionStatus.SPLITTABLE) {
                return left;
            }
            RewriteOutcome right = rewriteExpressionForOuter(bin.getRightExpression(),
                    metricColumnToModel, groupByKeyToAlias, groupByColToAlias, outerSelectAliases,
                    branchMap, branchExprToAlias, metricSeq, ontology, parentPathMap,
                    allowSelectAliasReference);
            if (right.status != DecisionStatus.SPLITTABLE) {
                return right;
            }
            return RewriteOutcome.ok(left.sql + " " + bin.getStringExpression() + " " + right.sql);
        }
        if (expr instanceof SignedExpression) {
            SignedExpression signed = (SignedExpression) expr;
            RewriteOutcome inner = rewriteExpressionForOuter(signed.getExpression(),
                    metricColumnToModel, groupByKeyToAlias, groupByColToAlias, outerSelectAliases,
                    branchMap, branchExprToAlias, metricSeq, ontology, parentPathMap,
                    allowSelectAliasReference);
            if (inner.status != DecisionStatus.SPLITTABLE) {
                return inner;
            }
            return RewriteOutcome.ok(signed.getSign() + inner.sql);
        }
        if (expr instanceof CastExpression) {
            CastExpression cast = (CastExpression) expr;
            RewriteOutcome inner = rewriteExpressionForOuter(cast.getLeftExpression(),
                    metricColumnToModel, groupByKeyToAlias, groupByColToAlias, outerSelectAliases,
                    branchMap, branchExprToAlias, metricSeq, ontology, parentPathMap,
                    allowSelectAliasReference);
            if (inner.status != DecisionStatus.SPLITTABLE) {
                return inner;
            }
            return RewriteOutcome.ok("CAST(" + inner.sql + " AS " + cast.getColDataType() + ")");
        }
        if (expr instanceof Function) {
            Function fn = (Function) expr;
            if (isAggregateFunction(fn)) {
                return RewriteOutcome.unsplittable("cannot split aggregate function: " + fn);
            }
            List<String> args = new ArrayList<>();
            ExpressionList<?> params = fn.getParameters();
            if (params != null) {
                for (Expression arg : params) {
                    RewriteOutcome argOutcome = rewriteExpressionForOuter(arg, metricColumnToModel,
                            groupByKeyToAlias, groupByColToAlias, outerSelectAliases, branchMap,
                            branchExprToAlias, metricSeq, ontology, parentPathMap,
                            allowSelectAliasReference);
                    if (argOutcome.status != DecisionStatus.SPLITTABLE) {
                        return argOutcome;
                    }
                    args.add(argOutcome.sql);
                }
            }
            return RewriteOutcome.ok(fn.getName() + "(" + String.join(", ", args) + ")");
        }
        if (expr instanceof CaseExpression) {
            CaseExpression ce = (CaseExpression) expr;
            StringBuilder sb = new StringBuilder("CASE");
            if (ce.getSwitchExpression() != null) {
                RewriteOutcome sw = rewriteExpressionForOuter(ce.getSwitchExpression(),
                        metricColumnToModel, groupByKeyToAlias, groupByColToAlias,
                        outerSelectAliases, branchMap, branchExprToAlias, metricSeq, ontology,
                        parentPathMap, allowSelectAliasReference);
                if (sw.status != DecisionStatus.SPLITTABLE) {
                    return sw;
                }
                sb.append(" ").append(sw.sql);
            }
            if (ce.getWhenClauses() != null) {
                for (WhenClause wc : ce.getWhenClauses()) {
                    RewriteOutcome w = rewriteExpressionForOuter(wc.getWhenExpression(),
                            metricColumnToModel, groupByKeyToAlias, groupByColToAlias,
                            outerSelectAliases, branchMap, branchExprToAlias, metricSeq, ontology,
                            parentPathMap, allowSelectAliasReference);
                    if (w.status != DecisionStatus.SPLITTABLE) {
                        return w;
                    }
                    RewriteOutcome t = rewriteExpressionForOuter(wc.getThenExpression(),
                            metricColumnToModel, groupByKeyToAlias, groupByColToAlias,
                            outerSelectAliases, branchMap, branchExprToAlias, metricSeq, ontology,
                            parentPathMap, allowSelectAliasReference);
                    if (t.status != DecisionStatus.SPLITTABLE) {
                        return t;
                    }
                    sb.append(" WHEN ").append(w.sql).append(" THEN ").append(t.sql);
                }
            }
            if (ce.getElseExpression() != null) {
                RewriteOutcome el = rewriteExpressionForOuter(ce.getElseExpression(),
                        metricColumnToModel, groupByKeyToAlias, groupByColToAlias,
                        outerSelectAliases, branchMap, branchExprToAlias, metricSeq, ontology,
                        parentPathMap, allowSelectAliasReference);
                if (el.status != DecisionStatus.SPLITTABLE) {
                    return el;
                }
                sb.append(" ELSE ").append(el.sql);
            }
            sb.append(" END");
            return RewriteOutcome.ok(sb.toString());
        }

        // Literal / constant (contains no columns at all)
        Set<String> cols = new HashSet<>();
        collectColumnNames(expr, cols);
        if (cols.isEmpty()) {
            return RewriteOutcome.ok(expr.toString());
        }
        return RewriteOutcome.skipped("unsupported composite expression in multi-fact query: " + expr);
    }

    private boolean bindColumnToBranch(String columnName, FactBranchPlan branch, Ontology ontology,
            Map<String, List<String>> paths) {
        String normCol = normalize(columnName);
        for (String modelName : branch.getReachableModels()) {
            ModelResp model = ontology.getModelMap().get(modelName);
            if (model == null) {
                continue;
            }
            DimSchemaResp matchedDim = findDimensionInModel(modelName, normCol, ontology);
            if (matchedDim != null) {
                addModelPath(branch, modelName, paths);
                DimSchemaResp copy = copyDimWithFields(matchedDim);
                branch.getRequiredDimensions()
                        .computeIfAbsent(modelName, k -> new LinkedHashSet<>())
                        .add(copy);
                return true;
            }
            if (modelHasRawFieldOrIdentifier(model, normCol)) {
                addModelPath(branch, modelName, paths);
                DimSchemaResp syntheticDim = new DimSchemaResp();
                syntheticDim.setBizName(columnName);
                syntheticDim.setName(columnName);
                syntheticDim.setExpr(columnName);
                syntheticDim.getFields().add(normCol);
                branch.getRequiredDimensions()
                        .computeIfAbsent(modelName, k -> new LinkedHashSet<>())
                        .add(syntheticDim);
                return true;
            }
        }
        return false;
    }

    private void addModelPath(FactBranchPlan branch, String targetModel,
            Map<String, List<String>> paths) {
        if (paths != null && paths.containsKey(targetModel)) {
            branch.getRequiredModels().addAll(paths.get(targetModel));
        } else {
            branch.getRequiredModels().add(targetModel);
        }
    }

    private DimSchemaResp findDimensionInModel(String modelName, String normCol, Ontology ontology) {
        List<DimSchemaResp> dims = ontology.getDimensionMap().get(modelName);
        if (CollectionUtils.isEmpty(dims)) {
            return null;
        }
        for (DimSchemaResp dim : dims) {
            if (normCol.equals(normalize(dim.getBizName()))
                    || normCol.equals(normalize(dim.getName()))
                    || normCol.equals(normalize(dim.getExpr()))) {
                return dim;
            }
        }
        return null;
    }

    private boolean modelHasRawFieldOrIdentifier(ModelResp model, String normCol) {
        if (model.getIdentifiers() != null) {
            for (Identify id : model.getIdentifiers()) {
                if (normCol.equals(normalize(id.getFieldName()))
                        || normCol.equals(normalize(id.getBizName()))
                        || normCol.equals(normalize(id.getName()))) {
                    return true;
                }
            }
        }
        if (model.getModelDetail() != null && model.getModelDetail().getDimensions() != null) {
            for (Dimension dim : model.getModelDetail().getDimensions()) {
                if (normCol.equals(normalize(dim.getBizName()))
                        || normCol.equals(normalize(dim.getExpr()))
                        || normCol.equals(normalize(dim.getName()))) {
                    return true;
                }
            }
        }
        return model.getFieldList().stream().anyMatch(f -> normCol.equals(normalize(f)));
    }

    private DimSchemaResp copyDimWithFields(DimSchemaResp source) {
        DimSchemaResp copy = new DimSchemaResp();
        copy.setId(source.getId());
        copy.setModelId(source.getModelId());
        copy.setName(source.getName());
        copy.setBizName(source.getBizName());
        copy.setExpr(source.getExpr());
        copy.setType(source.getType());
        if (CollectionUtils.isNotEmpty(source.getFields())) {
            copy.getFields().addAll(source.getFields());
        } else if (StringUtils.isNotBlank(source.getExpr())) {
            copy.getFields().addAll(SqlSelectHelper.getFieldsFromExpr(source.getExpr()));
        } else if (StringUtils.isNotBlank(source.getBizName())) {
            copy.getFields().add(source.getBizName());
        }
        return copy;
    }

    private boolean hasFanOutAmongMetricModels(List<String> metricModelNames, Ontology ontology) {
        // Check if every pair of metric models can be connected via strict 1:1 edges only.
        // If not, joining them directly risks fan-out (Chasm Trap or Fan Trap).
        Map<String, Set<String>> oneToOneAdj = new HashMap<>();
        for (JoinRelation rel : ontology.getJoinRelations()) {
            if (isStrictOneToOne(rel, ontology)) {
                oneToOneAdj.computeIfAbsent(rel.getLeft(), k -> new HashSet<>()).add(rel.getRight());
                oneToOneAdj.computeIfAbsent(rel.getRight(), k -> new HashSet<>()).add(rel.getLeft());
            }
        }
        String first = metricModelNames.get(0);
        Set<String> visited = new HashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        visited.add(first);
        queue.add(first);
        while (!queue.isEmpty()) {
            String curr = queue.poll();
            for (String next : oneToOneAdj.getOrDefault(curr, Collections.emptySet())) {
                if (visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return !visited.containsAll(metricModelNames);
    }

    private LinkedHashSet<String> computeSafeReachableModels(String startModel, Ontology ontology,
            Map<String, List<String>> paths) {
        LinkedHashSet<String> visited = new LinkedHashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        visited.add(startModel);
        paths.put(startModel, Collections.singletonList(startModel));
        queue.add(startModel);

        while (!queue.isEmpty()) {
            String curr = queue.poll();
            for (JoinRelation rel : ontology.getJoinRelations()) {
                String next = null;
                boolean safe = false;
                if (curr.equalsIgnoreCase(rel.getLeft())) {
                    next = rel.getRight();
                    safe = canTraverseWithoutFanOut(rel, true, ontology);
                } else if (curr.equalsIgnoreCase(rel.getRight())) {
                    next = rel.getLeft();
                    safe = canTraverseWithoutFanOut(rel, false, ontology);
                }
                if (next != null && safe && !visited.contains(next)
                        && ontology.getModelMap().containsKey(next)) {
                    visited.add(next);
                    List<String> path = new ArrayList<>(paths.get(curr));
                    path.add(next);
                    paths.put(next, path);
                    queue.add(next);
                }
            }
        }
        return visited;
    }

    private boolean isStrictOneToOne(JoinRelation rel, Ontology ontology) {
        if (rel == null || CollectionUtils.isEmpty(rel.getJoinCondition())) {
            return false;
        }
        ModelResp leftModel = ontology.getModelMap().get(rel.getLeft());
        ModelResp rightModel = ontology.getModelMap().get(rel.getRight());
        if (leftModel == null || rightModel == null) {
            return false;
        }
        for (Triple<String, String, String> cond : rel.getJoinCondition()) {
            if (!"=".equals(StringUtils.trim(cond.getMiddle()))) {
                return false;
            }
            IdentifyType leftType = resolveIdentifyType(leftModel, cond.getLeft());
            IdentifyType rightType = resolveIdentifyType(rightModel, cond.getRight());
            if (leftType != IdentifyType.primary || rightType != IdentifyType.primary) {
                return false;
            }
        }
        return true;
    }

    private boolean canTraverseWithoutFanOut(JoinRelation rel, boolean leftToRight,
            Ontology ontology) {
        if (rel == null || CollectionUtils.isEmpty(rel.getJoinCondition())) {
            return false;
        }
        String targetModelName = leftToRight ? rel.getRight() : rel.getLeft();
        ModelResp targetModel = ontology.getModelMap().get(targetModelName);
        if (targetModel == null) {
            return false;
        }
        for (Triple<String, String, String> cond : rel.getJoinCondition()) {
            if (!"=".equals(StringUtils.trim(cond.getMiddle()))) {
                return false;
            }
            String targetCol = leftToRight ? cond.getRight() : cond.getLeft();
            if (resolveIdentifyType(targetModel, targetCol) == IdentifyType.primary) {
                return true;
            }
        }
        return false;
    }

    private IdentifyType resolveIdentifyType(ModelResp model, String fieldName) {
        if (model == null || model.getIdentifiers() == null || StringUtils.isBlank(fieldName)) {
            return null;
        }
        String norm = normalize(fieldName);
        for (Identify id : model.getIdentifiers()) {
            if (norm.equals(normalize(id.getFieldName()))
                    || norm.equals(normalize(id.getBizName()))
                    || norm.equals(normalize(id.getName()))) {
                try {
                    return IdentifyType.valueOf(id.getType());
                } catch (Exception ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private boolean isMetricRatioQuery(QueryStatement queryStatement) {
        if (queryStatement.getSqlQuery() != null
                && "v_metric_tb_tmp".equalsIgnoreCase(queryStatement.getSqlQuery().getTable())) {
            return true;
        }
        StructQuery structQuery = queryStatement.getStructQuery();
        if (structQuery == null || CollectionUtils.isEmpty(structQuery.getAggregators())) {
            return false;
        }
        return structQuery.getAggregators().stream().anyMatch(
                agg -> agg.getFunc() == AggOperatorEnum.RATIO_OVER
                        || agg.getFunc() == AggOperatorEnum.RATIO_ROLL);
    }

    private PreparedSelect preparePlainSelect(String sql, String datasetTable, boolean supportWith) {
        try {
            Statement stmt = CCJSqlParserUtil.parse(sql);
            if (!(stmt instanceof Select)) {
                return null;
            }
            Select select = (Select) stmt;
            List<WithItem> withItems = select.getWithItemsList();
            if (CollectionUtils.isEmpty(withItems)) {
                if (select instanceof PlainSelect && isSimpleSingleTableSelect((PlainSelect) select)) {
                    return new PreparedSelect((PlainSelect) select, null, null);
                }
                return null;
            }

            // Single-CTE handling:
            // 1) Pass-through CTE (e.g., WITH base_data AS (SELECT c1, c2 FROM t_1 WHERE ...) SELECT AGG(...) FROM base_data)
            //    -> flatten into an equivalent single-layer PlainSelect.
            // 2) Aggregated CTE (e.g., WITH dept_stats AS (SELECT dept, AGG(...) FROM t_1 WHERE ... GROUP BY dept) SELECT ... FROM dept_stats ...)
            //    -> rewrite dept_stats in-place and preserve the outer query.
            if (withItems.size() != 1) {
                return null;
            }
            WithItem withItem = withItems.get(0);
            if (withItem == null || withItem.getAlias() == null
                    || StringUtils.isBlank(withItem.getAlias().getName())) {
                return null;
            }
            PlainSelect ctePs = extractPlainSelect(withItem.getSelect());
            if (ctePs == null) {
                return null;
            }
            String cteName = withItem.getAlias().getName();
            if (!isSimpleSingleTableSelect(ctePs)) {
                return null;
            }
            String cteFromTable = ((Table) ctePs.getFromItem()).getName();
            if (StringUtils.isNotBlank(datasetTable)
                    && !normalize(cteFromTable).equals(normalize(datasetTable))) {
                return null;
            }

            if (select instanceof PlainSelect) {
                PlainSelect outerPs = (PlainSelect) select;
                PlainSelect flattened = tryFlattenPassThroughCte(cteName, ctePs, outerPs);
                if (flattened != null) {
                    return new PreparedSelect(flattened, null, null);
                }
            }

            // Aggregated CTE in-place rewrite requires WITH support and outer query must not
            // also directly scan datasetTable (all dataset access is inside this single CTE).
            if (!supportWith) {
                return null;
            }
            select.setWithItemsList(null);
            String outerSql = select.toString();
            if (StringUtils.isNotBlank(datasetTable)
                    && referencesTableName(select, datasetTable)) {
                return null;
            }
            return new PreparedSelect(ctePs, cteName, outerSql);
        } catch (Exception e) {
            log.debug("MultiFactQueryPlanner failed to parse SQL: {}", e.getMessage());
            return null;
        }
    }

    private PlainSelect extractPlainSelect(Select select) {
        if (select instanceof PlainSelect) {
            return (PlainSelect) select;
        }
        if (select instanceof ParenthesedSelect) {
            Select inner = ((ParenthesedSelect) select).getSelect();
            if (inner instanceof PlainSelect) {
                return (PlainSelect) inner;
            }
        }
        return null;
    }

    private boolean isSimpleSingleTableSelect(PlainSelect ps) {
        if (ps == null
                || CollectionUtils.isNotEmpty(ps.getWithItemsList())
                || CollectionUtils.isNotEmpty(ps.getJoins())
                || ps.getDistinct() != null) {
            return false;
        }
        return ps.getFromItem() instanceof Table;
    }

    private PlainSelect tryFlattenPassThroughCte(String cteName, PlainSelect ctePs,
            PlainSelect outerPs) {
        if (CollectionUtils.isNotEmpty(outerPs.getJoins())
                || outerPs.getDistinct() != null
                || !(outerPs.getFromItem() instanceof Table)) {
            return null;
        }
        String outerFrom = ((Table) outerPs.getFromItem()).getName();
        if (!normalize(outerFrom).equals(normalize(cteName))) {
            return null;
        }
        if (ctePs.getGroupBy() != null
                || ctePs.getHaving() != null
                || ctePs.getLimit() != null
                || ctePs.getOffset() != null
                || CollectionUtils.isNotEmpty(ctePs.getOrderByElements())
                || CollectionUtils.isEmpty(ctePs.getSelectItems())) {
            return null;
        }
        if (containsSubqueryOrWindow(ctePs.getWhere())) {
            return null;
        }

        boolean passAll = false;
        Map<String, String> aliasToSourceCol = new HashMap<>();
        for (SelectItem<?> item : ctePs.getSelectItems()) {
            Expression expr = item.getExpression();
            if (expr instanceof AllColumns) {
                passAll = true;
                continue;
            }
            if (!(expr instanceof Column)) {
                return null;
            }
            String sourceCol = ((Column) expr).getColumnName();
            String exposedName = item.getAlias() != null && StringUtils.isNotBlank(item.getAlias().getName())
                    ? item.getAlias().getName()
                    : sourceCol;
            aliasToSourceCol.put(normalize(exposedName), sourceCol);
        }

        // Rewrite any renamed CTE columns inside outerPs back to their underlying source column
        if (!aliasToSourceCol.isEmpty()) {
            Map<String, String> renames = new HashMap<>();
            for (Map.Entry<String, String> e : aliasToSourceCol.entrySet()) {
                if (!e.getKey().equals(normalize(e.getValue()))) {
                    renames.put(e.getKey(), e.getValue());
                }
            }
            if (!renames.isEmpty()) {
                if (!passAll) {
                    rewriteColumnsInPlainSelect(outerPs, renames);
                } else {
                    return null;
                }
            }
        }

        outerPs.setWithItemsList(null);
        outerPs.setFromItem(ctePs.getFromItem());
        if (ctePs.getWhere() != null && outerPs.getWhere() != null) {
            outerPs.setWhere(new AndExpression(
                    new Parenthesis(ctePs.getWhere()),
                    new Parenthesis(outerPs.getWhere())));
        } else if (ctePs.getWhere() != null) {
            outerPs.setWhere(ctePs.getWhere());
        }
        return outerPs;
    }

    private void rewriteColumnsInPlainSelect(PlainSelect ps, Map<String, String> renames) {
        ExpressionVisitorAdapter visitor = new ExpressionVisitorAdapter() {
            @Override
            public void visit(Column column) {
                if (column != null && StringUtils.isNotBlank(column.getColumnName())) {
                    String replacement = renames.get(normalize(column.getColumnName()));
                    if (replacement != null) {
                        column.setColumnName(replacement);
                    }
                }
            }
        };
        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                if (item.getExpression() != null) {
                    item.getExpression().accept(visitor);
                }
            }
        }
        if (ps.getWhere() != null) {
            ps.getWhere().accept(visitor);
        }
        if (ps.getGroupBy() != null && ps.getGroupBy().getGroupByExpressionList() != null) {
            for (Object obj : ps.getGroupBy().getGroupByExpressionList()) {
                if (obj instanceof Expression) {
                    ((Expression) obj).accept(visitor);
                }
            }
        }
        if (ps.getHaving() != null) {
            ps.getHaving().accept(visitor);
        }
        if (ps.getOrderByElements() != null) {
            for (OrderByElement ob : ps.getOrderByElements()) {
                if (ob.getExpression() != null) {
                    ob.getExpression().accept(visitor);
                }
            }
        }
    }

    private boolean referencesTableName(Select select, String targetTable) {
        String normTarget = normalize(targetTable);
        List<PlainSelect> selects = SqlSelectHelper.getPlainSelect(select.toString());
        for (PlainSelect ps : selects) {
            if (ps.getFromItem() instanceof Table
                    && normalize(((Table) ps.getFromItem()).getName()).equals(normTarget)) {
                return true;
            }
            if (CollectionUtils.isNotEmpty(ps.getJoins())) {
                for (net.sf.jsqlparser.statement.select.Join j : ps.getJoins()) {
                    if (j.getRightItem() instanceof Table
                            && normalize(((Table) j.getRightItem()).getName()).equals(normTarget)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static final class PreparedSelect {
        private final PlainSelect plainSelect;
        private final String wrappedCteName;
        private final String wrappedOuterSql;

        private PreparedSelect(PlainSelect plainSelect, String wrappedCteName,
                String wrappedOuterSql) {
            this.plainSelect = plainSelect;
            this.wrappedCteName = wrappedCteName;
            this.wrappedOuterSql = wrappedOuterSql;
        }
    }

    private Set<String> collectReferencedMetricModels(Expression expr,
            Map<String, String> metricColumnToModel) {
        Set<String> cols = new LinkedHashSet<>();
        collectColumnNames(expr, cols);
        Set<String> models = new LinkedHashSet<>();
        for (String col : cols) {
            String owner = metricColumnToModel.get(normalize(col));
            if (owner != null) {
                models.add(owner);
            }
        }
        return models;
    }

    private String inferSingleMetricAlias(Expression expr,
            Map<String, String> metricColumnToModel, Set<String> usedAliases) {
        Set<String> cols = new LinkedHashSet<>();
        collectColumnNames(expr, cols);
        Set<String> metricCols = new LinkedHashSet<>();
        for (String col : cols) {
            if (metricColumnToModel.containsKey(normalize(col))) {
                metricCols.add(col);
            }
        }
        if (metricCols.size() == 1) {
            String candidate = metricCols.iterator().next();
            if (!usedAliases.contains(normalize(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    private void collectColumnNames(Expression expr, Set<String> columns) {
        if (expr == null) {
            return;
        }
        expr.accept(new ExpressionVisitorAdapter() {
            @Override
            public void visit(Column column) {
                if (column != null && StringUtils.isNotBlank(column.getColumnName())) {
                    columns.add(normalizeRaw(column.getColumnName()));
                }
            }
        });
    }

    private boolean containsSubqueryOrWindow(Expression expr) {
        if (expr == null) {
            return false;
        }
        boolean[] found = new boolean[] {false};
        expr.accept(new ExpressionVisitorAdapter() {
            @Override
            public void visit(AnalyticExpression analyticExpression) {
                found[0] = true;
            }

            @Override
            public void visit(ParenthesedSelect parenthesedSelect) {
                found[0] = true;
            }
        });
        return found[0];
    }

    private boolean containsAggregateOrSubqueryOrWindow(Expression expr) {
        if (expr == null) {
            return false;
        }
        boolean[] found = new boolean[] {false};
        expr.accept(new ExpressionVisitorAdapter() {
            @Override
            public void visit(AnalyticExpression analyticExpression) {
                found[0] = true;
            }

            @Override
            public void visit(ParenthesedSelect parenthesedSelect) {
                found[0] = true;
            }

            @Override
            public void visit(Function function) {
                if (isAggregateFunction(function)) {
                    found[0] = true;
                } else {
                    super.visit(function);
                }
            }
        });
        return found[0];
    }

    private boolean isAggregateFunction(Expression expr) {
        if (!(expr instanceof Function)) {
            return false;
        }
        String name = ((Function) expr).getName();
        return StringUtils.isNotBlank(name)
                && AGG_FUNCTIONS.contains(name.toLowerCase(Locale.ROOT));
    }

    static String normalize(String identifier) {
        return normalizeRaw(identifier).toLowerCase(Locale.ROOT);
    }

    static String normalizeRaw(String identifier) {
        if (identifier == null) {
            return "";
        }
        String trimmed = identifier.trim();
        if (trimmed.length() >= 2
                && ((trimmed.startsWith("`") && trimmed.endsWith("`"))
                || (trimmed.startsWith("\"") && trimmed.endsWith("\"")))) {
            return trimmed.substring(1, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private static String normalizeExprKey(Expression expr) {
        return StringUtils.normalizeSpace(expr.toString())
                .replace("`", "")
                .toLowerCase(Locale.ROOT);
    }

    private static MultiFactPlan notApplicable(String reason) {
        return MultiFactPlan.builder()
                .status(DecisionStatus.NOT_APPLICABLE)
                .reason(reason)
                .build();
    }

    private static MultiFactPlan skipped(String reason) {
        return MultiFactPlan.builder()
                .status(DecisionStatus.SKIPPED_UNSAFE)
                .reason(reason)
                .build();
    }

    private static final class RewriteOutcome {
        private final DecisionStatus status;
        private final String sql;
        private final String reason;

        private RewriteOutcome(DecisionStatus status, String sql, String reason) {
            this.status = status;
            this.sql = sql;
            this.reason = reason;
        }

        private static RewriteOutcome ok(String sql) {
            return new RewriteOutcome(DecisionStatus.SPLITTABLE, sql, null);
        }

        private static RewriteOutcome skipped(String reason) {
            return new RewriteOutcome(DecisionStatus.SKIPPED_UNSAFE, null, reason);
        }

        private static RewriteOutcome unsplittable(String reason) {
            return new RewriteOutcome(DecisionStatus.UNSPLITTABLE_CROSS_FACT_AGG, null, reason);
        }
    }
}
