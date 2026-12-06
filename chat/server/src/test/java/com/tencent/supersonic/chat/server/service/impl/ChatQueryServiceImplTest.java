package com.tencent.supersonic.chat.server.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatPaseAndExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatQueryDataReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatPaseAndExecuteResp;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.DictDO;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.persistence.mapper.ChatQueryDOMapper;
import com.tencent.supersonic.chat.server.persistence.repository.impl.ChatQueryRepositoryImpl;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.parser.ChatQueryParser;
import com.tencent.supersonic.chat.server.processor.parse.QueryRecommendProcessor;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatContextService;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.DateConf;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilter;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.SubQuestionGroup;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatQueryServiceImplTest {

    private final ChatQueryServiceImpl service = new ChatQueryServiceImpl();

    @Test
    void updatesDatesInTheCteWhereTheyAreUsed() throws Exception {
        String sql = "WITH visits AS (SELECT 部门, SUM(访问次数) AS total FROM 数据集 "
                + "WHERE 数据日期 >= '2026-10-01' AND 数据日期 <= '2026-10-31' "
                + "GROUP BY 部门) SELECT 部门, total FROM visits";
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.getSqlInfo().setCorrectedS2SQL(sql);
        DataSetSchema schema = mock(DataSetSchema.class);
        when(schema.getPartitionDimension()).thenReturn(SchemaElement.builder().name("数据日期").build());
        ChatQueryDataReq request = new ChatQueryDataReq();
        DateConf date = new DateConf();
        date.setStartDate("2026-11-01");
        date.setEndDate("2026-11-20");
        request.setDateInfo(date);

        String updated = ReflectionTestUtils.invokeMethod(service, "replaceFilters",
                request, parseInfo, schema);

        assertTrue(updated.contains("数据日期 >= '2026-11-01'"));
        assertTrue(updated.contains("数据日期 <= '2026-11-20'"));
        assertFalse(updated.contains("2026-10-01"));
        assertFalse(updated.contains("2026-10-31"));
        assertFalse(updated.substring(updated.indexOf("SELECT 部门, total FROM visits"))
                .contains("WHERE"));
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:date_filter_test");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE 数据集 (部门 VARCHAR, 访问次数 INT, 数据日期 DATE)");
            statement.execute("INSERT INTO 数据集 VALUES ('sales', 2, DATE '2026-10-10'), "
                    + "('sales', 5, DATE '2026-11-10')");
            try (ResultSet results = statement.executeQuery(updated)) {
                assertTrue(results.next());
                assertEquals(5, results.getInt("total"));
                assertFalse(results.next());
            }
        }
    }

    @Test
    void updatesTopLevelDatesAndPreservesOtherFilters() {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.getSqlInfo().setCorrectedS2SQL("SELECT 部门 FROM 数据集 WHERE "
                + "数据日期 >= '2026-10-01' AND 数据日期 <= '2026-10-31' AND 部门 = 'sales'");
        DataSetSchema schema = mock(DataSetSchema.class);
        when(schema.getPartitionDimension()).thenReturn(SchemaElement.builder().name("数据日期").build());
        ChatQueryDataReq request = new ChatQueryDataReq();
        DateConf date = new DateConf();
        date.setStartDate("2026-11-01");
        date.setEndDate("2026-11-20");
        request.setDateInfo(date);

        String updated = ReflectionTestUtils.invokeMethod(service, "replaceFilters",
                request, parseInfo, schema);

        assertTrue(updated.contains("数据日期 >= '2026-11-01'"));
        assertTrue(updated.contains("数据日期 <= '2026-11-20'"));
        assertTrue(updated.contains("部门 = 'sales'"));
        assertFalse(updated.contains("2026-10-01"));
        assertFalse(updated.contains("2026-10-31"));
    }

    @Test
    void preservesDateColumnQualifierInJoin() throws Exception {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.getSqlInfo().setCorrectedS2SQL(
                "SELECT a.id FROM visits a JOIN metadata_rows b ON a.id = b.id "
                        + "WHERE a.event_date >= '2026-10-01' AND a.event_date <= '2026-10-31'");
        DataSetSchema schema = mock(DataSetSchema.class);
        when(schema.getPartitionDimension())
                .thenReturn(SchemaElement.builder().name("event_date").build());
        ChatQueryDataReq request = new ChatQueryDataReq();
        DateConf date = new DateConf();
        date.setStartDate("2026-11-01");
        date.setEndDate("2026-11-20");
        request.setDateInfo(date);

        String updated = ReflectionTestUtils.invokeMethod(service, "replaceFilters",
                request, parseInfo, schema);
        assertTrue(updated.contains("a.event_date >= '2026-11-01'"));
        assertTrue(updated.contains("a.event_date <= '2026-11-20'"));
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:date_join_test");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE visits (id INT, event_date DATE)");
            statement.execute("CREATE TABLE metadata_rows (id INT, event_date DATE)");
            statement.execute("INSERT INTO visits VALUES (1, DATE '2026-11-10')");
            statement.execute("INSERT INTO metadata_rows VALUES (1, DATE '2026-11-10')");
            try (ResultSet results = statement.executeQuery(updated)) {
                assertTrue(results.next());
                assertEquals(1, results.getInt(1));
                assertFalse(results.next());
            }
        }
    }

    @Test
    void extractsTheNamedDependencySlotCaseInsensitively() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("other", "ignored");
        row.put("store_id", 42);
        QueryResult result = result(row);

        assertEquals("42", service.extractDependencySlot(result, "STORE_ID"));
    }

    @Test
    void doesNotSubstituteAnUnrelatedColumnWhenTheSlotIsMissing() {
        QueryResult result = result(Collections.singletonMap("other", "value"));

        assertNull(service.extractDependencySlot(result, "store_id"));
    }

    @Test
    void extractsPageDependencySlotFromLocalizedColumnName() {
        QueryResult result = result(Collections.singletonMap("页面", "搜索页"));

        assertEquals("搜索页", service.extractDependencySlot(result, "页面"));
        assertEquals("搜索页", service.extractDependencySlot(result, "page"));
    }

    @Test
    void doesNotUseOnlyTheFirstRowOfASetValuedDependency() {
        QueryResult result = new QueryResult();
        result.setQueryResults(Arrays.asList(Collections.singletonMap("page", "first"),
                Collections.singletonMap("page", "second")));

        assertNull(service.extractDependencySlot(result, "page"));
    }

    @Test
    void executesEachStoredGroupUsingItsOriginalParseId() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ThreadPoolExecutor executor = executor();
        try {
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);
            ChatParseReq request = request();
            storedQuery(manageService, request);
            SubQuestionGroup first = group(1, 10L, SubQuestionGroup.GroupStatus.SUCCEEDED);
            SubQuestionGroup second = group(2, 20L, SubQuestionGroup.GroupStatus.SUCCEEDED);
            SemanticParseInfo firstParse = parse(1, 1, 10L);
            SemanticParseInfo secondParse = parse(2, 2, 20L);
            firstParse.getProperties().put("subQuestionGroups", Arrays.asList(first, second));
            when(manageService.getParseInfos(7L)).thenReturn(Arrays.asList(firstParse, secondParse));
            doAnswer(invocation -> {
                ChatExecuteReq executeReq = invocation.getArgument(0);
                QueryResult result = new QueryResult();
                result.setQueryState(QueryState.SUCCESS);
                result.setTextResult("parse-" + executeReq.getParseId());
                return result;
            }).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals("parse-1", result.getTextResult());
            assertEquals("parse-2", result.getRelatedResults().get(0).getTextResult());
            assertEquals(2, secondParse.getId());
            assertEquals("SUCCEEDED", result.getDecompositionStatus());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void preservesPrimaryBranchDependencyResultsWhenAggregating() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ThreadPoolExecutor executor = executor();
        try {
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);
            ChatParseReq request = request();
            storedQuery(manageService, request);
            SubQuestionGroup first = group(1, 10L, SubQuestionGroup.GroupStatus.SUCCEEDED);
            SubQuestionGroup dependent = group(2, 20L, SubQuestionGroup.GroupStatus.PENDING);
            SemanticParseInfo firstParse = parse(1, 1, 10L);
            firstParse.getProperties().put("subQuestionGroups", Arrays.asList(first, dependent));
            when(manageService.getParseInfos(7L)).thenReturn(Collections.singletonList(firstParse));
            doAnswer(invocation -> {
                QueryResult child = new QueryResult();
                child.setSubQuestionId(2);
                child.setQueryState(QueryState.SUCCESS);
                child.setDecompositionStatus("SUCCEEDED");
                QueryResult result = new QueryResult();
                result.setQueryState(QueryState.SUCCESS);
                result.setRelatedResults(Collections.singletonList(child));
                return result;
            }).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals(1, result.getRelatedResults().size());
            assertEquals(2, result.getRelatedResults().get(0).getSubQuestionId());
            assertEquals("SUCCEEDED", result.getDecompositionStatus());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void keepsFailedDependenciesAndOtherFailedGroupsWithoutDuplicates() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ThreadPoolExecutor executor = executor();
        try {
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);
            ChatParseReq request = request();
            storedQuery(manageService, request);
            SemanticParseInfo parse = parse(1, 1, 10L);
            parse.getProperties().put("subQuestionGroups", Arrays.asList(
                    group(1, 10L, SubQuestionGroup.GroupStatus.SUCCEEDED),
                    group(2, 20L, SubQuestionGroup.GroupStatus.PENDING),
                    group(3, 30L, SubQuestionGroup.GroupStatus.FAILED)));
            when(manageService.getParseInfos(7L)).thenReturn(Collections.singletonList(parse));
            doAnswer(invocation -> {
                QueryResult failed = new QueryResult();
                failed.setSubQuestionId(2);
                failed.setQueryState(QueryState.INVALID);
                QueryResult result = new QueryResult();
                result.setQueryState(QueryState.SUCCESS);
                result.setRelatedResults(Collections.singletonList(failed));
                return result;
            }).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals("PARTIAL", result.getDecompositionStatus());
            assertEquals(2, result.getRelatedResults().size());
            assertEquals(2, result.getRelatedResults().get(0).getSubQuestionId());
            assertEquals(3, result.getRelatedResults().get(1).getSubQuestionId());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void singleSubquestionWithUncertainCoverageRemainsPartialAfterReloading() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ThreadPoolExecutor executor = executor();
        try {
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);
            ChatParseReq request = request();
            storedQuery(manageService, request);
            SemanticParseInfo parse = parse(1, 1, 10L);
            parse.getProperties().put("subQuestionGroups", Collections.singletonList(
                    group(1, 10L, SubQuestionGroup.GroupStatus.SUCCEEDED)));
            parse.getProperties().put("decompositionUncertain", true);
            parse.getProperties().put("decompositionWarning", "请核对覆盖范围");
            when(manageService.getParseInfos(7L)).thenReturn(Collections.singletonList(parse));
            doAnswer(invocation -> {
                QueryResult result = new QueryResult();
                result.setQueryState(QueryState.SUCCESS);
                return result;
            }).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals("PARTIAL", result.getDecompositionStatus());
            assertEquals("请核对覆盖范围", result.getDecompositionWarning());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void encapsulatedApiKeepsDecompositionResults() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
        when(manageService.addChat(any(), any(), any())).thenReturn(3L);
        doAnswer(invocation -> Collections.emptyList()).when(executingService).search(any());
        QueryResult child = new QueryResult();
        child.setSubQuestionId(2);
        QueryResult parent = new QueryResult();
        parent.setSubQuestionId(1);
        parent.setDecompositionStatus("PARTIAL");
        parent.setDecompositionWarning("请核对覆盖范围");
        parent.setRelatedResults(Collections.singletonList(child));
        doAnswer(invocation -> parent).when(executingService).parseAndExecute(any(ChatParseReq.class));
        DictDO agent = new DictDO();
        agent.setLabel("theme");
        agent.setValue("4");
        ChatPaseAndExecuteReq request = new ChatPaseAndExecuteReq();
        request.setTheme("theme");
        request.setQuery("question");

        ChatPaseAndExecuteResp response = ReflectionTestUtils.invokeMethod(executingService,
                "processSingleRequest", request, Collections.singletonList(agent), User.get(1L, "user"));

        assertEquals("PARTIAL", response.getDecompositionStatus());
        assertEquals("请核对覆盖范围", response.getDecompositionWarning());
        assertEquals(1, response.getSubQuestionId());
        assertEquals(2, response.getRelatedResults().get(0).getSubQuestionId());
    }

    @Test
    void parseAndExecuteReportsFailedDecompositionWithoutExecuting() {
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ChatParseResp parseResponse = new ChatParseResp(7L);
        parseResponse.setDecompositionStatus("FAILED");
        parseResponse.setErrorMsg("筛选条件无法应用于该数据集");
        doAnswer(invocation -> parseResponse).when(executingService).parse(any(ChatParseReq.class));

        QueryResult result = executingService.parseAndExecute(request());

        assertEquals(QueryState.INVALID, result.getQueryState());
        assertEquals("筛选条件无法应用于该数据集", result.getErrorMsg());
        verify(executingService, never()).execute(any(ChatExecuteReq.class));
    }

    @Test
    void parseAndExecuteReturnsOrdinaryFailureForBypassedNoMatch() {
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ChatParseResp parseResponse = new ChatParseResp(7L);
        parseResponse.setState(ParseResp.ParseState.FAILED);
        parseResponse.setBizStatus(IntentDecision.BizStatus.NONE);
        parseResponse.setErrorMsg("未找到与问题相关的数据集");
        doAnswer(invocation -> parseResponse).when(executingService).parse(any(ChatParseReq.class));

        QueryResult result = executingService.parseAndExecute(request());

        assertEquals(QueryState.INVALID, result.getQueryState());
        assertEquals(IntentDecision.BizStatus.NONE, result.getBizStatus());
        assertEquals("未找到与问题相关的数据集", result.getErrorMsg());
        verify(executingService, never()).execute(any(ChatExecuteReq.class));
    }

    @Test
    void parseAndExecuteContinuesNormalExecutionForBypassedNonDataQuery() {
        ChatManageService manageService = mock(ChatManageService.class);
        AgentService agentService = mock(AgentService.class);
        ChatQueryServiceImpl service = spy(new ChatQueryServiceImpl());
        ReflectionTestUtils.setField(service, "chatManageService", manageService);
        ReflectionTestUtils.setField(service, "agentService", agentService);
        ChatQueryParser bypassParser = mock(ChatQueryParser.class);
        when(bypassParser.accept(any(ParseContext.class))).thenReturn(true);
        doAnswer(invocation -> {
            ParseContext ctx = invocation.getArgument(0);
            ctx.getResponse().setBizStatus(IntentDecision.BizStatus.NONE);
            ctx.getResponse().setAgentIntro("我是数据查询助手");
            SemanticParseInfo parse = new SemanticParseInfo();
            parse.setId(1);
            ctx.getResponse().setSelectedParses(Collections.singletonList(parse));
            return null;
        }).when(bypassParser).parse(any(ParseContext.class));
        ReflectionTestUtils.setField(service, "chatQueryParsers",
                Collections.singletonList(bypassParser));
        ReflectionTestUtils.setField(service, "parseResultProcessors", Collections.emptyList());
        when(agentService.getAgent(4)).thenReturn(new Agent());
        QueryResult executed = new QueryResult();
        executed.setQueryId(7L);
        executed.setQueryState(QueryState.SUCCESS);
        doAnswer(invocation -> executed).when(service).execute(any(ChatExecuteReq.class));

        QueryResult result = service.parseAndExecute(request());

        assertEquals(QueryState.SUCCESS, result.getQueryState());
        verify(manageService, never()).saveQueryResult(any(ChatExecuteReq.class),
                any(QueryResult.class));
        verify(service).execute(any(ChatExecuteReq.class));
    }

    @Test
    void returnsBlockedResultForNonDataQueryWithoutExecuting() {
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ChatParseResp parseResponse = new ChatParseResp(7L);
        parseResponse.setBizStatus(IntentDecision.BizStatus.NON_DATA_QUERY);
        parseResponse.setAgentIntro("我是数据查询助手");
        doAnswer(invocation -> parseResponse).when(executingService).parse(any(ChatParseReq.class));

        QueryResult result = executingService.parseAndExecute(request());

        assertEquals(QueryState.INVALID, result.getQueryState());
        assertEquals(IntentDecision.BizStatus.NON_DATA_QUERY, result.getBizStatus());
        assertEquals("我是数据查询助手", result.getAgentIntro());
        verify(executingService, never()).execute(any(ChatExecuteReq.class));
    }

    @Test
    void returnsBlockedResultForOutOfScopeQueryWithoutExecuting() {
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ChatParseResp parseResponse = new ChatParseResp(7L);
        parseResponse.setBizStatus(IntentDecision.BizStatus.OUT_OF_SCOPE);
        parseResponse.setDataScopeIntro("本助手支持的数据集：数据集 10、数据集 20");
        doAnswer(invocation -> parseResponse).when(executingService).parse(any(ChatParseReq.class));

        QueryResult result = executingService.parseAndExecute(request());

        assertEquals(QueryState.INVALID, result.getQueryState());
        assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE, result.getBizStatus());
        assertEquals("本助手支持的数据集：数据集 10、数据集 20", result.getDataScopeIntro());
        verify(executingService, never()).execute(any(ChatExecuteReq.class));
    }

    @Test
    void parseEndpointPersistsBlockedBusinessRejectionForHistoryReload() {
        ChatManageService manageService = mock(ChatManageService.class);
        AgentService agentService = mock(AgentService.class);
        ChatQueryServiceImpl parseService = new ChatQueryServiceImpl();
        ReflectionTestUtils.setField(parseService, "chatManageService", manageService);
        ReflectionTestUtils.setField(parseService, "agentService", agentService);
        ReflectionTestUtils.setField(parseService, "chatQueryParsers",
                Collections.singletonList(rejectionParser(IntentDecision.BizStatus.OUT_OF_SCOPE)));
        ReflectionTestUtils.setField(parseService, "parseResultProcessors", Collections.emptyList());
        when(agentService.getAgent(4)).thenReturn(new Agent());

        ChatParseResp response = parseService.parse(request());

        assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE, response.getBizStatus());
        // The frontend calls /parse and stops on a business rejection without calling /execute.
        ArgumentCaptor<ChatExecuteReq> saveReqCaptor = ArgumentCaptor.forClass(ChatExecuteReq.class);
        ArgumentCaptor<QueryResult> savedResultCaptor = ArgumentCaptor.forClass(QueryResult.class);
        verify(manageService).saveQueryResult(saveReqCaptor.capture(), savedResultCaptor.capture());
        ChatExecuteReq saveReq = saveReqCaptor.getValue();
        assertEquals(7L, saveReq.getQueryId());
        assertEquals(1, saveReq.getParseId());
        assertFalse(saveReq.isDecompositionChild());
        QueryResult saved = savedResultCaptor.getValue();
        assertEquals(response.getQueryId(), saved.getQueryId());
        assertEquals(QueryState.INVALID, saved.getQueryState());
        assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE, saved.getBizStatus());
        assertEquals("多数据集查询助手：支持跨数据集查询分析", saved.getAgentIntro());
        assertEquals("本助手支持的数据集：数据集 10、数据集 20", saved.getDataScopeIntro());
    }

    @Test
    void parseEndpointDoesNotPersistChildBusinessRejectionOverParentHistory() {
        ChatManageService manageService = mock(ChatManageService.class);
        AgentService agentService = mock(AgentService.class);
        ChatQueryServiceImpl parseService = new ChatQueryServiceImpl();
        ReflectionTestUtils.setField(parseService, "chatManageService", manageService);
        ReflectionTestUtils.setField(parseService, "agentService", agentService);
        ReflectionTestUtils.setField(parseService, "chatQueryParsers",
                Collections.singletonList(rejectionParser(IntentDecision.BizStatus.OUT_OF_SCOPE)));
        ReflectionTestUtils.setField(parseService, "parseResultProcessors", Collections.emptyList());
        when(agentService.getAgent(4)).thenReturn(new Agent());

        ChatParseReq childRequest = request();
        childRequest.setDecompositionChild(true);
        parseService.parse(childRequest);

        verify(manageService, never()).saveQueryResult(any(ChatExecuteReq.class), any(QueryResult.class));
    }

    private ChatQueryParser rejectionParser(IntentDecision.BizStatus bizStatus) {
        ChatQueryParser parser = mock(ChatQueryParser.class);
        when(parser.accept(any(ParseContext.class))).thenReturn(true);
        doAnswer(invocation -> {
            ParseContext context = invocation.getArgument(0);
            context.getResponse().setBizStatus(bizStatus);
            context.getResponse().setAgentIntro("多数据集查询助手：支持跨数据集查询分析");
            context.getResponse().setDataScopeIntro("本助手支持的数据集：数据集 10、数据集 20");
            return null;
        }).when(parser).parse(any(ParseContext.class));
        return parser;
    }

    @Test
    void dependentQueryRecordsStayHiddenAndDoNotWriteUserHistory() {
        ChatQueryDOMapper mapper = mock(ChatQueryDOMapper.class);
        ChatQueryRepositoryImpl repository = new ChatQueryRepositoryImpl();
        ReflectionTestUtils.setField(repository, "chatQueryDOMapper", mapper);
        ChatParseReq child = ChatParseReq.builder().queryText("child").chatId(3).agentId(4)
                .user(User.get(1L, "user")).decompositionChild(true).build();
        repository.createChatQuery(child);
        ArgumentCaptor<ChatQueryDO> inserted = ArgumentCaptor.forClass(ChatQueryDO.class);
        verify(mapper).insert(inserted.capture());
        assertEquals(0, inserted.getValue().getQueryState());
        assertFalse(new QueryRecommendProcessor().accept(new ParseContext(child, null)));

        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = new ChatQueryServiceImpl();
        ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
        ChatExecuteReq execute = new ChatExecuteReq();
        execute.setParseId(1);
        execute.setDecompositionChild(true);
        executingService.saveQueryResult(execute, new QueryResult());
        verify(manageService, never()).saveQueryResult(any(), any());
    }

    @Test
    void normalizesSimilarDatasetsWithoutChangingSource() throws Exception {
        DataSetSchema schema = new DataSetSchema();
        SchemaElement dataSet = SchemaElement.builder().id(10L).name("访问")
                .description("访问统计").build();
        SchemaElement metric = SchemaElement.builder().id(20L).name("人数").build();
        SchemaElement dimension = SchemaElement.builder().id(30L).name("页面")
                .dataSetId(99L).dataSetName("其他").type(SchemaElementType.DIMENSION).build();
        schema.setDataSet(dataSet);
        schema.setDatabaseType("internal");
        schema.setMetrics(new LinkedHashSet<>(Arrays.asList(metric, null)));
        schema.setDimensions(new LinkedHashSet<>(Collections.singletonList(dimension)));
        DataSetSchema emptySchema = new DataSetSchema();
        emptySchema.setMetrics(null);
        emptySchema.setDimensions(null);

        List<DataSetSchema> result =
                service.normalizeSimilarDataSets(Arrays.asList(null, schema, emptySchema));
        assertEquals(2, result.size());
        DataSetSchema normalized = result.get(0);
        assertEquals(10L, normalized.getDataSet().getDataSetId());
        assertEquals("访问", normalized.getDataSet().getDataSetName());
        assertEquals(SchemaElementType.DATASET, normalized.getDataSet().getType());
        SchemaElement normalizedMetric = normalized.getMetrics().iterator().next();
        assertEquals(10L, normalizedMetric.getDataSetId());
        assertEquals("访问", normalizedMetric.getDataSetName());
        assertEquals(SchemaElementType.METRIC, normalizedMetric.getType());
        assertEquals(99L, normalized.getDimensions().iterator().next().getDataSetId());
        assertEquals("其他", normalized.getDimensions().iterator().next().getDataSetName());
        assertEquals(SchemaElementType.DIMENSION, normalized.getDimensions().iterator().next().getType());
        assertNull(dataSet.getDataSetId());
        assertNull(metric.getType());

        JsonNode json = new ObjectMapper().valueToTree(result);
        assertEquals("访问统计", json.get(0).get("dataSet").get("description").asText());
        assertEquals("METRIC", json.get(0).get("metrics").get(0).get("type").asText());
        assertTrue(json.get(0).get("databaseType").isNull());
        assertTrue(json.get(1).get("dataSet").isNull());
        assertTrue(json.get(1).get("metrics").isEmpty());
        assertTrue(json.get(1).get("dimensions").isEmpty());
    }

    @Test
    void reportsMultipleUpstreamRowsWithoutExecutingAnIncompleteDependency() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ThreadPoolExecutor executor = executor();
        try {
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);
            ChatParseReq request = request();
            storedQuery(manageService, request);
            SemanticParseInfo parse = parse(1, 1, 10L);
            SubQuestion dependent = dependentQuestion();
            parse.getProperties().put("pendingSubQuestions", Collections.singletonList(dependent));
            parse.getProperties().put("subQuestionGroups", Arrays.asList(
                    group(1, 10L, SubQuestionGroup.GroupStatus.SUCCEEDED),
                    group(2, 20L, SubQuestionGroup.GroupStatus.PENDING)));
            when(manageService.getParseInfos(7L)).thenReturn(Collections.singletonList(parse));
            doAnswer(invocation -> {
                QueryResult result = new QueryResult();
                result.setQueryState(QueryState.SUCCESS);
                result.setChatContext(parse);
                result.setQueryResults(Arrays.asList(Collections.singletonMap("page", "one"),
                        Collections.singletonMap("page", "two")));
                return result;
            }).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals("PARTIAL", result.getDecompositionStatus());
            assertEquals(1, result.getRelatedResults().size());
            assertEquals(QueryState.INVALID, result.getRelatedResults().get(0).getQueryState());
            assertTrue(result.getRelatedResults().get(0).getErrorMsg().contains("multiple rows"));
            verify(executingService, never()).parse(any(ChatParseReq.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void reportsDependencyDepthLimitInsteadOfSilentlyDroppingTheBranch() {
        SemanticParseInfo parse = parse(1, 1, 10L);
        parse.getProperties().put("pendingSubQuestions",
                Collections.singletonList(dependentQuestion()));
        QueryResult upstream = result(Collections.singletonMap("page", "home"));
        upstream.setChatContext(parse);

        List<QueryResult> results = ReflectionTestUtils.invokeMethod(service,
                "executePendingSubQuestions", request(), upstream, 2);

        assertEquals(1, results.size());
        assertEquals(QueryState.INVALID, results.get(0).getQueryState());
        assertTrue(results.get(0).getErrorMsg().contains("depth"));
    }

    @Test
    void dependentQueryUsesStoredFiltersInsteadOfExecutionRequestFilters() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ThreadPoolExecutor executor = executor();
        try {
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);
            ChatParseReq request = request();
            request.setQueryFilters(filters("changed"));
            storedQuery(manageService, request);
            SemanticParseInfo parse = parse(1, 1, 10L);
            SubQuestion dependent = dependentQuestion();
            dependent.setQueryFilters(filters("stored"));
            parse.getProperties().put("pendingSubQuestions", Collections.singletonList(dependent));
            parse.getProperties().put("subQuestionGroups", Arrays.asList(
                    group(1, 10L, SubQuestionGroup.GroupStatus.SUCCEEDED),
                    group(2, 20L, SubQuestionGroup.GroupStatus.PENDING)));
            when(manageService.getParseInfos(7L)).thenReturn(Collections.singletonList(parse));
            AtomicReference<ChatParseReq> childRequest = new AtomicReference<>();
            doAnswer(invocation -> {
                ChatParseReq child = invocation.getArgument(0);
                childRequest.set(child);
                com.tencent.supersonic.chat.api.pojo.response.ChatParseResp response =
                        new com.tencent.supersonic.chat.api.pojo.response.ChatParseResp(8L);
                response.getSelectedParses().add(parse(1, 2, 20L));
                return response;
            }).when(executingService).parse(any(ChatParseReq.class));
            doAnswer(invocation -> {
                ChatExecuteReq execute = invocation.getArgument(0);
                QueryResult result = new QueryResult();
                result.setQueryState(QueryState.SUCCESS);
                if (execute.getQueryId().equals(7L)) {
                    result.setChatContext(parse);
                    result.setQueryResults(Collections.singletonList(
                            Collections.singletonMap("page", "home")));
                } else {
                    assertTrue(execute.isDecompositionChild());
                }
                return result;
            }).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals("stored", childRequest.get().getQueryFilters().getFilters().get(0).getName());
            assertTrue(childRequest.get().isDecompositionChild());
            assertEquals("SUCCEEDED", result.getDecompositionStatus());
            assertEquals(2, result.getRelatedResults().get(0).getSubQuestionId());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentDecomposedSubQuestionsMarkChildAndUpdateContextOnce() {
        ChatManageService manageService = mock(ChatManageService.class);
        ChatContextService contextService = mock(ChatContextService.class);
        ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        try {
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatContextService", contextService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);
            ChatParseReq request = request();
            storedQuery(manageService, request);
            ChatContext chatContext = new ChatContext();
            chatContext.setChatId(request.getChatId());
            when(contextService.getOrCreateContext(request.getChatId())).thenReturn(chatContext);

            SubQuestionGroup first = group(1, 2L, SubQuestionGroup.GroupStatus.SUCCEEDED);
            SubQuestionGroup second = group(2, 3L, SubQuestionGroup.GroupStatus.SUCCEEDED);
            SubQuestionGroup third = group(3, 1L, SubQuestionGroup.GroupStatus.SUCCEEDED);
            SemanticParseInfo firstParse = parse(1, 1, 2L);
            SemanticParseInfo secondParse = parse(2, 2, 3L);
            SemanticParseInfo thirdParse = parse(3, 3, 1L);
            firstParse.getProperties().put("subQuestionGroups", Arrays.asList(first, second, third));
            when(manageService.getParseInfos(7L))
                    .thenReturn(Arrays.asList(firstParse, secondParse, thirdParse));

            CyclicBarrier barrier = new CyclicBarrier(3);
            doAnswer(invocation -> {
                ChatExecuteReq executeReq = invocation.getArgument(0);
                assertTrue(executeReq.isDecompositionChild());
                barrier.await(5, TimeUnit.SECONDS);
                QueryResult result = new QueryResult();
                result.setQueryState(QueryState.SUCCESS);
                result.setTextResult("parse-" + executeReq.getParseId());
                result.setChatContext(parse(executeReq.getParseId(), executeReq.getParseId(),
                        (long) executeReq.getParseId()));
                return result;
            }).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals("SUCCEEDED", result.getDecompositionStatus());
            assertEquals(1, result.getSubQuestionId());
            assertEquals(2, result.getRelatedResults().size());
            assertEquals(2, result.getRelatedResults().get(0).getSubQuestionId());
            assertEquals(3, result.getRelatedResults().get(1).getSubQuestionId());
            verify(contextService, times(1)).updateContext(chatContext);
            verify(manageService, times(1)).saveQueryResult(any(ChatExecuteReq.class), any(QueryResult.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void parseRejectsOutOfScopeDataSetIdBeforeCreatingChatQuery() {
        ChatQueryServiceImpl parseService = new ChatQueryServiceImpl();
        AgentService agentService = mock(AgentService.class);
        ChatManageService manageService = mock(ChatManageService.class);
        ReflectionTestUtils.setField(parseService, "agentService", agentService);
        ReflectionTestUtils.setField(parseService, "chatManageService", manageService);

        Agent agent = new Agent();
        agent.setId(4);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        when(agentService.getAgent(4)).thenReturn(agent);

        ChatParseReq req = ChatParseReq.builder()
                .queryText("查询今年收入")
                .chatId(3)
                .agentId(4)
                .dataSetId(99L)
                .user(User.get(1L, "user"))
                .build();

        assertThrows(InvalidArgumentException.class, () -> parseService.parse(req));
        verify(manageService, never()).createChatQuery(any(ChatParseReq.class));
    }

    @Test
    void executeDecomposedReturnsPartialResultWithOutOfScopeGroupAndPreservesWarning() {
        ThreadPoolExecutor executor = executor();
        try {
            ChatQueryServiceImpl executingService = spy(new ChatQueryServiceImpl());
            ChatManageService manageService = mock(ChatManageService.class);
            ChatContextService contextService = mock(ChatContextService.class);
            ReflectionTestUtils.setField(executingService, "chatManageService", manageService);
            ReflectionTestUtils.setField(executingService, "chatContextService", contextService);
            ReflectionTestUtils.setField(executingService, "chatExecutor", executor);

            ChatParseReq request = request();
            storedQuery(manageService, request);

            SubQuestionGroup supportedGroup = group(1, 2L, SubQuestionGroup.GroupStatus.SUCCEEDED);
            supportedGroup.setRewrittenQuestion("查询利润指标的同比增长率数据");
            SubQuestionGroup outOfScopeGroup = new SubQuestionGroup();
            outOfScopeGroup.setSubQuestionId(2);
            outOfScopeGroup.setDataSetId(null);
            outOfScopeGroup.setRewrittenQuestion("查询用户留存率指标数据");
            outOfScopeGroup.setStatus(SubQuestionGroup.GroupStatus.FAILED);
            outOfScopeGroup.setErrorMsg("超出数据范围：当前助手的数据集中未找到与「用户留存率」相关的数据，无法查询该部分。");

            SemanticParseInfo parse1 = parse(1, 1, 2L);
            parse1.getProperties().put("subQuestionGroups",
                    Arrays.asList(supportedGroup, outOfScopeGroup));
            parse1.getProperties().put("decompositionWarning",
                    "部分需求超出当前数据范围，已拆解并仅查询可覆盖部分，未覆盖需求见下方说明。");
            parse1.getProperties().put("bizStatus", "PARTIAL");
            when(manageService.getParseInfos(7L)).thenReturn(Collections.singletonList(parse1));
            ChatContext chatContext = new ChatContext();
            when(contextService.getOrCreateContext(3)).thenReturn(chatContext);

            QueryResult ok = new QueryResult();
            ok.setQueryState(QueryState.SUCCESS);
            ok.setChatContext(parse1);
            doAnswer(invocation -> ok).when(executingService).execute(any(ChatExecuteReq.class));

            QueryResult result = executingService.executeDecomposed(request);

            assertEquals("PARTIAL", result.getDecompositionStatus());
            assertEquals(IntentDecision.BizStatus.PARTIAL, result.getBizStatus());
            assertEquals("部分需求超出当前数据范围，已拆解并仅查询可覆盖部分，未覆盖需求见下方说明。",
                    result.getDecompositionWarning());
            assertEquals(1, result.getSubQuestionId());
            assertEquals(QueryState.SUCCESS, result.getQueryState());
            assertEquals(1, result.getRelatedResults().size());
            QueryResult outOfScopeResult = result.getRelatedResults().get(0);
            assertEquals(2, outOfScopeResult.getSubQuestionId());
            assertNull(outOfScopeResult.getSubQuestionDataSetId());
            assertEquals(QueryState.INVALID, outOfScopeResult.getQueryState());
            assertTrue(outOfScopeResult.getErrorMsg().contains("超出数据范围"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void activeClarificationPersistsAndShortCircuitsParseAndExecute() {
        ChatQueryServiceImpl spyService = spy(new ChatQueryServiceImpl());
        ChatManageService manageService = mock(ChatManageService.class);
        AgentService agentService = mock(AgentService.class);
        ReflectionTestUtils.setField(spyService, "chatManageService", manageService);
        ReflectionTestUtils.setField(spyService, "agentService", agentService);
        ReflectionTestUtils.setField(spyService, "chatQueryParsers", Collections.singletonList(
                new ChatQueryParser() {
                    @Override
                    public boolean accept(ParseContext parseContext) {
                        return true;
                    }

                    @Override
                    public void parse(ParseContext parseContext) {
                        IntentDecision.ClarificationOption opt1 = new IntentDecision.ClarificationOption();
                        opt1.setLabel("销售金额");
                        opt1.setValue("查询上个月的销售金额");
                        IntentDecision.ClarificationOption opt2 = new IntentDecision.ClarificationOption();
                        opt2.setLabel("销售数量");
                        opt2.setValue("查询上个月的销售数量");
                        IntentDecision.ClarificationInfo clar = new IntentDecision.ClarificationInfo();
                        clar.setAmbiguityType("METRIC_CONFLICT");
                        clar.setQuestion("您指销售金额还是销售数量？");
                        clar.setOptions(Arrays.asList(opt1, opt2));
                        clar.setOriginalQuestion("上个月的销售额");
                        parseContext.getResponse().setBizStatus(IntentDecision.BizStatus.NEED_CLARIFICATION);
                        parseContext.getResponse().setClarification(clar);
                        parseContext.getResponse().setState(ParseResp.ParseState.COMPLETED);
                    }
                }));
        ReflectionTestUtils.setField(spyService, "parseResultProcessors", Collections.emptyList());

        Agent agent = new Agent();
        agent.setId(4);
        when(agentService.getAgent(4)).thenReturn(agent);
        when(manageService.createChatQuery(any(ChatParseReq.class))).thenReturn(77L);

        ChatParseReq req = ChatParseReq.builder()
                .queryText("上个月的销售额").chatId(3).agentId(4).user(User.get(1L, "user")).build();

        QueryResult result = spyService.parseAndExecute(req);

        assertNotNull(result);
        assertEquals(IntentDecision.BizStatus.NEED_CLARIFICATION, result.getBizStatus());
        assertEquals(QueryState.INVALID, result.getQueryState());
        assertNotNull(result.getClarification());
        assertEquals("您指销售金额还是销售数量？", result.getTextResult());
        assertEquals(2, result.getClarification().getOptions().size());
        verify(spyService, never()).execute(any(ChatExecuteReq.class));
        verify(manageService, times(1)).saveQueryResult(any(ChatExecuteReq.class),
                any(QueryResult.class));
    }

    @Test
    void passiveNeedClarificationWithoutPayloadDoesNotPersistAsBlocked() {
        ChatQueryServiceImpl spyService = spy(new ChatQueryServiceImpl());
        ChatManageService manageService = mock(ChatManageService.class);
        AgentService agentService = mock(AgentService.class);
        ReflectionTestUtils.setField(spyService, "chatManageService", manageService);
        ReflectionTestUtils.setField(spyService, "agentService", agentService);
        ReflectionTestUtils.setField(spyService, "chatQueryParsers", Collections.singletonList(
                new ChatQueryParser() {
                    @Override
                    public boolean accept(ParseContext parseContext) {
                        return true;
                    }

                    @Override
                    public void parse(ParseContext parseContext) {
                        parseContext.getResponse().setBizStatus(IntentDecision.BizStatus.NEED_CLARIFICATION);
                        parseContext.getResponse().setState(ParseResp.ParseState.COMPLETED);
                    }
                }));
        ReflectionTestUtils.setField(spyService, "parseResultProcessors", Collections.emptyList());

        Agent agent = new Agent();
        agent.setId(4);
        when(agentService.getAgent(4)).thenReturn(agent);
        when(manageService.createChatQuery(any(ChatParseReq.class))).thenReturn(78L);

        ChatParseReq req = ChatParseReq.builder()
                .queryText("按部门呢").chatId(3).agentId(4).user(User.get(1L, "user")).build();

        ChatParseResp resp = spyService.parse(req);
        assertEquals(IntentDecision.BizStatus.NEED_CLARIFICATION, resp.getBizStatus());
        assertNull(resp.getClarification());
        verify(manageService, never()).saveQueryResult(any(ChatExecuteReq.class),
                any(QueryResult.class));
    }

    private SubQuestion dependentQuestion() {
        SubQuestion subQuestion = new SubQuestion();
        subQuestion.setId(2);
        subQuestion.setDataSetId(20L);
        subQuestion.setDependsOn(1);
        subQuestion.setDependencySlot("page");
        subQuestion.setRewrittenQuestion("查询 {{slot}}");
        return subQuestion;
    }

    private QueryFilters filters(String name) {
        QueryFilter filter = new QueryFilter();
        filter.setName(name);
        QueryFilters filters = new QueryFilters();
        filters.setFilters(Collections.singletonList(filter));
        return filters;
    }

    private QueryResult result(Map<String, Object> row) {
        QueryResult result = new QueryResult();
        result.setQueryResults(Collections.singletonList(row));
        return result;
    }

    private ThreadPoolExecutor executor() {
        return new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    }

    private ChatParseReq request() {
        return ChatParseReq.builder().queryId(7L).queryText("question").chatId(3)
                .agentId(4).user(User.get(1L, "user")).build();
    }

    private void storedQuery(ChatManageService manageService, ChatParseReq request) {
        ChatQueryDO stored = new ChatQueryDO();
        stored.setUserName(request.getUser().getName());
        stored.setChatId(request.getChatId().longValue());
        stored.setAgentId(request.getAgentId());
        stored.setQueryText(request.getQueryText());
        when(manageService.getChatQueryDO(7L)).thenReturn(stored);
    }

    private SubQuestionGroup group(int id, long dataSetId, SubQuestionGroup.GroupStatus status) {
        SubQuestionGroup group = new SubQuestionGroup();
        group.setSubQuestionId(id);
        group.setDataSetId(dataSetId);
        group.setRewrittenQuestion("question " + id);
        group.setStatus(status);
        return group;
    }

    private SemanticParseInfo parse(int parseId, int subQuestionId, long dataSetId) {
        SemanticParseInfo parse = new SemanticParseInfo();
        parse.setId(parseId);
        parse.setDataSet(SchemaElement.builder().dataSetId(dataSetId).build());
        parse.getProperties().put("subQuestionId", subQuestionId);
        return parse;
    }
}
