package com.tencent.supersonic.headless.core.translator.parser;

import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.core.pojo.Ontology;
import com.tencent.supersonic.headless.core.pojo.QueryStatement;
import com.tencent.supersonic.headless.core.translator.TranslatorConfig;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactQueryPlanner;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactSqlRewriter;
import com.tencent.supersonic.headless.core.translator.parser.calcite.S2CalciteSchema;
import com.tencent.supersonic.headless.core.translator.parser.calcite.SqlBuilder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * This parser generates inner sql statement for the ontology query, which would be selected by the
 * parsed sql query.
 */
@Component("OntologyQueryParser")
@Slf4j
public class OntologyQueryParser implements QueryParser {

    private final MultiFactSqlRewriter multiFactSqlRewriter = new MultiFactSqlRewriter();

    @Override
    public boolean accept(QueryStatement queryStatement) {
        return Objects.nonNull(queryStatement.getOntologyQuery());
    }

    @Override
    public void parse(QueryStatement queryStatement) throws Exception {
        Ontology ontology = queryStatement.getOntology();
        log.info("666666-------ontology: {}", ontology);
        S2CalciteSchema semanticSchema = S2CalciteSchema.builder()
                .schemaKey("DATASET_" + queryStatement.getDataSetId()).ontology(ontology)
                .runtimeOptions(RuntimeOptions.builder().minMaxTime(queryStatement.getMinMaxTime())
                        .enableOptimize(queryStatement.getEnableOptimize()).build())
                .build();
        log.info("777777-------semanticSchema: {}", semanticSchema);
        SqlBuilder sqlBuilder = new SqlBuilder(semanticSchema);

        if (isMultiFactSplitEnabled()) {
            MultiFactSqlRewriter.RewriteResult rewriteResult =
                    multiFactSqlRewriter.tryRewrite(queryStatement, sqlBuilder);
            if (rewriteResult.getStatus()
                    == MultiFactQueryPlanner.DecisionStatus.UNSPLITTABLE_CROSS_FACT_AGG) {
                queryStatement.setErrMsg(
                        "多事实表查询包含不可拆分的跨表行级聚合表达式，无法避免多对多膨胀: "
                                + rewriteResult.getReason());
                queryStatement.setStatus(QueryState.INVALID);
                return;
            }
            if (rewriteResult.getStatus() == MultiFactQueryPlanner.DecisionStatus.SPLITTABLE
                    && StringUtils.isNotBlank(rewriteResult.getSql())) {
                queryStatement.getOntologyQuery().setSql(rewriteResult.getSql());
                if (queryStatement.getSqlQuery() != null) {
                    queryStatement.getSqlQuery().setSimplifiedSql(rewriteResult.getSql());
                }
                return;
            }
        }

        String sql = sqlBuilder.buildOntologySql(queryStatement);
        queryStatement.getOntologyQuery().setSql(sql);
    }

    private boolean isMultiFactSplitEnabled() {
        try {
            TranslatorConfig config = ContextUtils.getBean(TranslatorConfig.class);
            if (config != null) {
                String value = config.getParameterValue(TranslatorConfig.MULTI_FACT_SPLIT_ENABLE);
                if (StringUtils.isNotBlank(value)) {
                    return Boolean.parseBoolean(value.trim());
                }
            }
        } catch (Exception e) {
            log.debug("TranslatorConfig unavailable when checking {}, default true",
                    TranslatorConfig.MULTI_FACT_SPLIT_ENABLE.getName());
        }
        return true;
    }

}
