package com.tencent.supersonic.headless;

import com.google.common.collect.Lists;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.common.config.SystemConfig;
import com.tencent.supersonic.common.pojo.Parameter;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.Text2SQLType;
import com.tencent.supersonic.common.service.SystemConfigService;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.PipelineTraceContext;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.demo.S2VisitsDemo;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.enums.ChatWorkflowState;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.response.DataSetResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.SemanticQuery;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMSqlQuery;
import com.tencent.supersonic.headless.server.utils.ChatWorkflowEngine;
import com.tencent.supersonic.util.DataUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 基于内置 H2 Demo 数据集（S2VisitsDemo / 超音数数据集）的端到端集成测试示例。
 *
 * <p>验证真实 Spring 容器、SystemConfig、ChatWorkflowEngine、SemanticLayerService（Calcite 翻译）
 * 与 H2 物理 SQL 执行在 LAZY_FALLBACK / ALL_PARALLEL 两种策略下的完整行为。
 */
public class CandidateWorkflowIntegrationTest extends BaseTest {

    private static final String VALID_DEPT_S2SQL =
            "SELECT 部门, SUM(访问次数) AS 总访问次数 FROM 超音数数据集 "
                    + "WHERE 数据日期 >= '2024-11-15' AND 数据日期 <= '2024-12-15' GROUP BY 部门";

    private static final String VALID_USER_S2SQL =
            "SELECT 用户名, SUM(访问次数) AS 总访问次数 FROM 超音数数据集 "
                    + "WHERE 数据日期 >= '2024-11-15' AND 数据日期 <= '2024-12-15' GROUP BY 用户名";

    private static final String INVALID_COLUMN_S2SQL =
            "SELECT 不存在的幻觉列, SUM(访问次数) AS 总访问次数 FROM 超音数数据集 "
                    + "WHERE 数据日期 >= '2024-11-15' AND 数据日期 <= '2024-12-15' GROUP BY 不存在的幻觉列";

    @Autowired
    private ChatWorkflowEngine chatWorkflowEngine;

    @Autowired
    private SystemConfigService systemConfigService;

    @Autowired
    private ChatQueryService chatQueryService;

    private DataSetResp dataSet;
    private String originalStrategy;

    @BeforeEach
    public void init() {
        agent = getAgentByName(S2VisitsDemo.AGENT_NAME);
        assertNotNull(agent, "S2VisitsDemo agent should be initialized");
        schema = schemaService.getSemanticSchema(agent.getDataSetIds());
        long dataSetId = agent.getDataSetIds().stream().findFirst().orElseThrow();
        dataSet = dataSetService.getDataSet(dataSetId);
        originalStrategy = systemConfigService.getSystemConfig()
                .getParameterByName(ParserConfig.PARSER_CANDIDATE_STRATEGY.getName());
    }

    @AfterEach
    public void tearDown() {
        updateCandidateStrategy(originalStrategy != null
                ? originalStrategy
                : ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK);
    }

    @Test
    public void testLazyFallback_top1Valid_skipsBadCandidateAndExecutesInH2() {
        updateCandidateStrategy(ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK);

        ChatQueryContext queryCtx = buildWorkflowContext(
                "近一月各部门访问次数",
                Lists.newArrayList(
                        buildLlmCandidate(VALID_DEPT_S2SQL),
                        buildLlmCandidate(INVALID_COLUMN_S2SQL)));

        chatWorkflowEngine.start(ChatWorkflowState.S2SQL_CORRECTING, queryCtx);

        ParseResp parseResp = queryCtx.getParseResp();
        assertEquals(ParseResp.ParseState.COMPLETED, parseResp.getState());
        assertNull(parseResp.getErrorMsg());
        assertEquals(1, parseResp.getSelectedParses().size());
        assertEquals(1, parseResp.getSelectedParses().get(0).getId());

        String querySQL = parseResp.getSelectedParses().get(0).getSqlInfo().getQuerySQL();
        assertNotNull(querySQL);
        assertTrue(querySQL.toLowerCase().contains("department"));
        assertTrue(querySQL.toLowerCase().contains("count(1)"));
        executeSql(querySQL);
    }

    @Test
    public void testLazyFallback_top1Invalid_fallsBackToCandidate2AndExecutesInH2() {
        updateCandidateStrategy(ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK);

        ChatQueryContext queryCtx = buildWorkflowContext(
                "近一月各用户访问次数",
                Lists.newArrayList(
                        buildLlmCandidate(INVALID_COLUMN_S2SQL),
                        buildLlmCandidate(VALID_USER_S2SQL)));

        TraceNode root;
        try (PipelineTraceContext.SessionScope scope =
                     PipelineTrace.open("PARSE", "VisitsLazyFallbackIT", true)) {
            chatWorkflowEngine.start(ChatWorkflowState.S2SQL_CORRECTING, queryCtx);
            root = scope.finish();
        }

        ParseResp parseResp = queryCtx.getParseResp();
        assertEquals(ParseResp.ParseState.COMPLETED, parseResp.getState());
        assertNull(parseResp.getErrorMsg());
        assertEquals(1, parseResp.getSelectedParses().size());
        assertEquals(1, parseResp.getSelectedParses().get(0).getId());

        String querySQL = parseResp.getSelectedParses().get(0).getSqlInfo().getQuerySQL();
        assertNotNull(querySQL);
        assertTrue(querySQL.toLowerCase().contains("user_name"));
        executeSql(querySQL);

        TraceNode fallbackNode = findNodeByName(root, "FallbackCandidate#2");
        assertNotNull(fallbackNode);
        Map<String, Object> attrs = fallbackNode.getAttrs();
        assertNotNull(attrs);
        assertEquals(Boolean.TRUE, attrs.get("fallbackPromoted"));
        assertEquals(2, attrs.get("originalRank"));
    }

