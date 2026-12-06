package com.tencent.supersonic.headless;

import com.tencent.supersonic.common.config.SystemConfig;
import com.tencent.supersonic.common.pojo.Parameter;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.service.SystemConfigService;
import com.tencent.supersonic.demo.S2VisitsDemo;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.response.DataSetResp;
import com.tencent.supersonic.headless.api.pojo.response.SemanticQueryResp;
import com.tencent.supersonic.headless.api.pojo.response.SemanticTranslateResp;
import com.tencent.supersonic.headless.chat.utils.QueryReqBuilder;
import com.tencent.supersonic.headless.core.translator.TranslatorConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end H2 reconciliation tests on S2VisitsDemo (超音数数据集) proving multi-fact
 * Split-Aggregate-Join matches single-fact ground truth with zero fan-out inflation.
 */
public class MultiFactQueryIntegrationTest extends BaseTest {

    @Autowired
    private SystemConfigService systemConfigService;

    private DataSetResp dataSet;
    private String originalToggle;

    @BeforeEach
    public void init() {
        agent = getAgentByName(S2VisitsDemo.AGENT_NAME);
        assertNotNull(agent);
        long dataSetId = agent.getDataSetIds().stream().findFirst().orElseThrow();
        dataSet = dataSetService.getDataSet(dataSetId);
        originalToggle = systemConfigService.getSystemConfig()
                .getParameterByName(TranslatorConfig.MULTI_FACT_SPLIT_ENABLE.getName());
    }

    @AfterEach
    public void tearDown() {
        setMultiFactSplitEnable(originalToggle != null ? originalToggle : "true");
    }

    @Test
    public void testQ4ExactRepro_multiFactNoGroupBy_matchesSingleFactGroundTruth() throws Exception {
        setMultiFactSplitEnable("true");
        String endDate = LocalDate.now().toString();
        String startDate = LocalDate.now().minusDays(13).toString();

        String singlePvSql = String.format(
                "SELECT AVG(`人均访问次数`) AS `人均访问次数` FROM `超音数数据集` "
                        + "WHERE `部门` = 'sales' AND `数据日期` >= '%s' AND `数据日期` <= '%s'",
                startDate, endDate);
        String singleStaySql = String.format(
                "SELECT SUM(`停留时长`) AS `总停留时长` FROM `超音数数据集` "
                        + "WHERE `部门` = 'sales' AND `数据日期` >= '%s' AND `数据日期` <= '%s'",
                startDate, endDate);
        String combinedSql = String.format(
                "SELECT AVG(`人均访问次数`) AS `人均访问次数`, SUM(`停留时长`) AS `总停留时长` "
                        + "FROM `超音数数据集` "
                        + "WHERE `部门` = 'sales' AND `数据日期` >= '%s' AND `数据日期` <= '%s'",
                startDate, endDate);

        SemanticQueryResp pvResp = executeS2Sql(singlePvSql);
        SemanticQueryResp stayResp = executeS2Sql(singleStaySql);
        SemanticTranslateResp translated = semanticLayerService.translate(
                buildReq(combinedSql), User.getDefaultUser());
        SemanticQueryResp combinedResp = executeS2Sql(combinedSql);

        assertTrue(translated.isOk());
        assertTrue(translated.getQuerySQL().contains("s2_fact_1"));
        assertTrue(translated.getQuerySQL().contains("s2_fact_2"));
        assertTrue(translated.getQuerySQL().contains("CROSS JOIN"));

        assertNull(combinedResp.getErrorMsg());
        assertEquals(1, combinedResp.getResultList().size());

        double expectedPvAvg = toDouble(pvResp.getResultList().get(0).values().iterator().next());
        double expectedStay = toDouble(stayResp.getResultList().get(0).values().iterator().next());
        double actualPvAvg = toDouble(combinedResp.getResultList().get(0).get("人均访问次数"));
        double actualStay = toDouble(combinedResp.getResultList().get(0).get("总停留时长"));

        assertEquals(expectedPvAvg, actualPvAvg, 1e-6);
        assertEquals(expectedStay, actualStay, 1e-6);
        assertFalse(combinedResp.getColumns().isEmpty());
        Map<String, String> colNameToMetricBiz = new HashMap<>();
        combinedResp.getColumns().forEach(c -> colNameToMetricBiz.put(c.getName(), c.getMetricBizName()));
        assertEquals("pv_avg", colNameToMetricBiz.get("人均访问次数"));
        assertEquals("stay_hours", colNameToMetricBiz.get("总停留时长"));
    }

