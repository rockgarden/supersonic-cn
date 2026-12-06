package com.tencent.supersonic.headless.core.translator.parser.calcite;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.tencent.supersonic.common.pojo.Aggregator;
import com.tencent.supersonic.common.pojo.enums.AggOperatorEnum;
import com.tencent.supersonic.common.pojo.enums.EngineType;
import com.tencent.supersonic.headless.api.pojo.Dimension;
import com.tencent.supersonic.headless.api.pojo.Field;
import com.tencent.supersonic.headless.api.pojo.Identify;
import com.tencent.supersonic.headless.api.pojo.Measure;
import com.tencent.supersonic.headless.api.pojo.ModelDetail;
import com.tencent.supersonic.headless.api.pojo.enums.DimensionType;
import com.tencent.supersonic.headless.api.pojo.enums.IdentifyType;
import com.tencent.supersonic.headless.api.pojo.response.DatabaseResp;
import com.tencent.supersonic.headless.api.pojo.response.DimSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.MetricSchemaResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.core.pojo.JoinRelation;
import com.tencent.supersonic.headless.core.pojo.Ontology;
import com.tencent.supersonic.headless.core.pojo.OntologyQuery;
import com.tencent.supersonic.headless.core.pojo.QueryStatement;
import com.tencent.supersonic.headless.core.pojo.SqlQuery;
import com.tencent.supersonic.headless.core.pojo.StructQuery;
import com.tencent.supersonic.headless.core.translator.parser.RuntimeOptions;
import com.tencent.supersonic.headless.core.translator.parser.calcite.MultiFactQueryPlanner.DecisionStatus;
import org.apache.commons.lang3.tuple.Triple;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiFactSqlRewriterTest {

    private final MultiFactSqlRewriter rewriter = new MultiFactSqlRewriter();

    @Test
    void testSingleFactModel_notApplicable() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = new OntologyQuery();
        oq.getModelMap().put("s2_pv_uv_statis", ontology.getModelMap().get("s2_pv_uv_statis"));
        oq.getModelMap().put("user_department", ontology.getModelMap().get("user_department"));
        oq.getMetricMap().put("s2_pv_uv_statis",
                Sets.newHashSet(findMetric(ontology, "s2_pv_uv_statis", "pv_avg")));
        oq.getDimensionMap().put("user_department",
                Sets.newHashSet(findDim(ontology, "user_department", "department")));

        QueryStatement stmt = buildStatement(ontology, oq,
                "SELECT department, AVG(pv_avg) AS `人均访问次数` FROM t_1 GROUP BY department",
                Collections.singletonMap("pv_avg", "count(1) / count(DISTINCT user_name)"));

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.NOT_APPLICABLE, res.getStatus());
    }

    @Test
    void testDualFactWithoutGroupBy_q4ExactReproAndH2Verification() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("pv_avg", "count(1) / count(DISTINCT user_name)");
        metricExprs.put("stay_hours", "SUM (stay_hours)");

        String preSql = "SELECT AVG(pv_avg) AS `人均访问次数`, SUM(stay_hours) AS `总停留时长` "
                + "FROM t_1 WHERE department = 'sales' "
                + "AND imp_date >= '2026-11-22' AND imp_date <= '2026-12-06'";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SPLITTABLE, res.getStatus());
        assertNotNull(res.getSql());
        assertTrue(res.getSql().contains("s2_fact_1"));
        assertTrue(res.getSql().contains("s2_fact_2"));
        assertTrue(res.getSql().contains("CROSS JOIN"));
        assertTrue(res.getSql().contains("AS `人均访问次数`"));
        assertTrue(res.getSql().contains("AS `总停留时长`"));
        // Verify neither base CTE joins the two fact tables together
        assertFalse(res.getSql().contains("s2_dim_spine"));

        // Execute against real in-memory DuckDB to prove zero fan-out inflation!
        try (Connection conn = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = conn.createStatement()) {
            seedVisitsData(st);
            try (ResultSet rs = st.executeQuery(res.getSql().replace('`', '"'))) {
                assertTrue(rs.next());
                // sales has alice (3 visits in range) + tom (1 visit in range) => 4 / 2 = 2
                assertEquals(2.0, rs.getDouble("人均访问次数"), 0.001);
                // sales stay_hours in range: alice(1.5 + 2.5) + tom(3.0) = 7.0 (old date 100.0 excluded!)
                assertEquals(7.0, rs.getDouble("总停留时长"), 0.001);
                assertFalse(rs.next());
            }
        }
    }

    @Test
    void testDualFactWithGroupBy_dimSpineNullSafeAndH2Verification() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("pv_avg", "count(1) / count(DISTINCT user_name)");
        metricExprs.put("stay_hours", "SUM (stay_hours)");

        String preSql = "SELECT department AS `部门`, AVG(pv_avg) AS `人均访问次数`, "
                + "SUM(stay_hours) AS `总停留时长` FROM t_1 "
                + "WHERE imp_date >= '2026-11-22' AND imp_date <= '2026-12-06' "
                + "GROUP BY department ORDER BY `总停留时长` DESC LIMIT 10";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SPLITTABLE, res.getStatus());
        assertTrue(res.getSql().contains("s2_dim_spine"));
        assertTrue(res.getSql().contains("IS NULL AND"));
        assertTrue(res.getSql().contains("ORDER BY `总停留时长` DESC"));
        assertTrue(res.getSql().contains("LIMIT 10"));

        try (Connection conn = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = conn.createStatement()) {
            seedVisitsData(st);
            try (ResultSet rs = st.executeQuery(res.getSql().replace('`', '"'))) {
                assertTrue(rs.next());
                assertEquals("sales", rs.getString("部门"));
                assertEquals(2.0, rs.getDouble("人均访问次数"), 0.001);
                assertEquals(7.0, rs.getDouble("总停留时长"), 0.001);

                assertTrue(rs.next());
                assertEquals("HR", rs.getString("部门"));
                assertEquals(2.0, rs.getDouble("人均访问次数"), 0.001);
                assertEquals(4.0, rs.getDouble("总停留时长"), 0.001);
                assertFalse(rs.next());
            }
        }
    }

    @Test
    void testCrossFactArithmeticExpression_splitsAtomicAggregates() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);
        oq.getMetricMap().get("s2_pv_uv_statis").add(findMetric(ontology, "s2_pv_uv_statis", "pv"));

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("pv", "count(1)");
        metricExprs.put("stay_hours", "SUM (stay_hours)");

        String preSql = "SELECT SUM(pv) / SUM(stay_hours) AS `单位时长访问` FROM t_1 "
                + "WHERE department = 'sales' AND imp_date >= '2026-11-22' AND imp_date <= '2026-12-06'";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SPLITTABLE, res.getStatus());
        assertTrue(res.getSql().contains("s2_fact_1._m_1 / s2_fact_2._m_2 AS `单位时长访问`")
                || res.getSql().contains("s2_fact_2._m_1 / s2_fact_1._m_2 AS `单位时长访问`"));
    }

    @Test
    void testRlsOrWherePredicate_pushedToAllBranches() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("pv_avg", "count(1) / count(DISTINCT user_name)");
        metricExprs.put("stay_hours", "SUM (stay_hours)");

        String preSql = "SELECT AVG(pv_avg) AS `人均访问次数`, SUM(stay_hours) AS `总停留时长` "
                + "FROM t_1 WHERE ((department = 'sales') OR (department = 'HR')) "
                + "AND imp_date >= '2026-11-22'";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SPLITTABLE, res.getStatus());
        // Count occurrences of RLS predicate — must appear in BOTH s2_fact_1 and s2_fact_2
        int count = countOccurrences(res.getSql(), "department = 'sales'");
        assertEquals(2, count);
        assertEquals(2, countOccurrences(res.getSql(), "department = 'HR'"));
    }

    @Test
    void testUnaliasedMetricAggregate_preservesMetricBizNameAsOuterAlias() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("pv_avg", "count(1) / count(DISTINCT user_name)");
        metricExprs.put("stay_hours", "SUM (stay_hours)");

        String preSql = "SELECT department, AVG(pv_avg), SUM(stay_hours) FROM t_1 GROUP BY department";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SPLITTABLE, res.getStatus());
        assertTrue(res.getSql().contains("AS department"));
        assertTrue(res.getSql().contains("AS pv_avg"));
        assertTrue(res.getSql().contains("AS stay_hours"));
    }

    @Test
    void testPassThroughCte_q1LogExactRepro_flattensAndExecutesInDuckDb() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("pv_avg", "count(1) / count(DISTINCT user_name)");
        metricExprs.put("stay_hours", "SUM (stay_hours)");

        String preSql = "WITH base_data AS ("
                + "SELECT `pv_avg`, `stay_hours` FROM t_1 "
                + "WHERE `department` = 'sales' "
                + "AND `imp_date` >= '2026-11-23' AND `imp_date` < '2026-12-07'"
                + ") SELECT AVG(`pv_avg`) AS `人均访问次数`, SUM(`stay_hours`) AS `总停留时长` "
                + "FROM base_data";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SPLITTABLE, res.getStatus());
        assertTrue(res.getSql().contains("s2_fact_1"));
        assertTrue(res.getSql().contains("s2_fact_2"));
        assertTrue(res.getSql().contains("CROSS JOIN"));

        try (Connection conn = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = conn.createStatement()) {
            seedVisitsData(st);
            try (ResultSet rs = st.executeQuery(res.getSql().replace('`', '"'))) {
                assertTrue(rs.next());
                assertEquals(2.0, rs.getDouble("人均访问次数"), 0.001);
                assertEquals(7.0, rs.getDouble("总停留时长"), 0.001);
                assertFalse(rs.next());
            }
        }
    }

    @Test
    void testAggregatedCte_inPlaceSplitPreservesOuterTopNAndExecutesInDuckDb() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("pv_avg", "count(1) / count(DISTINCT user_name)");
        metricExprs.put("stay_hours", "SUM (stay_hours)");

        String preSql = "WITH dept_stats AS ("
                + "SELECT department AS `部门`, AVG(pv_avg) AS `人均访问次数`, SUM(stay_hours) AS `总停留时长` "
                + "FROM t_1 WHERE imp_date >= '2026-11-22' AND imp_date <= '2026-12-06' "
                + "GROUP BY department"
                + ") SELECT `部门`, `人均访问次数`, `总停留时长` FROM dept_stats "
                + "ORDER BY `总停留时长` DESC LIMIT 1";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SPLITTABLE, res.getStatus());
        assertTrue(res.getSql().contains("s2_dim_spine"));
        assertTrue(res.getSql().contains("dept_stats AS ("));

        try (Connection conn = DriverManager.getConnection("jdbc:duckdb:");
                Statement st = conn.createStatement()) {
            seedVisitsData(st);
            try (ResultSet rs = st.executeQuery(res.getSql().replace('`', '"'))) {
                assertTrue(rs.next());
                assertEquals("sales", rs.getString("部门"));
                assertEquals(2.0, rs.getDouble("人均访问次数"), 0.001);
                assertEquals(7.0, rs.getDouble("总停留时长"), 0.001);
                assertFalse(rs.next());
            }
        }
    }

    @Test
    void testPrivateColumnWhereOnParentChildChain_skipsSafely() throws Exception {
        Ontology ontology = buildCompanyOntology();
        OntologyQuery oq = new OntologyQuery();
        oq.getModelMap().put("company", ontology.getModelMap().get("company"));
        oq.getModelMap().put("brand", ontology.getModelMap().get("brand"));
        oq.getModelMap().put("brand_revenue", ontology.getModelMap().get("brand_revenue"));
        oq.getMetricMap().put("company",
                Sets.newHashSet(findMetric(ontology, "company", "employee_count")));
        oq.getMetricMap().put("brand_revenue",
                Sets.newHashSet(findMetric(ontology, "brand_revenue", "revenue")));

        Map<String, String> metricExprs = new LinkedHashMap<>();
        metricExprs.put("employee_count", "SUM (employee_count)");
        metricExprs.put("revenue", "SUM (revenue)");

        // year_time exists ONLY on brand_revenue, NOT on company -> must skip safely!
        String preSql = "SELECT company_name, SUM(employee_count) AS `员工数`, SUM(revenue) AS `营收` "
                + "FROM t_1 WHERE year_time = '2024' GROUP BY company_name";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, metricExprs);

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.SKIPPED_UNSAFE, res.getStatus());
        assertTrue(res.getReason().contains("year_time"));
    }

    @Test
    void testUnsplittableCrossFactRowLevelAggregate_rejectedExplicitly() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);
        oq.getMetricMap().get("s2_pv_uv_statis").add(findMetric(ontology, "s2_pv_uv_statis", "pv"));

        String preSql = "SELECT SUM(pv * stay_hours) AS bad_cross FROM t_1";
        QueryStatement stmt = buildStatement(ontology, oq, preSql, Collections.emptyMap());

        MultiFactSqlRewriter.RewriteResult res = rewriter.tryRewrite(stmt, newSqlBuilder(ontology));
        assertEquals(DecisionStatus.UNSPLITTABLE_CROSS_FACT_AGG, res.getStatus());
    }

    @Test
    void testComplexSyntaxAndMetricRatio_safelySkipped() throws Exception {
        Ontology ontology = buildVisitsOntology();
        OntologyQuery oq = buildDualFactOntologyQuery(ontology);

        // 1. Multi-CTE or wildcard SELECT * syntax -> safely skipped
        QueryStatement cteStmt = buildStatement(ontology, oq,
                "WITH sub AS (SELECT department, pv_avg, stay_hours FROM t_1) SELECT * FROM sub",
                Collections.emptyMap());
        assertEquals(DecisionStatus.SKIPPED_UNSAFE,
                rewriter.tryRewrite(cteStmt, newSqlBuilder(ontology)).getStatus());

        QueryStatement multiCteStmt = buildStatement(ontology, oq,
                "WITH c1 AS (SELECT department, pv_avg FROM t_1), "
                        + "c2 AS (SELECT department, stay_hours FROM t_1) "
                        + "SELECT c1.department, c1.pv_avg, c2.stay_hours FROM c1 JOIN c2 ON c1.department = c2.department",
                Collections.emptyMap());
        assertEquals(DecisionStatus.SKIPPED_UNSAFE,
                rewriter.tryRewrite(multiCteStmt, newSqlBuilder(ontology)).getStatus());

        // 2. Window function
        QueryStatement winStmt = buildStatement(ontology, oq,
                "SELECT department, SUM(stay_hours) OVER (PARTITION BY department) FROM t_1",
                Collections.emptyMap());
        assertEquals(DecisionStatus.SKIPPED_UNSAFE,
                rewriter.tryRewrite(winStmt, newSqlBuilder(ontology)).getStatus());

        // 3. MetricRatio query
        QueryStatement ratioStmt = buildStatement(ontology, oq,
                "SELECT AVG(pv_avg), SUM(stay_hours) FROM t_1", Collections.emptyMap());
        StructQuery sq = new StructQuery();
        Aggregator agg = new Aggregator();
        agg.setColumn("stay_hours");
        agg.setFunc(AggOperatorEnum.RATIO_OVER);
        sq.setAggregators(Lists.newArrayList(agg));
        ratioStmt.setStructQuery(sq);
        assertEquals(DecisionStatus.NOT_APPLICABLE,
                rewriter.tryRewrite(ratioStmt, newSqlBuilder(ontology)).getStatus());
    }

    private void seedVisitsData(Statement st) throws Exception {
        st.execute("CREATE TABLE s2_user_department (user_name VARCHAR(64), department VARCHAR(64))");
        st.execute("CREATE TABLE s2_pv_uv_statis (imp_date VARCHAR(32), user_name VARCHAR(64), page VARCHAR(32))");
        st.execute("CREATE TABLE s2_stay_time_statis (imp_date VARCHAR(32), user_name VARCHAR(64), page VARCHAR(32), stay_hours DOUBLE)");

        st.execute("INSERT INTO s2_user_department VALUES ('alice', 'sales'), ('tom', 'sales'), ('jack', 'HR')");
        // In-range visits: alice=3, tom=1 (sales total=4, uv=2 => pv_avg=2); jack=2 (HR total=2, uv=1 => pv_avg=2)
        // Plus out-of-range visits that must be filtered out!
        st.execute("INSERT INTO s2_pv_uv_statis VALUES "
                + "('2026-12-01', 'alice', 'p1'), ('2026-12-02', 'alice', 'p1'), ('2026-12-03', 'alice', 'p2'), "
                + "('2026-12-01', 'tom', 'p1'), "
                + "('2026-12-01', 'jack', 'p1'), ('2026-12-02', 'jack', 'p2'), "
                + "('2026-10-01', 'alice', 'p1'), ('2026-10-02', 'tom', 'p1')");
        // In-range stay_hours: alice=1.5+2.5=4.0, tom=3.0 (sales=7.0); jack=4.0 (HR=4.0)
        // Plus out-of-range stay_hours=100.0 that would pollute if imp_date weren't pushed to stay_time!
        st.execute("INSERT INTO s2_stay_time_statis VALUES "
                + "('2026-12-01', 'alice', 'p1', 1.5), ('2026-12-02', 'alice', 'p2', 2.5), "
                + "('2026-12-01', 'tom', 'p1', 3.0), "
                + "('2026-12-01', 'jack', 'p1', 4.0), "
                + "('2026-10-01', 'alice', 'p1', 100.0)");
    }

    private SqlBuilder newSqlBuilder(Ontology ontology) {
        S2CalciteSchema schema = S2CalciteSchema.builder()
                .schemaKey("DATASET_1")
                .ontology(ontology)
                .runtimeOptions(RuntimeOptions.builder().enableOptimize(false).build())
                .build();
        return new SqlBuilder(schema);
    }

    private QueryStatement buildStatement(Ontology ontology, OntologyQuery oq, String preSql,
            Map<String, String> metricExprs) {
        SqlQuery sq = new SqlQuery();
        sq.setTable("t_1");
        sq.setSql(preSql);
        sq.setPreMetricExprSql(preSql);
        sq.setMetricExprMap(metricExprs);
        sq.setSupportWith(true);

        QueryStatement stmt = new QueryStatement();
        stmt.setDataSetId(1L);
        stmt.setOntology(ontology);
        stmt.setOntologyQuery(oq);
        stmt.setSqlQuery(sq);
        stmt.setEnableOptimize(false);
        return stmt;
    }

    private OntologyQuery buildDualFactOntologyQuery(Ontology ontology) {
        OntologyQuery oq = new OntologyQuery();
        oq.getModelMap().put("s2_pv_uv_statis", ontology.getModelMap().get("s2_pv_uv_statis"));
        oq.getModelMap().put("s2_stay_time_statis", ontology.getModelMap().get("s2_stay_time_statis"));
        oq.getModelMap().put("user_department", ontology.getModelMap().get("user_department"));
        oq.getMetricMap().put("s2_pv_uv_statis",
                Sets.newHashSet(findMetric(ontology, "s2_pv_uv_statis", "pv_avg")));
        oq.getMetricMap().put("s2_stay_time_statis",
                Sets.newHashSet(findMetric(ontology, "s2_stay_time_statis", "stay_hours")));
        // Intentionally replicate SqlQueryParser bug: imp_date only attached to s2_pv_uv_statis!
        oq.getDimensionMap().put("s2_pv_uv_statis",
                Sets.newHashSet(findDim(ontology, "s2_pv_uv_statis", "imp_date")));
        oq.getDimensionMap().put("user_department",
                Sets.newHashSet(findDim(ontology, "user_department", "department")));
        return oq;
    }

    private Ontology buildVisitsOntology() {
        Ontology ontology = new Ontology();
        DatabaseResp db = new DatabaseResp();
        db.setType(EngineType.H2.getName());
        ontology.setDatabase(db);

        ModelResp userModel = model("user_department", "SELECT * FROM s2_user_department",
                Lists.newArrayList(new Identify("用户名", IdentifyType.primary.name(), "user_name", 1)),
                Lists.newArrayList(new Dimension("部门", "department", DimensionType.categorical, 1)),
                Collections.emptyList(),
                Lists.newArrayList("user_name", "department"));

        ModelResp pvModel = model("s2_pv_uv_statis", "SELECT * FROM s2_pv_uv_statis",
                Lists.newArrayList(new Identify("用户名", IdentifyType.foreign.name(), "user_name", 1)),
                Lists.newArrayList(
                        new Dimension("数据日期", "imp_date", DimensionType.partition_time, 1),
                        new Dimension("页面", "page", DimensionType.categorical, 1)),
                Collections.emptyList(),
                Lists.newArrayList("imp_date", "user_name", "page"));

        ModelResp stayModel = model("s2_stay_time_statis", "SELECT * FROM s2_stay_time_statis",
                Lists.newArrayList(new Identify("用户名", IdentifyType.foreign.name(), "user_name", 1)),
                Lists.newArrayList(
                        new Dimension("数据日期", "imp_date", DimensionType.partition_time, 1),
                        new Dimension("页面", "page", DimensionType.categorical, 1)),
                Lists.newArrayList(new Measure("停留时长", "stay_hours", "SUM", 1)),
                Lists.newArrayList("imp_date", "user_name", "page", "stay_hours"));

        ontology.getModelMap().put("user_department", userModel);
        ontology.getModelMap().put("s2_pv_uv_statis", pvModel);
        ontology.getModelMap().put("s2_stay_time_statis", stayModel);

        ontology.getDimensionMap().put("user_department",
                Lists.newArrayList(dim("department", "部门"), dim("user_name", "用户名")));
        ontology.getDimensionMap().put("s2_pv_uv_statis",
                Lists.newArrayList(dim("imp_date", "数据日期"), dim("page", "页面"), dim("user_name", "用户名")));
        ontology.getDimensionMap().put("s2_stay_time_statis",
                Lists.newArrayList(dim("imp_date", "数据日期"), dim("page", "页面"), dim("user_name", "用户名")));

        ontology.getMetricMap().put("s2_pv_uv_statis", Lists.newArrayList(
                metric("pv_avg", "人均访问次数", Sets.newHashSet("user_name")),
                metric("pv", "访问次数", Sets.newHashSet("user_name"))));
        ontology.getMetricMap().put("s2_stay_time_statis", Lists.newArrayList(
                metric("stay_hours", "停留时长", Sets.newHashSet("stay_hours"))));

        ontology.setJoinRelations(Lists.newArrayList(
                JoinRelation.builder().left("s2_pv_uv_statis").right("user_department")
                        .joinType("left join")
                        .joinCondition(Lists.newArrayList(Triple.of("user_name", "=", "user_name")))
                        .build(),
                JoinRelation.builder().left("s2_stay_time_statis").right("user_department")
                        .joinType("left join")
                        .joinCondition(Lists.newArrayList(Triple.of("user_name", "=", "user_name")))
                        .build()));
        return ontology;
    }

    private Ontology buildCompanyOntology() {
        Ontology ontology = new Ontology();
        DatabaseResp db = new DatabaseResp();
        db.setType(EngineType.H2.getName());
        ontology.setDatabase(db);

        ModelResp company = model("company", "SELECT * FROM company",
                Lists.newArrayList(new Identify("公司id", IdentifyType.primary.name(), "company_id", 1)),
                Lists.newArrayList(new Dimension("公司名称", "company_name", DimensionType.categorical, 1)),
                Lists.newArrayList(new Measure("员工数", "employee_count", "SUM", 1)),
                Lists.newArrayList("company_id", "company_name", "employee_count"));

        ModelResp brand = model("brand", "SELECT * FROM brand",
                Lists.newArrayList(
                        new Identify("品牌id", IdentifyType.primary.name(), "brand_id", 1),
                        new Identify("公司id", IdentifyType.foreign.name(), "company_id", 1)),
                Lists.newArrayList(new Dimension("品牌名称", "brand_name", DimensionType.categorical, 1)),
                Collections.emptyList(),
                Lists.newArrayList("brand_id", "company_id", "brand_name"));

        ModelResp rev = model("brand_revenue", "SELECT * FROM brand_revenue",
                Lists.newArrayList(new Identify("品牌id", IdentifyType.foreign.name(), "brand_id", 1)),
                Lists.newArrayList(new Dimension("财年", "year_time", DimensionType.partition_time, 1)),
                Lists.newArrayList(new Measure("营收", "revenue", "SUM", 1)),
                Lists.newArrayList("brand_id", "year_time", "revenue"));

        ontology.getModelMap().put("company", company);
        ontology.getModelMap().put("brand", brand);
        ontology.getModelMap().put("brand_revenue", rev);

        ontology.getDimensionMap().put("company", Lists.newArrayList(dim("company_name", "公司名称")));
        ontology.getDimensionMap().put("brand", Lists.newArrayList(dim("brand_name", "品牌名称")));
        ontology.getDimensionMap().put("brand_revenue", Lists.newArrayList(dim("year_time", "财年")));

        ontology.getMetricMap().put("company", Lists.newArrayList(
                metric("employee_count", "员工数", Sets.newHashSet("employee_count"))));
        ontology.getMetricMap().put("brand_revenue", Lists.newArrayList(
                metric("revenue", "营收", Sets.newHashSet("revenue"))));

        ontology.setJoinRelations(Lists.newArrayList(
                JoinRelation.builder().left("brand").right("company")
                        .joinType("left join")
                        .joinCondition(Lists.newArrayList(Triple.of("company_id", "=", "company_id")))
                        .build(),
                JoinRelation.builder().left("brand_revenue").right("brand")
                        .joinType("left join")
                        .joinCondition(Lists.newArrayList(Triple.of("brand_id", "=", "brand_id")))
                        .build()));
        return ontology;
    }

    private ModelResp model(String name, String sqlQuery, java.util.List<Identify> ids,
            java.util.List<Dimension> dims, java.util.List<Measure> measures,
            java.util.List<String> fieldNames) {
        ModelResp m = new ModelResp();
        m.setName(name);
        m.setBizName(name);
        ModelDetail detail = new ModelDetail();
        detail.setQueryType("sql_query");
        detail.setDbType(EngineType.H2.getName());
        detail.setSqlQuery(sqlQuery);
        detail.setIdentifiers(ids);
        detail.setDimensions(dims);
        detail.setMeasures(measures);
        java.util.List<Field> fields = Lists.newArrayList();
        for (String fn : fieldNames) {
            fields.add(Field.builder().fieldName(fn).dataType("Varchar").build());
        }
        detail.setFields(fields);
        m.setModelDetail(detail);
        return m;
    }

    private DimSchemaResp dim(String bizName, String name) {
        DimSchemaResp d = new DimSchemaResp();
        d.setBizName(bizName);
        d.setName(name);
        d.setExpr(bizName);
        d.getFields().add(bizName);
        return d;
    }

    private MetricSchemaResp metric(String bizName, String name, java.util.Set<String> fields) {
        MetricSchemaResp m = new MetricSchemaResp();
        m.setBizName(bizName);
        m.setName(name);
        m.setFields(fields);
        return m;
    }

    private MetricSchemaResp findMetric(Ontology o, String model, String bizName) {
        return o.getMetricMap().get(model).stream()
                .filter(m -> bizName.equals(m.getBizName())).findFirst().orElseThrow();
    }

    private DimSchemaResp findDim(Ontology o, String model, String bizName) {
        return o.getDimensionMap().get(model).stream()
                .filter(d -> bizName.equals(d.getBizName())).findFirst().orElseThrow();
    }

    private int countOccurrences(String text, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) != -1) {
            count++;
            idx += sub.length();
        }
        return count;
    }
}
