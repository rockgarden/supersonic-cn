package com.tencent.supersonic.headless.core.translator.parser.calcite;

import com.tencent.supersonic.common.jsqlparser.SqlReplaceHelper;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.headless.api.pojo.response.DimSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.core.pojo.Ontology;
import com.tencent.supersonic.headless.core.pojo.OntologyQuery;
import com.tencent.supersonic.headless.core.pojo.QueryStatement;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactQueryPlanner.DecisionStatus;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactQueryPlanner.FactBranchPlan;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactQueryPlanner.FactMetricItem;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactQueryPlanner.GroupByItem;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactQueryPlanner.MultiFactPlan;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Rewrites eligible fan-out multi-fact queries into Split-Aggregate-Join SQL so each fact model
 * aggregates independently with its own pushed-down WHERE filters before stitching on shared
 * grouping dimensions.
 */
@Slf4j
public class MultiFactSqlRewriter {

    public static final String MULTI_FACT_CTE_MARKER = "s2_fact_1";

    @Data
    @Builder
    public static class RewriteResult {
        private DecisionStatus status;
        private String sql;
        private String reason;
        private List<String> factModels;
    }

    private final MultiFactQueryPlanner planner;

    public MultiFactSqlRewriter() {
        this(new MultiFactQueryPlanner());
    }

    public MultiFactSqlRewriter(MultiFactQueryPlanner planner) {
        this.planner = planner;
    }

    public RewriteResult tryRewrite(QueryStatement queryStatement, SqlBuilder sqlBuilder)
            throws Exception {
        MultiFactPlan plan = planner.plan(queryStatement);
        if (plan.getStatus() == DecisionStatus.NOT_APPLICABLE) {
            return RewriteResult.builder()
                    .status(DecisionStatus.NOT_APPLICABLE)
                    .reason(plan.getReason())
                    .build();
        }
        if (plan.getStatus() == DecisionStatus.UNSPLITTABLE_CROSS_FACT_AGG) {
            return RewriteResult.builder()
                    .status(DecisionStatus.UNSPLITTABLE_CROSS_FACT_AGG)
                    .reason(plan.getReason())
                    .build();
        }
        if (plan.getStatus() != DecisionStatus.SPLITTABLE) {
            log.info("MultiFactSqlRewriter skipped split: {}", plan.getReason());
            return RewriteResult.builder()
                    .status(DecisionStatus.SKIPPED_UNSAFE)
                    .reason(plan.getReason())
                    .build();
        }

        // If engine doesn't support WITH CTE and query has GROUP BY (needs dim_spine), skip safely
        boolean hasGroupBy = CollectionUtils.isNotEmpty(plan.getGroupByItems());
        if (!plan.isSupportWith() && hasGroupBy) {
            return RewriteResult.builder()
                    .status(DecisionStatus.SKIPPED_UNSAFE)
                    .reason("engine does not support WITH CTE for grouped multi-fact stitch")
                    .build();
        }

        Map<String, String> allMetricExprMap = queryStatement.getSqlQuery().getMetricExprMap();
        List<String> cteDefinitions = new ArrayList<>();
        List<String> inlineFactSubqueries = new ArrayList<>();
        List<String> factModels = new ArrayList<>();

        for (FactBranchPlan branch : plan.getBranches()) {
            factModels.add(branch.getFactModelName());
            QueryStatement branchStatement = buildBranchStatement(queryStatement, branch);
            String baseSql = sqlBuilder.buildOntologySql(branchStatement);

            String factTableRef = plan.isSupportWith()
                    ? branch.getBaseCteName()
                    : "(" + baseSql + ") " + branch.getBaseCteName();
            String branchAggSql = buildBranchAggregateSql(
                    branch, plan.getGroupByItems(), plan.getWhereSql(),
                    branch.getBaseCteName(), allMetricExprMap);
            if (!plan.isSupportWith()) {
                branchAggSql = branchAggSql.replaceFirst(
                        "(?i)\\bFROM\\s+" + branch.getBaseCteName() + "\\b",
                        "FROM " + java.util.regex.Matcher.quoteReplacement(factTableRef));
                inlineFactSubqueries.add("(" + branchAggSql + ") " + branch.getFactCteName());
            } else {
                cteDefinitions.add(branch.getBaseCteName() + " AS (" + baseSql + ")");
                cteDefinitions.add(branch.getFactCteName() + " AS (" + branchAggSql + ")");
            }
        }

        String finalSql;
        if (plan.isSupportWith()) {
            if (hasGroupBy) {
                cteDefinitions.add("s2_dim_spine AS (" + buildDimSpineSql(plan) + ")");
            }
            if (StringUtils.isNotBlank(plan.getWrappedCteName())
                    && StringUtils.isNotBlank(plan.getWrappedOuterSql())) {
                cteDefinitions.add(plan.getWrappedCteName() + " AS ("
                        + buildOuterSelectSql(plan, null) + ")");
                finalSql = "WITH " + String.join(",\n", cteDefinitions) + "\n"
                        + plan.getWrappedOuterSql();
            } else {
                finalSql = "WITH " + String.join(",\n", cteDefinitions) + "\n"
                        + buildOuterSelectSql(plan, null);
            }
        } else {
            finalSql = buildOuterSelectSql(plan, inlineFactSubqueries);
        }

        PipelineTrace.span("TRANSLATING", "MultiFactSplitRewrite", "SQL", () -> {
            PipelineTrace.attr("factModels", factModels);
            PipelineTrace.attr("branchCount", factModels.size());
            PipelineTrace.attr("hasGroupBy", hasGroupBy);
            PipelineTrace.summary("多事实表分治聚合完成 (" + factModels.size() + " 路事实表)");
            PipelineTrace.sql("多事实表分治 SQL", finalSql);
        });

        log.info("MultiFactSqlRewriter rewrote query across {} fact models: {}",
                factModels.size(), factModels);
        return RewriteResult.builder()
                .status(DecisionStatus.SPLITTABLE)
                .sql(finalSql)
                .reason(plan.getReason())
                .factModels(factModels)
                .build();
    }