    @Test
    public void testMultiFactWithGroupByDepartment_matchesSingleFactGroundTruthPerDept()
            throws Exception {
        setMultiFactSplitEnable("true");
        String endDate = LocalDate.now().toString();
        String startDate = LocalDate.now().minusDays(13).toString();

        String singlePvSql = String.format(
                "SELECT `部门`, SUM(`访问次数`) AS `访问次数`, AVG(`人均访问次数`) AS `人均访问次数` "
                        + "FROM `超音数数据集` WHERE `数据日期` >= '%s' AND `数据日期` <= '%s' "
                        + "GROUP BY `部门`",
                startDate, endDate);
        String singleStaySql = String.format(
                "SELECT `部门`, SUM(`停留时长`) AS `总停留时长` FROM `超音数数据集` "
                        + "WHERE `数据日期` >= '%s' AND `数据日期` <= '%s' GROUP BY `部门`",
                startDate, endDate);
        String combinedSql = String.format(
                "SELECT `部门`, SUM(`访问次数`) AS `访问次数`, AVG(`人均访问次数`) AS `人均访问次数`, "
                        + "SUM(`停留时长`) AS `总停留时长` FROM `超音数数据集` "
                        + "WHERE `数据日期` >= '%s' AND `数据日期` <= '%s' "
                        + "GROUP BY `部门` ORDER BY `总停留时长` DESC",
                startDate, endDate);

        SemanticQueryResp pvResp = executeS2Sql(singlePvSql);
        SemanticQueryResp stayResp = executeS2Sql(singleStaySql);
        SemanticTranslateResp translated = semanticLayerService.translate(
                buildReq(combinedSql), User.getDefaultUser());
        SemanticQueryResp combinedResp = executeS2Sql(combinedSql);

        assertTrue(translated.isOk());
        assertTrue(translated.getQuerySQL().contains("s2_dim_spine"));
        assertNull(combinedResp.getErrorMsg());

        Map<String, Map<String, Object>> pvByDept = indexByDept(pvResp.getResultList());
        Map<String, Map<String, Object>> stayByDept = indexByDept(stayResp.getResultList());
        Map<String, Map<String, Object>> combinedByDept = indexByDept(combinedResp.getResultList());

        assertFalse(combinedByDept.isEmpty());
        assertEquals(pvByDept.keySet(), combinedByDept.keySet());
        for (String dept : pvByDept.keySet()) {
            assertEquals(
                    toDouble(pvByDept.get(dept).get("访问次数")),
                    toDouble(combinedByDept.get(dept).get("访问次数")),
                    1e-6, "pv mismatch for dept " + dept);
            assertEquals(
                    toDouble(pvByDept.get(dept).get("人均访问次数")),
                    toDouble(combinedByDept.get(dept).get("人均访问次数")),
                    1e-6, "pv_avg mismatch for dept " + dept);
            assertEquals(
                    toDouble(stayByDept.get(dept).get("总停留时长")),
                    toDouble(combinedByDept.get(dept).get("总停留时长")),
                    1e-6, "stay_hours mismatch for dept " + dept);
        }
    }

    @Test
    public void testMultiFactSplitToggleOff_fallsBackToLegacyJoin() throws Exception {
        setMultiFactSplitEnable("false");
        String endDate = LocalDate.now().toString();
        String startDate = LocalDate.now().minusDays(13).toString();
        String combinedSql = String.format(
                "SELECT AVG(`人均访问次数`) AS `人均访问次数`, SUM(`停留时长`) AS `总停留时长` "
                        + "FROM `超音数数据集` "
                        + "WHERE `部门` = 'sales' AND `数据日期` >= '%s' AND `数据日期` <= '%s'",
                startDate, endDate);

        SemanticTranslateResp translated = semanticLayerService.translate(
                buildReq(combinedSql), User.getDefaultUser());
        assertTrue(translated.isOk());
        assertFalse(translated.getQuerySQL().contains("s2_fact_1"));
    }

