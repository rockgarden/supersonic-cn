package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.QueryPlan;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.executor.PlainTextExecutor;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.slf4j.MDC;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueryPlannerTest {
    @Test
    void childRequestsSkipBothPlanningSteps() {
        AtomicInteger calls = new AtomicInteger();
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").decompositionChild(true).build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> { calls.incrementAndGet(); return false; },
                c -> { calls.incrementAndGet(); return false; }).plan(context);
        assertEquals(QueryPlan.PlanType.SKIPPED, plan.getType());
        assertEquals(0, calls.get());
    }

    @Test
    void returnsPreparedSubquestionsWithoutExecutingThem() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        SubQuestion subQuestion = new SubQuestion();
        subQuestion.setId(1);
        QueryNLReq request = new QueryNLReq();
        QueryPlan plan = new QueryPlanner(c -> false, c -> {
            c.setPlannedSubQuestions(Collections.singletonList(subQuestion));
            c.setPlannedQueryRequest(request);
            return true;
        }).plan(context);
        assertEquals(QueryPlan.PlanType.MULTI_STEP, plan.getType());
        assertSame(request, plan.getQueryRequest());
        assertSame(subQuestion, plan.getSubQuestions().get(0));
        assertFalse(context.isCollectSubQuestions());
    }

    @Test
    void interceptedIntentStopsBeforeDecomposition() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("hello").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> {
            c.getResponse().setBizStatus(IntentDecision.BizStatus.NON_DATA_QUERY);
            return true;
        }, c -> { throw new AssertionError("decomposition must not run"); }).plan(context);
        assertTrue(plan.isIntercepted());
        assertEquals(QueryPlan.PlanType.NON_DATA_QUERY, plan.getType());
    }

    @Test
    void distinguishesConfirmedSingleStepFromFallback() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> false, c -> {
            c.setSingleStep(true);
            return false;
        }).plan(context);
        assertEquals(QueryPlan.PlanType.SINGLE_STEP, plan.getType());
    }

    @Test
    void doesNotPlanTheSameContextTwice() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        AtomicInteger calls = new AtomicInteger();
        QueryPlanner planner = new QueryPlanner(c -> { calls.incrementAndGet(); return false; },
                c -> { calls.incrementAndGet(); return false; });
        planner.plan(context);
        assertEquals(QueryPlan.PlanType.SKIPPED, planner.plan(context).getType());
        assertEquals(2, calls.get());
    }

    @Test
    void plannerInheritsModelButRespectsExplicitPromptOverride() {
        ChatModelConfig model = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).build();
        ChatApp main = ChatApp.builder().enable(true).chatModelId(7).chatModelConfig(model).build();
        ChatApp intent = ChatApp.builder().enable(true).prompt("custom {{question}}").build();
        Map<String, ChatApp> config = new HashMap<>();
        config.put(QueryNLReq.APP_KEY_QUERY_PLANNER, main);
        config.put(QueryNLReq.APP_KEY_INTENT_ANALYSIS, intent);
        Agent agent = new Agent();
        agent.setChatAppConfig(config);
        ChatApp effective = QueryPlanner.resolveStepApp(agent, QueryNLReq.APP_KEY_INTENT_ANALYSIS);
        assertEquals(7, effective.getChatModelId());
        assertSame(model, effective.getChatModelConfig());
        assertEquals("custom {{question}}", effective.getPrompt());
        main.setEnable(false);
        assertSame(intent, QueryPlanner.resolveStepApp(agent, QueryNLReq.APP_KEY_INTENT_ANALYSIS));
    }

    @Test
    void preservesBlockedTrueWhenDecompositionRejectsAfterNonBlockedIntent() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("question").build(), new ChatParseResp(1L));
        context.setAgentEnabled(true);
        QueryPlan plan = new QueryPlanner(c -> {
            IntentDecision.IntentAnalysisResult intentResult =
                    new IntentDecision.IntentAnalysisResult();
            intentResult.setIntent(IntentDecision.IntentType.DATA_QUERY);
            intentResult.setBlocked(false);
            c.setIntentResult(intentResult);
            return false;
        }, c -> {
            c.getResponse().setBizStatus(IntentDecision.BizStatus.OUT_OF_SCOPE);
            return true;
        }).plan(context);
        assertEquals(QueryPlan.PlanType.OUT_OF_SCOPE, plan.getType());
        assertTrue(plan.isIntercepted());
        assertTrue(plan.isBlocked());
        assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE, plan.getDetectedBizStatus());
    }

    @Test
    void intentMapCacheValidatesBothQueryTextAndAuthorizedDataSetIds() {
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("查营收").build(), new ChatParseResp(1L));
        MapResp mapResp = new MapResp("查营收", new SchemaMapInfo(), Collections.emptyList());
        context.cacheIntentMap(mapResp, "查营收", new HashSet<>(Arrays.asList(10L, 20L)));
        assertTrue(context.matchesIntentMapCache("查营收", new HashSet<>(Arrays.asList(20L, 10L))));
        assertFalse(context.matchesIntentMapCache("查利润", new HashSet<>(Arrays.asList(10L, 20L))));
        assertFalse(context.matchesIntentMapCache("查营收", Collections.singleton(10L)));
    }

    @Test
    void necessityStepHonorsExplicitModelOverrideInLegacyMode() {
        ChatModelConfig decomposeModel = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("decompose-model").timeOut(10L).build();
        ChatModelConfig necessityModel = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("necessity-model").timeOut(10L).build();
        Map<String, ChatApp> config = new HashMap<>();
        config.put(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE, ChatApp.builder().enable(true)
                .chatModelId(1).chatModelConfig(decomposeModel).build());
        config.put(NL2SQLParser.APP_KEY_DECOMPOSE_NECESSITY, ChatApp.builder().enable(true)
                .chatModelId(2).chatModelConfig(necessityModel).build());
        Agent agent = new Agent();
        agent.setChatAppConfig(config);
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("查营收").build(), new ChatParseResp(1L));
        context.setAgent(agent);

        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(10L);
        candidate.setDataSetName("企业");
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);

        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from("{\"needs_decompose\":false}")));
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenAnswer(invocation -> {
                        ChatModelConfig actual = invocation.getArgument(0);
                        assertEquals("necessity-model", actual.getModelName());
                        return mockModel;
                    });
            boolean need = QueryPlanner.checkDecomposeNecessity(new NL2SQLParser(), context,
                    config.get(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE), decomposeModel, "查营收",
                    Collections.singletonList(candidate));
            assertFalse(need);
        }
    }

    @Test
    void boundedModelConfigCapsTimeoutAndRetriesWithoutMutatingSource() {
        ChatModelConfig source = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(60L).maxRetries(3).build();

        ChatModelConfig bounded = QueryPlanner.boundedModelConfig(source, 30L);

        assertNotNull(bounded);
        assertEquals(30L, bounded.getTimeOut());
        assertEquals(2, bounded.getMaxRetries());
        assertEquals(60L, source.getTimeOut());
        assertEquals(3, source.getMaxRetries());

        ChatModelConfig singleAttempt = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(10L).maxRetries(1).build();
        ChatModelConfig boundedSingle = QueryPlanner.boundedModelConfig(singleAttempt, 30L);
        assertNotNull(boundedSingle);
        assertEquals(10L, boundedSingle.getTimeOut());
        assertEquals(1, boundedSingle.getMaxRetries());

        ChatModelConfig nullRetries = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(60L).maxRetries(null).build();
        ChatModelConfig boundedNullRetries = QueryPlanner.boundedModelConfig(nullRetries, 30L);
        assertNotNull(boundedNullRetries);
        assertEquals(2, boundedNullRetries.getMaxRetries());
    }

    @Test
    void intentAnalysisAppliesConfiguredTimeoutAndRetryCap() {
        ChatModelConfig source = ChatModelConfig.builder().provider("OPEN_AI")
                .baseUrl("http://localhost").modelName("model").timeOut(60L).maxRetries(3).build();
        ChatApp plannerApp = ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(source).intercept(true).build();
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER, plannerApp));
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("你好").queryId(1L).build(), new ChatParseResp(1L));
        context.setAgent(agent);
        context.setAgentEnabled(true);

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS))
                .thenReturn("25");
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from("{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"问候\"}")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenAnswer(invocation -> {
                        ChatModelConfig actual = invocation.getArgument(0);
                        assertEquals(25L, actual.getTimeOut());
                        assertEquals(2, actual.getMaxRetries());
                        return mockModel;
                    });
            boolean blocked = QueryPlanner.executeIntentAnalysis(new NL2SQLParser(), context);
            assertTrue(blocked);
            assertEquals(IntentDecision.BizStatus.NON_DATA_QUERY,
                    context.getResponse().getBizStatus());
        }
    }

    @Test
    void resolveIntentAnalysisTimeoutSecondsFallsBackOnInvalidConfig() {
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS))
                .thenReturn("not-a-number");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            assertEquals(NL2SQLParser.MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS,
                    QueryPlanner.resolveIntentAnalysisTimeoutSeconds());
        }
    }

    @Test
    void shouldShortCircuitNecessityCoversMultipleQuestionsDisjointAndSharedDataSets() {
        assertTrue(QueryPlanner.shouldShortCircuitNecessity("问题一？问题二？", null));

        IntentDecision.IntentAnalysisResult disjoint = new IntentDecision.IntentAnalysisResult();
        IntentDecision.RequirementCoverage cov1 = new IntentDecision.RequirementCoverage();
        cov1.setState(IntentDecision.CoverageState.SUPPORTED);
        cov1.setSupportedDataSetIds(Collections.singletonList(1L));
        IntentDecision.RequirementCoverage cov2 = new IntentDecision.RequirementCoverage();
        cov2.setState(IntentDecision.CoverageState.SUPPORTED);
        cov2.setSupportedDataSetIds(Collections.singletonList(2L));
        disjoint.setCoverages(Arrays.asList(cov1, cov2));
        assertTrue(QueryPlanner.shouldShortCircuitNecessity("同时查利润和歌手数", disjoint));

        IntentDecision.IntentAnalysisResult shared = new IntentDecision.IntentAnalysisResult();
        IntentDecision.RequirementCoverage s1 = new IntentDecision.RequirementCoverage();
        s1.setState(IntentDecision.CoverageState.SUPPORTED);
        s1.setSupportedDataSetIds(Arrays.asList(2L, 3L));
        IntentDecision.RequirementCoverage s2 = new IntentDecision.RequirementCoverage();
        s2.setState(IntentDecision.CoverageState.SUPPORTED);
        s2.setSupportedDataSetIds(Collections.singletonList(2L));
        shared.setCoverages(Arrays.asList(s1, s2));
        assertFalse(QueryPlanner.shouldShortCircuitNecessity("对比利润和营收", shared));

        disjoint.setUncertain(true);
        assertFalse(QueryPlanner.shouldShortCircuitNecessity("同时查利润和歌手数", disjoint));
    }

    @Test
    void evaluateMultiRequirementCoverageRunsInParallelWithSkipEmbeddingAndMdcPropagation() {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean("plannerExecutor", Executor.class))
                    .thenReturn(pool);

            CountDownLatch allStarted = new CountDownLatch(3);
            Set<String> observedTraceIds = ConcurrentHashMap.newKeySet();
            List<Boolean> skipFlags = Collections.synchronizedList(new java.util.ArrayList<>());

            ChatLayerService chatLayerService = mock(ChatLayerService.class);
            when(chatLayerService.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
                QueryNLReq req = invocation.getArgument(0);
                skipFlags.add(req.isSkipEmbeddingMapper());
                String trace = MDC.get("traceId");
                if (trace != null) {
                    observedTraceIds.add(trace);
                }
                allStarted.countDown();
                assertTrue(allStarted.await(3, TimeUnit.SECONDS),
                        "All 3 requirement map calls should run concurrently");
                long dsId = req.getQueryText().contains("利润") ? 2L
                        : req.getQueryText().contains("歌手") ? 3L : 1L;
                DataSetCandidateInfo c = new DataSetCandidateInfo();
                c.setDataSetId(dsId);
                c.setDataSetName("ds-" + dsId);
                c.setScore(95.0);
                DataSetSchema schema = new DataSetSchema();
                schema.setDataSet(SchemaElement.builder().id(dsId).dataSetId(dsId)
                        .name("ds-" + dsId).build());
                c.setDataSetSchema(schema);
                return new MapResp(req.getQueryText(), new SchemaMapInfo(),
                        Collections.singletonList(c));
            });

            IntentDecision.IntentAnalysisResult intent = new IntentDecision.IntentAnalysisResult();
            intent.setIntent(IntentDecision.IntentType.DATA_QUERY);
            IntentDecision.Requirement r1 = new IntentDecision.Requirement();
            r1.setId(1);
            r1.setDescription("查询利润");
            IntentDecision.Requirement r2 = new IntentDecision.Requirement();
            r2.setId(2);
            r2.setDescription("统计歌手数");
            IntentDecision.Requirement r3 = new IntentDecision.Requirement();
            r3.setId(3);
            r3.setDescription("查询部门");
            intent.setRequirements(Arrays.asList(r1, r2, r3));

            QueryNLReq queryNLReq = new QueryNLReq();
            queryNLReq.setQueryText("查利润？查歌手数？查部门？");
            queryNLReq.setAgentEnabled(true);
            queryNLReq.setDataSetIds(new HashSet<>(Arrays.asList(1L, 2L, 3L)));

            ParseContext parseContext = new ParseContext(
                    ChatParseReq.builder().queryText(queryNLReq.getQueryText()).build(),
                    new ChatParseResp(1L));

            MDC.put("traceId", "trace-parallel-001");
            try {
                QueryPlanner.evaluateMultiRequirementCoverage(new NL2SQLParser(), parseContext,
                        queryNLReq, queryNLReq.getDataSetIds(), intent, chatLayerService);
            } finally {
                MDC.remove("traceId");
            }

            assertEquals(3, intent.getCoverages().size());
            assertEquals(Collections.singletonList(2L),
                    intent.getCoverages().get(0).getSupportedDataSetIds());
            assertEquals(Collections.singletonList(3L),
                    intent.getCoverages().get(1).getSupportedDataSetIds());
            assertEquals(Collections.singletonList(1L),
                    intent.getCoverages().get(2).getSupportedDataSetIds());
            assertEquals(Arrays.asList(true, true, true), skipFlags);
            assertEquals(Collections.singleton("trace-parallel-001"), observedTraceIds);
            assertTrue(parseContext.getIntentMapResp().isLightweightRouting());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void resolveSubQuestionMaxConcurrencyReadsConfigAndFallsBackOnInvalidValues() {
        ParserConfig parserConfig = mock(ParserConfig.class);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);

            when(parserConfig.getParameterValue(ParserConfig.SUBQUESTION_MAX_CONCURRENCY))
                    .thenReturn("2");
            assertEquals(2, QueryPlanner.resolveSubQuestionMaxConcurrency());

            when(parserConfig.getParameterValue(ParserConfig.SUBQUESTION_MAX_CONCURRENCY))
                    .thenReturn("0");
            assertEquals(QueryPlanner.DEFAULT_SUBQUESTION_MAX_CONCURRENCY,
                    QueryPlanner.resolveSubQuestionMaxConcurrency());

            when(parserConfig.getParameterValue(ParserConfig.SUBQUESTION_MAX_CONCURRENCY))
                    .thenReturn("invalid");
            assertEquals(QueryPlanner.DEFAULT_SUBQUESTION_MAX_CONCURRENCY,
                    QueryPlanner.resolveSubQuestionMaxConcurrency());
        }
    }

    @Test
    void runWithConcurrencyStrictlyCapsInFlightTasksAndPreservesOrder() {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            AtomicInteger active = new AtomicInteger(0);
            AtomicInteger maxObserved = new AtomicInteger(0);
            CountDownLatch twoConcurrent = new CountDownLatch(2);
            List<java.util.function.Supplier<Integer>> tasks = new java.util.ArrayList<>();
            for (int i = 0; i < 5; i++) {
                final int index = i;
                tasks.add(() -> {
                    int current = active.incrementAndGet();
                    maxObserved.accumulateAndGet(current, Math::max);
                    try {
                        twoConcurrent.countDown();
                        twoConcurrent.await(2, TimeUnit.SECONDS);
                        Thread.sleep(20);
                        return index * 10;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    } finally {
                        active.decrementAndGet();
                    }
                });
            }

            List<Integer> bounded = QueryPlanner.runWithConcurrency(tasks, pool, 2);
            assertEquals(Arrays.asList(0, 10, 20, 30, 40), bounded);
            assertEquals(2, maxObserved.get());

            // maxConcurrency = 1 时严格串行执行，最大并发数必为 1
            AtomicInteger serialMax = new AtomicInteger(0);
            AtomicInteger serialActive = new AtomicInteger(0);
            List<java.util.function.Supplier<Integer>> serialTasks = new java.util.ArrayList<>();
            for (int i = 0; i < 3; i++) {
                final int index = i;
                serialTasks.add(() -> {
                    int current = serialActive.incrementAndGet();
                    serialMax.accumulateAndGet(current, Math::max);
                    try {
                        return index + 1;
                    } finally {
                        serialActive.decrementAndGet();
                    }
                });
            }
            List<Integer> serialResults = QueryPlanner.runWithConcurrency(serialTasks, pool, 1);
            assertEquals(Arrays.asList(1, 2, 3), serialResults);
            assertEquals(1, serialMax.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nonDataQueryRoutesToPlainTextWhenSmallTalkEnabledWithZeroSchemaRecall() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("test").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(PlainTextExecutor.APP_KEY, ChatApp.builder()
                .enable(true).chatModelId(2).chatModelConfig(modelConfig).build());
        Agent agent = new Agent();
        agent.setId(1);
        agent.setName("经营助手");
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(apps);

        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("你能查哪些数据？").queryId(101L).build(),
                new ChatParseResp(101L));
        context.setAgent(agent);
        context.setAgentEnabled(true);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"询问助理能力与可查询数据范围\"}")));
        ChatLayerService chatLayerService = mock(ChatLayerService.class);

        NL2SQLParser nl2sqlParser = new NL2SQLParser();
        PlainTextParser plainTextParser = new PlainTextParser();
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            nl2sqlParser.parse(context);
            assertTrue(context.isRouteToPlainText());
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
            assertTrue(context.getResponse().getSelectedParses().isEmpty());
            org.mockito.Mockito.verify(chatLayerService, org.mockito.Mockito.never())
                    .map(any(QueryNLReq.class));

            assertTrue(plainTextParser.accept(context));
            plainTextParser.parse(context);
            assertEquals(1, context.getResponse().getSelectedParses().size());
            assertEquals(PlainTextParser.QUERY_MODE,
                    context.getResponse().getSelectedParses().get(0).getQueryMode());
        }
    }

    @Test
    void bypassModeDoesNotRouteToPlainTextEvenWhenSmallTalkEnabled() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("test").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(false).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(PlainTextExecutor.APP_KEY, ChatApp.builder()
                .enable(true).chatModelId(2).chatModelConfig(modelConfig).build());
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(apps);

        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("你能查哪些数据？").queryId(102L).build(),
                new ChatParseResp(102L));
        context.setAgent(agent);
        context.setAgentEnabled(true);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"询问能力\"}")));

        NL2SQLParser nl2sqlParser = new NL2SQLParser();
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            boolean intercepted = nl2sqlParser.tryIntentAnalysis(context);
            assertFalse(intercepted);
            assertFalse(context.isRouteToPlainText());
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
        }
    }

    @Test
    void smallTalkRequiresOwnConfiguredModel() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("planner").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(PlainTextExecutor.APP_KEY, ChatApp.builder().enable(true).build());
        Agent agent = new Agent();
        agent.setChatAppConfig(apps);

        assertFalse(QueryPlanner.isSmallTalkEnabled(agent));

        apps.get(PlainTextExecutor.APP_KEY).setChatModelId(2);
        assertTrue(QueryPlanner.isSmallTalkEnabled(agent));
    }

    @Test
    void clarificationAppInheritsPlannerModelOnlyWhenExplicitlyEnabled() {
        ChatModelConfig plannerModel = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("planner").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(plannerModel).build());
        Agent agent = new Agent();
        agent.setChatAppConfig(apps);

        // QUERY_CLARIFICATION 未显式开启时不应随 QUERY_PLANNER 自动触发
        assertNull(QueryPlanner.resolveClarificationApp(agent));

        apps.put(QueryNLReq.APP_KEY_QUERY_CLARIFICATION, ChatApp.builder().enable(true).build());
        ChatApp resolved = QueryPlanner.resolveClarificationApp(agent);
        assertNotNull(resolved);
        assertTrue(resolved.isEnable());
        assertEquals(1, resolved.getChatModelId());
        assertSame(plannerModel, resolved.getChatModelConfig());
    }

    @Test
    void parseClarificationOutputValidatesStructureAndBounds() {
        String validJson = "```json\n"
                + "{\"needs_clarification\":true,\"ambiguity_type\":\"METRIC_CONFLICT\","
                + "\"reason\":\"销售额存在金额与数量两个指标\","
                + "\"clarification_question\":\"请问您想查询的「销售额」具体指哪一项？\","
                + "\"options\":["
                + "{\"label\":\"销售金额\",\"value\":\"查询上个月的销售金额\",\"description\":\"含税成交金额\"},"
                + "{\"label\":\"销售数量\",\"value\":\"查询上个月的销售数量\",\"description\":\"售出商品件数\"}"
                + "]}\n```";
        IntentDecision.ClarificationInfo info =
                QueryPlanner.parseClarificationOutput(validJson, "上个月的销售额");
        assertNotNull(info);
        assertEquals("METRIC_CONFLICT", info.getAmbiguityType());
        assertEquals("上个月的销售额", info.getOriginalQuestion());
        assertEquals(2, info.getOptions().size());
        assertEquals("查询上个月的销售金额", info.getOptions().get(0).getValue());

        // 无需追问或候选项不足 2 个时返回 null（安全放行）
        assertNull(QueryPlanner.parseClarificationOutput(
                "{\"needs_clarification\":false,\"options\":[]}", "上个月的销售额"));
        assertNull(QueryPlanner.parseClarificationOutput(
                "{\"needs_clarification\":true,\"clarification_question\":\"请确认\","
                        + "\"options\":[{\"label\":\"仅一项\",\"value\":\"仅一项\"}]}",
                "上个月的销售额"));
        assertNull(QueryPlanner.parseClarificationOutput("not-json", "上个月的销售额"));
    }

    @Test
    void clarificationInterceptsBeforeSqlWhenSchemaHasAmbiguity() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("planner").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(QueryNLReq.APP_KEY_QUERY_CLARIFICATION, ChatApp.builder().enable(true).build());
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(apps);

        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("销售数据集").build());
        schema.setMetrics(new HashSet<>(Arrays.asList(
                SchemaElement.builder().name("销售金额").bizName("sales_amount").description("订单成交金额").build(),
                SchemaElement.builder().name("销售数量").bizName("sales_qty").description("商品销售件数").build())));
        schema.setDimensions(new HashSet<>(Collections.singletonList(
                SchemaElement.builder().name("订单日期").bizName("order_date").build())));
        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(10L);
        candidate.setDataSetName("销售数据集");
        candidate.setScore(92.0);
        candidate.setDataSetSchema(schema);
        MapResp mapResp = new MapResp("上个月的销售额", new SchemaMapInfo(),
                Collections.singletonList(candidate));

        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("上个月的销售额").chatId(88).queryId(201L).build(),
                new ChatParseResp(201L));
        context.setAgent(agent);
        context.setAgentEnabled(true);

        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        when(chatLayerService.map(any(QueryNLReq.class))).thenReturn(mapResp);
        ChatManageService manageService = mock(ChatManageService.class);
        when(manageService.getChatQueries(88)).thenReturn(Collections.emptyList());

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(
                        "{\"intent\":\"DATA_QUERY\",\"requirements\":[{\"id\":1,\"source\":\"上个月的销售额\",\"description\":\"查询上个月的销售额\"}],\"reason\":\"数据查询\"}")),
                Response.from(AiMessage.from(
                        "{\"needs_clarification\":true,\"ambiguity_type\":\"METRIC_CONFLICT\","
                                + "\"reason\":\"销售额存在金额与数量两个指标\","
                                + "\"clarification_question\":\"您想查询的「销售额」是指销售金额还是销售数量？\","
                                + "\"options\":["
                                + "{\"label\":\"销售金额\",\"value\":\"查询上个月的销售金额\",\"description\":\"订单成交金额\"},"
                                + "{\"label\":\"销售数量\",\"value\":\"查询上个月的销售数量\",\"description\":\"商品销售件数\"}"
                                + "]}")));

        NL2SQLParser nl2sqlParser = new NL2SQLParser();
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class))
                    .thenReturn(chatLayerService);
            beans.when(() -> ContextUtils.getBean(ChatManageService.class))
                    .thenReturn(manageService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            nl2sqlParser.parse(context);

            assertEquals(IntentDecision.BizStatus.NEED_CLARIFICATION,
                    context.getResponse().getBizStatus());
            assertNotNull(context.getResponse().getClarification());
            assertEquals("METRIC_CONFLICT",
                    context.getResponse().getClarification().getAmbiguityType());
            assertEquals(2, context.getResponse().getClarification().getOptions().size());
            assertTrue(context.getResponse().getSelectedParses().isEmpty());
            // 仅在 Step 2 召回一次，Step 2.5 复用缓存不重复召回
            org.mockito.Mockito.verify(chatLayerService, org.mockito.Mockito.times(1))
                    .map(any(QueryNLReq.class));
        }
    }

    @Test
    void clarificationFollowUpMergesLabelAndFreeTextReplyAndCapsLoop() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("planner").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(QueryNLReq.APP_KEY_QUERY_CLARIFICATION, ChatApp.builder().enable(true).build());
        Agent agent = new Agent();
        agent.setId(1);
        agent.setChatAppConfig(apps);

        IntentDecision.ClarificationOption opt1 = new IntentDecision.ClarificationOption();
        opt1.setLabel("销售金额");
        opt1.setValue("查询上个月的销售金额");
        IntentDecision.ClarificationOption opt2 = new IntentDecision.ClarificationOption();
        opt2.setLabel("销售数量");
        opt2.setValue("查询上个月的销售数量");
        IntentDecision.ClarificationInfo prevClar = new IntentDecision.ClarificationInfo();
        prevClar.setAmbiguityType("METRIC_CONFLICT");
        prevClar.setQuestion("您指销售金额还是销售数量？");
        prevClar.setOriginalQuestion("上个月的销售额");
        prevClar.setOptions(Arrays.asList(opt1, opt2));

        QueryResult prevResult = new QueryResult();
        prevResult.setBizStatus(IntentDecision.BizStatus.NEED_CLARIFICATION);
        prevResult.setClarification(prevClar);
        QueryResp prevQuery = new QueryResp();
        prevQuery.setQuestionId(100L);
        prevQuery.setQueryText("上个月的销售额");
        prevQuery.setQueryResult(prevResult);

        ChatManageService manageService = mock(ChatManageService.class);
        when(manageService.getChatQueries(99)).thenReturn(Collections.singletonList(prevQuery));
        NL2SQLParser parser = new NL2SQLParser();

        // 1. 直接回复选项 label：零 LLM 调用直接映射为完整 value
        ParseContext labelCtx = new ParseContext(
                ChatParseReq.builder().queryText("销售金额").chatId(99).queryId(101L).build(),
                new ChatParseResp(101L));
        labelCtx.setAgent(agent);
        labelCtx.setAgentEnabled(true);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class))
                    .thenReturn(manageService);
            QueryPlanner.prepareClarificationFollowUp(parser, labelCtx);
            assertEquals("查询上个月的销售金额", labelCtx.getRewrittenQueryText());
            assertEquals("销售金额", labelCtx.getRequest().getQueryText());
            assertEquals(1, labelCtx.getConsecutiveClarificationCount());
            assertTrue(labelCtx.isSkipRewriteMultiTurn());
        }

        // 2. 自由输入短回复：经 LLM 融合原问题与回复生成完整无歧义问题
        ParseContext freeTextCtx = new ParseContext(
                ChatParseReq.builder().queryText("看金额，按自然月").chatId(99).queryId(102L).build(),
                new ChatParseResp(102L));
        freeTextCtx.setAgent(agent);
        freeTextCtx.setAgentEnabled(true);
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("查询上个自然月的销售金额")));
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class))
                    .thenReturn(manageService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            QueryPlanner.prepareClarificationFollowUp(parser, freeTextCtx);
            assertEquals("查询上个自然月的销售金额", freeTextCtx.getRewrittenQueryText());
            assertEquals("看金额，按自然月", freeTextCtx.getRequest().getQueryText());
        }

        // 3. 连续澄清轮数达到上限时跳过再次澄清，避免无限追问循环
        ParseContext cappedCtx = new ParseContext(
                ChatParseReq.builder().queryText("再查一下").chatId(99).queryId(103L).build(),
                new ChatParseResp(103L));
        cappedCtx.setAgent(agent);
        cappedCtx.setAgentEnabled(true);
        cappedCtx.setConsecutiveClarificationCount(NL2SQLParser.MAX_CONSECUTIVE_CLARIFICATIONS);
        assertFalse(QueryPlanner.executeClarification(parser, cappedCtx));
    }

    @Test
    void clarificationSuppressesFalseDatasetConflictForMultiRequirementQuery() {
        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("planner").timeOut(15L).build();
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(QueryNLReq.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(modelConfig).build());
        apps.put(QueryNLReq.APP_KEY_QUERY_CLARIFICATION, ChatApp.builder().enable(true).build());
        Agent agent = new Agent();
        agent.setId(4);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1,2,3]}]}");
        agent.setChatAppConfig(apps);

        DataSetCandidateInfo ds1 = candidateWithSchema(1L, "超音数数据集", 95.0, "访问次数", "部门");
        DataSetCandidateInfo ds2 = candidateWithSchema(2L, "企业数据集", 95.0, "利润", "品牌名称");
        DataSetCandidateInfo ds3 = candidateWithSchema(3L, "歌手数据集", 95.0, "歌手数", "歌手名");
        String question = "利润最高的品牌top 3？统计歌手数据集的歌手数量？访问过超音数的部门有哪些？";
        MapResp mergedMap = new MapResp(question, new SchemaMapInfo(), Arrays.asList(ds1, ds2, ds3));

        IntentDecision.IntentAnalysisResult intentResult = new IntentDecision.IntentAnalysisResult();
        intentResult.setIntent(IntentDecision.IntentType.DATA_QUERY);
        IntentDecision.Requirement r1 = new IntentDecision.Requirement();
        r1.setId(1);
        r1.setSource("利润最高的品牌top 3");
        r1.setDescription("查询利润排名前三的品牌");
        IntentDecision.Requirement r2 = new IntentDecision.Requirement();
        r2.setId(2);
        r2.setSource("统计歌手数据集的歌手数量");
        r2.setDescription("统计歌手数据集中歌手的总数量");
        IntentDecision.Requirement r3 = new IntentDecision.Requirement();
        r3.setId(3);
        r3.setSource("访问过超音数的部门有哪些");
        r3.setDescription("查询访问过超音数的部门列表");
        intentResult.setRequirements(Arrays.asList(r1, r2, r3));

        IntentDecision.RequirementCoverage c1 = new IntentDecision.RequirementCoverage();
        c1.setRequirementId(1);
        c1.setState(IntentDecision.CoverageState.SUPPORTED);
        c1.setSupportedDataSetIds(Collections.singletonList(2L));
        IntentDecision.RequirementCoverage c2 = new IntentDecision.RequirementCoverage();
        c2.setRequirementId(2);
        c2.setState(IntentDecision.CoverageState.SUPPORTED);
        c2.setSupportedDataSetIds(Collections.singletonList(3L));
        IntentDecision.RequirementCoverage c3 = new IntentDecision.RequirementCoverage();
        c3.setRequirementId(3);
        c3.setState(IntentDecision.CoverageState.SUPPORTED);
        c3.setSupportedDataSetIds(Collections.singletonList(1L));
        intentResult.setCoverages(Arrays.asList(c1, c2, c3));

        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText(question).chatId(13).queryId(301L).build(),
                new ChatParseResp(301L));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        context.setIntentResult(intentResult);
        context.cacheIntentMap(mergedMap, question, new HashSet<>(Arrays.asList(1L, 2L, 3L)));

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"needs_clarification\":true,\"ambiguity_type\":\"DATASET_CONFLICT\","
                        + "\"reason\":\"问题包含三个独立意图，涉及不同数据集\","
                        + "\"clarification_question\":\"您的请求包含多个不同数据集的查询，请问您希望执行哪一项？\","
                        + "\"options\":["
                        + "{\"label\":\"利润最高品牌\",\"value\":\"利润最高的品牌top 3？\"},"
                        + "{\"label\":\"歌手数量统计\",\"value\":\"统计歌手数据集的歌手数量？\"},"
                        + "{\"label\":\"访问超音数部门\",\"value\":\"访问过超音数的部门有哪些？\"}"
                        + "]}")));

        NL2SQLParser parser = new NL2SQLParser();
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            // 误判的 DATASET_CONFLICT 应被硬护栏抑制，返回 false 放行至多数据集拆解
            assertFalse(QueryPlanner.executeClarification(parser, context));
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
            assertNull(context.getResponse().getClarification());
        }

        // 若同一多需求问题中存在真正的 METRIC_CONFLICT，不应被抑制
        IntentDecision.ClarificationInfo metricConflict = new IntentDecision.ClarificationInfo();
        metricConflict.setAmbiguityType("METRIC_CONFLICT");
        assertFalse(QueryPlanner.isFalseMultiRequirementDatasetConflict(context, metricConflict));

        // 若单条原子需求本身命中多个竞争数据集，真正的 DATASET_CONFLICT 也不应被抑制
        c1.setSupportedDataSetIds(Arrays.asList(1L, 2L));
        IntentDecision.ClarificationInfo genuineDatasetConflict = new IntentDecision.ClarificationInfo();
        genuineDatasetConflict.setAmbiguityType("DATASET_CONFLICT");
        assertFalse(QueryPlanner.isFalseMultiRequirementDatasetConflict(
                context, genuineDatasetConflict));
    }

    private static DataSetCandidateInfo candidateWithSchema(
            Long id, String name, double score, String metricName, String dimName) {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(id).dataSetId(id).name(name).build());
        schema.setMetrics(new HashSet<>(Collections.singletonList(
                SchemaElement.builder().name(metricName).bizName(metricName).build())));
        schema.setDimensions(new HashSet<>(Collections.singletonList(
                SchemaElement.builder().name(dimName).bizName(dimName).build())));
        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(id);
        candidate.setDataSetName(name);
        candidate.setScore(score);
        candidate.setDataSetSchema(schema);
        return candidate;
    }

    @Test
    void validatesSlotSubjectDependencyAndStillBlocksConflictingFieldBinding() {
        DataSetSchema corpSchema = new DataSetSchema();
        corpSchema.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("企业数据集").build());
        corpSchema.setDimensions(new java.util.HashSet<>(Arrays.asList(
                SchemaElement.builder().id(10L).name("公司名称").bizName("company_name").build(),
                SchemaElement.builder().id(11L).name("部门").bizName("department").build())));
        corpSchema.setMetrics(new java.util.HashSet<>(Arrays.asList(
                SchemaElement.builder().id(20L).name("营收").bizName("revenue").build(),
                SchemaElement.builder().id(21L).name("利润").bizName("profit").build())));

        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(2L);
        candidate.setDataSetName("企业数据集");
        candidate.setScore(95.0);
        candidate.setDataSetSchema(corpSchema);
        List<DataSetCandidateInfo> candidates = Collections.singletonList(candidate);

        // 1. {{slot}} 作为主语占位（未重复写字段名）应通过校验
        SubQuestion q1 = new SubQuestion();
        q1.setId(1);
        q1.setDataSetId(2L);
        q1.setRewrittenQuestion("2024年营收最高的公司名称是哪一家？");
        SubQuestion q2 = new SubQuestion();
        q2.setId(2);
        q2.setDataSetId(2L);
        q2.setRewrittenQuestion("{{slot}}在2024年的营收和利润分别是多少？");
        q2.setDependsOn(1);
        q2.setDependencySlot("公司名称");
        assertNull(QueryPlanner.validateSubQuestions(Arrays.asList(q1, q2), candidates));

        // 2. 下游虽有同语义字段，但将 {{slot}} 显式绑定到不兼容字段「部门」时必须拦截
        SubQuestion wrongBind = new SubQuestion();
        wrongBind.setId(2);
        wrongBind.setDataSetId(2L);
        wrongBind.setRewrittenQuestion("统计部门为{{slot}}的营收和利润");
        wrongBind.setDependsOn(1);
        wrongBind.setDependencySlot("公司名称");
        assertNotNull(QueryPlanner.validateSubQuestions(Arrays.asList(q1, wrongBind), candidates));
    }

    @Test
    void deduplicatesRepeatedDimensionsInCandidateSummaryAndResolvesCrossDatasetRewriteMatches() {
        DataSetSchema corpSchema = new DataSetSchema();
        corpSchema.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("企业数据集").build());
        corpSchema.setDimensions(new java.util.HashSet<>(Arrays.asList(
                SchemaElement.builder().id(10L).model(1L).name("公司id").bizName("company_id")
                        .description("公司id").build(),
                SchemaElement.builder().id(11L).model(2L).name("公司id").bizName("company_id")
                        .description("公司id").build(),
                SchemaElement.builder().id(12L).model(1L).name("公司名称").bizName("company_name")
                        .build())));
        corpSchema.setMetrics(new java.util.HashSet<>(Collections.singletonList(
                SchemaElement.builder().id(20L).name("营收").bizName("revenue").build())));

        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(2L);
        candidate.setDataSetName("企业数据集");
        candidate.setScore(95.0);
        candidate.setDataSetSchema(corpSchema);

        String summary = QueryPlanner.buildCandidateSummary(Collections.singletonList(candidate));
        assertEquals(1, summary.split("\\[公司id\\]", -1).length - 1);
        assertTrue(summary.contains("[公司名称]"));

        // 跨主题多轮改写：lastDataSetId=1 无匹配时，应回退取本轮召回数据集 2 的匹配元素
        SchemaElementMatch corpMatch = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(20L).dataSetId(2L).name("营收")
                        .type(SchemaElementType.METRIC).build())
                .word("营收").similarity(1.0).build();
        SchemaMapInfo mapInfo = new SchemaMapInfo();
        mapInfo.setMatchedElements(2L, Collections.singletonList(corpMatch));
        MapResp mapResp = new MapResp("2024年营收最高的公司是哪一家？", mapInfo,
                Collections.singletonList(candidate));

        List<SchemaElementMatch> crossDatasetMatches =
                NL2SQLParser.resolveCurrentRewriteMatches(mapResp, 1L);
        assertEquals(1, crossDatasetMatches.size());
        assertEquals("营收", crossDatasetMatches.get(0).getElement().getName());

        // 同数据集追问：lastDataSetId=1 有匹配时优先返回 lastDataSetId 的匹配元素
        SchemaElementMatch s2Match = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(30L).dataSetId(1L).name("部门")
                        .type(SchemaElementType.DIMENSION).build())
                .word("部门").similarity(1.0).build();
        mapInfo.setMatchedElements(1L, Collections.singletonList(s2Match));
        List<SchemaElementMatch> sameDatasetMatches =
                NL2SQLParser.resolveCurrentRewriteMatches(mapResp, 1L);
        assertEquals(1, sameDatasetMatches.size());
        assertEquals("部门", sameDatasetMatches.get(0).getElement().getName());
    }

    @Test
    void respectsFalseNecessityDecisionForSingleDatasetDoubleQuestion() {
        ChatModelConfig config = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("gpt-test")
                .timeOut(15L).build();
        ChatApp decomposeApp = ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(config).build();
        Agent agent = new Agent();
        agent.setId(4);
        Map<String, ChatApp> appConfig = new HashMap<>();
        appConfig.put(NL2SQLParser.APP_KEY_QUERY_PLANNER, decomposeApp);
        agent.setChatAppConfig(appConfig);

        ParseContext parseContext = new ParseContext(
                ChatParseReq.builder().queryText("2024年营收最高的公司是哪一家？它的营收和利润分别是多少？")
                        .build(),
                new ChatParseResp(7L));
        parseContext.setAgent(agent);

        DataSetSchema corpSchema = new DataSetSchema();
        corpSchema.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L).name("企业数据集").build());
        DataSetCandidateInfo c1 = new DataSetCandidateInfo();
        c1.setDataSetId(2L);
        c1.setDataSetName("企业数据集");
        c1.setScore(95.0);
        c1.setDataSetSchema(corpSchema);

        DataSetSchema s2Schema = new DataSetSchema();
        s2Schema.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("超音数数据集").build());
        DataSetCandidateInfo c2 = new DataSetCandidateInfo();
        c2.setDataSetId(1L);
        c2.setDataSetName("超音数数据集");
        c2.setScore(90.0);
        c2.setDataSetSchema(s2Schema);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from("{\"needs_decompose\": false, \"reason\": \"单数据集单条SQL可覆盖\"}")));

        NL2SQLParser parser = new NL2SQLParser();
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            // 单数据集双问号：尊重 LLM 的 needs_decompose=false
            assertFalse(QueryPlanner.checkDecomposeNecessity(parser, parseContext, decomposeApp,
                    config, "2024年营收最高的公司是哪一家？它的营收和利润分别是多少？",
                    Collections.singletonList(c1)));

            // 多数据集双问号：仍保持原有保守策略，不放行 needs_decompose=false
            assertTrue(QueryPlanner.checkDecomposeNecessity(parser, parseContext, decomposeApp,
                    config, "2024年营收最高的公司是哪一家？超音数访问最多的部门是哪个？",
                    Arrays.asList(c1, c2)));
        }
    }

    @Test
    void collapsesSingleDatasetSingleSubQuestionBackToSingleStep() {
        ChatModelConfig config = ChatModelConfig.builder()
                .provider("OPEN_AI").baseUrl("http://localhost").modelName("gpt-test")
                .timeOut(15L).build();
        ChatApp plannerApp = ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(config).build();
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER, plannerApp));

        ParseContext parseContext = new ParseContext(
                ChatParseReq.builder().queryText("查询火星分部今年访问超音数的次数").build(),
                new ChatParseResp(8L));
        parseContext.setAgent(agent);
        parseContext.setAgentEnabled(true);
        parseContext.setCollectSubQuestions(true);

        DataSetSchema s2Schema = new DataSetSchema();
        s2Schema.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L).name("超音数数据集").build());
        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(1L);
        candidate.setDataSetName("超音数数据集");
        candidate.setScore(95.0);
        candidate.setDataSetSchema(s2Schema);
        MapResp mapResp = new MapResp("查询火星分部今年访问超音数的次数", new SchemaMapInfo(),
                Collections.singletonList(candidate));
        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        when(chatLayerService.map(any(QueryNLReq.class))).thenReturn(mapResp);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from(
                        "{\"needs_decompose\": true, \"reason\": \"model overly cautious\"}")))
                .thenReturn(Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":1,\"rewrittenQuestion\":\"统计火星分部在今年期间访问超音数的次数\"}]")));

        NL2SQLParser parser = new NL2SQLParser();
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            boolean decomposed = QueryPlanner.executeDecomposition(parser, parseContext);

            assertFalse(decomposed);
            assertTrue(parseContext.isSingleStep());
            assertNull(parseContext.getPlannedSubQuestions());
            assertFalse(parseContext.getResponse().isDecompositionUncertain());
            assertNull(parseContext.getDecompositionWarning());
        }
    }
}