    private QueryStatement buildBranchStatement(QueryStatement parent, FactBranchPlan branch) {
        Ontology ontology = parent.getOntology();
        OntologyQuery branchOntologyQuery = new OntologyQuery();
        branchOntologyQuery.setAggOption(parent.getOntologyQuery().getAggOption());
        branchOntologyQuery.setNativeQuery(parent.getOntologyQuery().isNativeQuery());
        branchOntologyQuery.setLimit(0L);

        for (String modelName : branch.getRequiredModels()) {
            ModelResp model = ontology.getModelMap().get(modelName);
            if (model != null) {
                branchOntologyQuery.getModelMap().put(modelName, model);
            }
        }
        branchOntologyQuery.getMetricMap().put(branch.getFactModelName(), branch.getMetrics());
        for (Map.Entry<String, Set<DimSchemaResp>> entry : branch.getRequiredDimensions().entrySet()) {
            branchOntologyQuery.getDimensionMap().put(entry.getKey(), entry.getValue());
        }

        QueryStatement branchStmt = new QueryStatement();
        branchStmt.setDataSetId(parent.getDataSetId());
        branchStmt.setDataSetName(parent.getDataSetName());
        branchStmt.setOntology(ontology);
        branchStmt.setSemanticSchema(parent.getSemanticSchema());
        branchStmt.setMinMaxTime(parent.getMinMaxTime());
        branchStmt.setEnableOptimize(parent.getEnableOptimize());
        branchStmt.setOntologyQuery(branchOntologyQuery);
        return branchStmt;
    }