    @Test
    public void testQ1LogWithBaseDataCte_matchesSingleFactGroundTruthInH2() throws Exception {
        setMultiFactSplitEnable("true");
        String endExclusive = LocalDate.now().plusDays(1).toString();
        String startDate = LocalDate.now().minusDays(13).toString();

        String singlePvSql = String.format(
                "SELECT AVG(`人均访问次数`) AS `人均访问次数` FROM `超音数数据集` "
                        + "WHERE `部门` = 'sales' AND `数据日期` >= '%s' AND `数据日期` < '%s'",
                startDate, endExclusive);
        String singleStaySql = String.format(
                "SELECT SUM(`停留时长`) AS `总停留时长` FROM `超音数数据集` "
                        + "WHERE `部门` = 'sales' AND `数据日期` >= '%s' AND `数据日期` < '%s'",
                startDate, endExclusive);
        String withBaseDataSql = String.format(
                "WITH base_data AS ("
                        + "SELECT `人均访问次数`, `停留时长` FROM `超音数数据集` "
                        + "WHERE `部门` = 'sales' AND `数据日期` >= '%s' AND `数据日期` < '%s'"
                        + ") SELECT AVG(`人均访问次数`) AS `人均访问次数`, SUM(`停留时长`) AS `总停留时长` "
                        + "FROM base_data",
                startDate, endExclusive);

        SemanticQueryResp pvResp = executeS2Sql(singlePvSql);
        SemanticQueryResp stayResp = executeS2Sql(singleStaySql);
        SemanticTranslateResp translated = semanticLayerService.translate(
                buildReq(withBaseDataSql), User.getDefaultUser());
        SemanticQueryResp combinedResp = executeS2Sql(withBaseDataSql);

        assertTrue(translated.isOk());
        assertTrue(translated.getQuerySQL().contains("s2_fact_1"));
        assertTrue(translated.getQuerySQL().contains("s2_fact_2"));
        assertNull(combinedResp.getErrorMsg());
        assertEquals(1, combinedResp.getResultList().size());

        double expectedPvAvg = toDouble(pvResp.getResultList().get(0).values().iterator().next());
        double expectedStay = toDouble(stayResp.getResultList().get(0).values().iterator().next());
        double actualPvAvg = toDouble(combinedResp.getResultList().get(0).get("人均访问次数"));
        double actualStay = toDouble(combinedResp.getResultList().get(0).get("总停留时长"));

        assertEquals(expectedPvAvg, actualPvAvg, 1e-6);
        assertEquals(expectedStay, actualStay, 1e-6);
    }

    private QuerySqlReq buildReq(String s2sql) {
        QuerySqlReq req = QueryReqBuilder.buildS2SQLReq(s2sql, dataSet);
        req.setNeedAuth(false);
        return req;
    }

    private SemanticQueryResp executeS2Sql(String s2sql) throws Exception {
        return semanticLayerService.queryByReq(buildReq(s2sql), User.getDefaultUser());
    }

    private Map<String, Map<String, Object>> indexByDept(List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> map = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Object deptVal = row.containsKey("department") ? row.get("department") : row.get("部门");
            assertNotNull(deptVal, "department column missing in row: " + row);
            map.put(String.valueOf(deptVal), row);
        }
        return map;
    }

    private double toDouble(Object val) {
        assertNotNull(val);
        return Double.parseDouble(val.toString());
    }

    private void setMultiFactSplitEnable(String enabled) {
        SystemConfig sysConfig = systemConfigService.getSystemConfig();
        List<Parameter> params = sysConfig.getParameters();
        for (Parameter parameter : params) {
            if (TranslatorConfig.MULTI_FACT_SPLIT_ENABLE.getName().equals(parameter.getName())) {
                parameter.setValue(enabled);
            }
        }
        sysConfig.setParameters(params);
        systemConfigService.save(sysConfig);
    }
}