    @Test
    public void testAllParallel_mixedCandidates_keepsValidInOrderAndExecutesInH2() {
        updateCandidateStrategy(ParserConfig.CANDIDATE_STRATEGY_ALL_PARALLEL);

        ChatQueryContext queryCtx = buildWorkflowContext(
                "超音数各部门及各用户访问次数",
                Lists.newArrayList(
                        buildLlmCandidate(VALID_DEPT_S2SQL),
                        buildLlmCandidate(INVALID_COLUMN_S2SQL),
                        buildLlmCandidate(VALID_USER_S2SQL)));

        chatWorkflowEngine.start(ChatWorkflowState.S2SQL_CORRECTING, queryCtx);

        ParseResp parseResp = queryCtx.getParseResp();
        assertEquals(ParseResp.ParseState.COMPLETED, parseResp.getState());
        assertNull(parseResp.getErrorMsg());
        assertEquals(2, parseResp.getSelectedParses().size());
        assertEquals(1, parseResp.getSelectedParses().get(0).getId());
        assertEquals(2, parseResp.getSelectedParses().get(1).getId());

        String sql1 = parseResp.getSelectedParses().get(0).getSqlInfo().getQuerySQL();
        String sql2 = parseResp.getSelectedParses().get(1).getSqlInfo().getQuerySQL();
        assertNotNull(sql1);
        assertNotNull(sql2);
        assertTrue(sql1.toLowerCase().contains("department"));
        assertTrue(sql2.toLowerCase().contains("user_name"));
        executeSql(sql1);
        executeSql(sql2);
    }

    @Test
    public void testEndToEndChatParseAndExecute_onVisitsDemo() throws Exception {
        updateCandidateStrategy(ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK);

        String question = "近7天超音数各部门的访问次数";
        ChatParseReq parseReq = DataUtils.getChatParseReq(
                DataUtils.ONE_TURNS_CHAT_ID, agent.getId(), question, false);
        ChatParseResp parseResp = chatQueryService.parse(parseReq);

        assertFalse(parseResp.getSelectedParses().isEmpty());
        SemanticParseInfo topParse = parseResp.getSelectedParses().get(0);
        assertNotNull(topParse.getSqlInfo().getQuerySQL());
        assertTrue(topParse.getSqlInfo().getQuerySQL().toLowerCase().contains("s2_pv_uv_statis"));
        ChatExecuteReq executeReq = ChatExecuteReq.builder()
                .queryText(question)
                .user(DataUtils.getUser())
                .parseId(topParse.getId())
                .agentId(agent.getId())
                .chatId(DataUtils.ONE_TURNS_CHAT_ID)
                .queryId(parseResp.getQueryId())
                .saveAnswer(false)
                .build();

        QueryResult result = chatQueryService.execute(executeReq);
        assertEquals(QueryState.SUCCESS, result.getQueryState());
        assertNotNull(result.getQuerySql());
        assertFalse(result.getQueryResults().isEmpty());
    }

    private ChatQueryContext buildWorkflowContext(String queryText,
            List<SemanticQuery> candidateQueries) {
        QueryNLReq req = new QueryNLReq();
        req.setQueryText(queryText);
        req.setUser(User.getDefaultUser());
        req.setDataSetIds(Collections.singleton(dataSet.getId()));
        req.setText2SQLType(Text2SQLType.ONLY_RULE);

        ChatQueryContext queryCtx = new ChatQueryContext(req);
        queryCtx.setSemanticSchema(schema);
        queryCtx.setCandidateQueries(candidateQueries);
        ParseResp parseResp = new ParseResp(queryText);
        parseResp.setState(ParseResp.ParseState.PENDING);
        queryCtx.setParseResp(parseResp);
        return queryCtx;
    }

    private SemanticQuery buildLlmCandidate(String s2sql) {
        LLMSqlQuery query = new LLMSqlQuery();
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setQueryMode(LLMSqlQuery.QUERY_MODE);
        parseInfo.setDataSet(SchemaElement.builder()
                .id(dataSet.getId())
                .dataSetId(dataSet.getId())
                .name(dataSet.getName())
                .bizName(dataSet.getBizName())
                .build());
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setParsedS2SQL(s2sql);
        sqlInfo.setCorrectedS2SQL(s2sql);
        parseInfo.setSqlInfo(sqlInfo);
        query.setParseInfo(parseInfo);
        return query;
    }

    private void updateCandidateStrategy(String strategy) {
        SystemConfig sysConfig = systemConfigService.getSystemConfig();
        List<Parameter> params = sysConfig.getParameters();
        for (Parameter parameter : params) {
            if (ParserConfig.PARSER_CANDIDATE_STRATEGY.getName().equals(parameter.getName())) {
                parameter.setValue(strategy);
            }
        }
        sysConfig.setParameters(params);
        systemConfigService.save(sysConfig);
    }

    private TraceNode findNodeByName(TraceNode node, String name) {
        if (node == null) {
            return null;
        }
        if (name.equals(node.getName())) {
            return node;
        }
        if (node.getChildren() != null) {
            for (TraceNode child : node.getChildren()) {
                TraceNode found = findNodeByName(child, name);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