    private String buildBranchAggregateSql(
            FactBranchPlan branch,
            List<GroupByItem> groupByItems,
            String whereSql,
            String baseTableName,
            Map<String, String> allMetricExprMap) {

        List<String> selectCols = new ArrayList<>();
        List<String> groupCols = new ArrayList<>();
        if (CollectionUtils.isNotEmpty(groupByItems)) {
            for (GroupByItem g : groupByItems) {
                selectCols.add(g.getExprSql() + " AS " + g.getAlias());
                groupCols.add(g.getExprSql());
            }
        }
        for (FactMetricItem m : branch.getMetricItems()) {
            selectCols.add(m.getExprSql() + " AS " + m.getAlias());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("SELECT ").append(String.join(", ", selectCols));
        sb.append(" FROM ").append(baseTableName);
        if (StringUtils.isNotBlank(whereSql)) {
            sb.append(" WHERE ").append(whereSql);
        }
        if (!groupCols.isEmpty()) {
            sb.append(" GROUP BY ").append(String.join(", ", groupCols));
        }

        String rawBranchSql = sb.toString();
        Map<String, String> branchMetricExprs = filterBranchMetricExprs(branch, allMetricExprMap);
        if (!branchMetricExprs.isEmpty()) {
            return SqlReplaceHelper.replaceSqlByExpression(
                    baseTableName, rawBranchSql, branchMetricExprs);
        }
        return rawBranchSql;
    }

    private Map<String, String> filterBranchMetricExprs(FactBranchPlan branch,
            Map<String, String> allMetricExprMap) {
        Map<String, String> result = new LinkedHashMap<>();
        if (allMetricExprMap == null || allMetricExprMap.isEmpty()
                || CollectionUtils.isEmpty(branch.getMetrics())) {
            return result;
        }
        Set<String> branchMetricKeys = branch.getMetrics().stream()
                .map(MetricSchemaResp::getBizName)
                .filter(StringUtils::isNotBlank)
                .map(MultiFactQueryPlanner::normalize)
                .collect(Collectors.toSet());
        for (Map.Entry<String, String> entry : allMetricExprMap.entrySet()) {
            if (branchMetricKeys.contains(MultiFactQueryPlanner.normalize(entry.getKey()))) {
                String cleanKey = MultiFactQueryPlanner.normalizeRaw(entry.getKey());
                result.put(cleanKey, entry.getValue());
                result.put("`" + cleanKey + "`", entry.getValue());
            }
        }
        return result;
    }

    private String buildDimSpineSql(MultiFactPlan plan) {
        String dimCols = plan.getGroupByItems().stream()
                .map(GroupByItem::getAlias)
                .collect(Collectors.joining(", "));
        return plan.getBranches().stream()
                .map(b -> "SELECT " + dimCols + " FROM " + b.getFactCteName())
                .collect(Collectors.joining(" UNION "));
    }

    private String buildOuterSelectSql(MultiFactPlan plan, List<String> inlineFactSubqueries) {
        StringBuilder sb = new StringBuilder();
        sb.append("SELECT ").append(String.join(", ", plan.getOuterSelectItems()));

        boolean hasGroupBy = CollectionUtils.isNotEmpty(plan.getGroupByItems());
        if (!hasGroupBy) {
            if (inlineFactSubqueries != null) {
                sb.append(" FROM ").append(String.join(" CROSS JOIN ", inlineFactSubqueries));
            } else {
                sb.append(" FROM ").append(plan.getBranches().stream()
                        .map(FactBranchPlan::getFactCteName)
                        .collect(Collectors.joining(" CROSS JOIN ")));
            }
        } else {
            sb.append(" FROM s2_dim_spine");
            for (FactBranchPlan branch : plan.getBranches()) {
                String joinCond = plan.getGroupByItems().stream()
                        .map(g -> String.format("(s2_dim_spine.%s = %s.%s OR (s2_dim_spine.%s IS NULL AND %s.%s IS NULL))",
                                g.getAlias(), branch.getFactCteName(), g.getAlias(),
                                g.getAlias(), branch.getFactCteName(), g.getAlias()))
                        .collect(Collectors.joining(" AND "));
                sb.append(" LEFT JOIN ").append(branch.getFactCteName())
                        .append(" ON ").append(joinCond);
            }
        }

        if (StringUtils.isNotBlank(plan.getOuterHavingSql())) {
            sb.append(" WHERE ").append(plan.getOuterHavingSql());
        }
        if (CollectionUtils.isNotEmpty(plan.getOuterOrderByItems())) {
            sb.append(" ORDER BY ").append(String.join(", ", plan.getOuterOrderByItems()));
        }
        if (StringUtils.isNotBlank(plan.getOuterLimitSql())) {
            sb.append(" ").append(plan.getOuterLimitSql());
        }
        return sb.toString();
    }
}
