package com.tencent.supersonic.chat.server.parser;

import com.alibaba.fastjson.JSON;
import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.util.QueryReqConverter;
import com.tencent.supersonic.common.config.EmbeddingConfig;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.enums.FilterOperatorEnum;
import com.tencent.supersonic.common.service.impl.ExemplarServiceImpl;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilter;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.api.pojo.response.DataSetResp;
import com.tencent.supersonic.headless.api.pojo.response.SubQuestionGroup;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import com.tencent.supersonic.headless.server.service.DataSetService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.Logger;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NL2SQLParserTest {

    private NL2SQLParser parser;
    private List<DataSetCandidateInfo> candidates;

    @BeforeEach
    void setUp() {
        parser = new NL2SQLParser();
        DataSetCandidateInfo first = new DataSetCandidateInfo();
        first.setDataSetId(10L);
        DataSetCandidateInfo second = new DataSetCandidateInfo();
        second.setDataSetId(20L);
        candidates = Arrays.asList(first, second);
    }

    @Test
    void acceptsAuthorizedDependencyAndLinksItToItsUpstream() {
        candidates.get(0).setDataSetSchema(schemaWithDimension("商店", "store_id"));
        candidates.get(1).setDataSetSchema(schemaWithDimension("商店", "store_id"));
        SubQuestion upstream = subQuestion(1, 10L, "Find store_id");
        SubQuestion dependent = subQuestion(2, 20L, "Find the store_id for {{slot}}");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("store_id");
        List<SubQuestion> subQuestions = Arrays.asList(upstream, dependent);

        assertNull(parser.validateSubQuestions(subQuestions, candidates));

        parser.linkDependentSubQuestions(subQuestions);

        assertEquals(Collections.singletonList(dependent), upstream.getPendingSubQuestions());
    }

    @Test
    void rejectsDatasetsOutsideTheCandidateWhitelist() {
        List<SubQuestion> subQuestions = Collections.singletonList(
                subQuestion(1, 30L, "Count orders"));

        assertNotNull(parser.validateSubQuestions(subQuestions, candidates));
    }

    @Test
    void rejectsForwardDependenciesAndUnboundSlots() {
        SubQuestion forwardDependency = subQuestion(1, 10L, "Find {{slot}}");
        forwardDependency.setDependsOn(2);
        forwardDependency.setDependencySlot("store_id");
        assertNotNull(parser.validateSubQuestions(
                Collections.singletonList(forwardDependency), candidates));

        SubQuestion unboundSlot = subQuestion(1, 10L, "Find {{slot}}");
        assertNotNull(parser.validateSubQuestions(
                Collections.singletonList(unboundSlot), candidates));
    }

    @Test
    void requiresEachFilterToBelongToTheChildDataset() {
        QueryFilter department = new QueryFilter();
        department.setName("部门");
        department.setElementID(5L);
        QueryFilters filters = new QueryFilters();
        filters.setFilters(Collections.singletonList(department));
        DataSetSchema visits = new DataSetSchema();
        visits.setDimensions(Collections.singleton(SchemaElement.builder().id(5L)
                .name("部门").bizName("department").build()));
        DataSetSchema singers = new DataSetSchema();
        singers.setDimensions(Collections.singleton(SchemaElement.builder().id(6L)
                .name("歌手").build()));

        assertNull(parser.validateChildFilters(filters, visits));
        assertTrue(parser.validateChildFilters(filters, singers).contains("部门"));
        department.setOperator(FilterOperatorEnum.SQL_PART);
        assertNotNull(parser.validateChildFilters(filters, visits));
    }

    @Test
    void doesNotLinkAnUnanswerableDependencyForExecution() {
        SubQuestion upstream = subQuestion(1, 10L, "Count orders");
        SubQuestion dependent = subQuestion(2, 20L, "Find {{slot}}");
        dependent.setDependsOn(1);
        dependent.setCannotAnswerReason("筛选条件无法应用于该数据集");

        parser.linkDependentSubQuestions(Arrays.asList(upstream, dependent));

        assertTrue(upstream.getPendingSubQuestions().isEmpty());
    }

    @Test
    void acceptsThreeDatasetsForPageVisitStayTimeAndDepartmentQuestions() {
        DataSetCandidateInfo pageVisits = candidate(10L);
        DataSetCandidateInfo stayTime = candidate(20L);
        DataSetCandidateInfo departments = candidate(30L);
        pageVisits.setDataSetSchema(schemaWithDimension("页面", "page"));
        departments.setDataSetSchema(schemaWithDimension("页面", "page"));
        List<DataSetCandidateInfo> threeCandidates =
                Arrays.asList(pageVisits, stayTime, departments);

        SubQuestion visitSubQuestion =
                subQuestion(1, 10L, "过去7天各页面的访问次数和访问人数");
        SubQuestion staySubQuestion =
                subQuestion(2, 20L, "过去7天各页面的停留时长");
        SubQuestion departmentSubQuestion =
                subQuestion(3, 30L, "列出页面 {{slot}} 对应的用户名");
        departmentSubQuestion.setDependsOn(1);
        departmentSubQuestion.setDependencySlot("page");
        List<SubQuestion> subQuestions =
                Arrays.asList(visitSubQuestion, staySubQuestion, departmentSubQuestion);

        assertNull(parser.validateSubQuestions(subQuestions, threeCandidates));
        parser.linkDependentSubQuestions(subQuestions);
        assertEquals(Collections.singletonList(departmentSubQuestion),
                visitSubQuestion.getPendingSubQuestions());
    }

    @Test
    void rejectsMalformedModelDependencies() {
        for (String value : Arrays.asList("[]", "[1,2]", "\"invalid\"", "1.5")) {
            String output = "[{\"id\":1,\"dataSetId\":10,"
                    + "\"rewrittenQuestion\":\"查询数据\",\"dependsOn\":" + value + "}]";
            assertThrows(RuntimeException.class, () -> JSON.parseArray(output, SubQuestion.class));
        }
    }

    @Test
    void normalizesNumberedPlaceholderAndInfersPageDependencySlot() {
        SubQuestion upstream = subQuestion(1, 10L,
                "查询过去7天访问人数最多的页面");
        SubQuestion dependent = subQuestion(2, 20L,
                "查询页面为 {{1}} 过去7天的停留时长");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("{{1}}");

        parser.normalizeSubQuestions(Arrays.asList(upstream, dependent));

        assertEquals("查询页面为 {{slot}} 过去7天的停留时长",
                dependent.getRewrittenQuestion());
        assertEquals("页面", dependent.getDependencySlot());
    }

    @Test
    void rejectsWrongPlaceholdersAndUnrelatedDependencyFields() {
        candidates.get(0).setDataSetSchema(schemaWithDimension("品牌名称", "brand_name"));
        candidates.get(1).setDataSetSchema(schemaWithDimension("部门", "department"));
        SubQuestion upstream = subQuestion(1, 10L, "按品牌名称统计利润前3名");
        SubQuestion dependent = subQuestion(2, 20L, "统计部门为{{department}}的访问人数");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("品牌名称");
        List<SubQuestion> questions = Arrays.asList(upstream, dependent);
        parser.normalizeSubQuestions(questions);
        assertNotNull(parser.validateSubQuestions(questions, candidates));
        assertEquals("统计部门为{{department}}的访问人数", dependent.getRewrittenQuestion());

        dependent.setRewrittenQuestion("统计部门为{{slot}}的访问人数");
        assertNotNull(parser.validateSubQuestions(questions, candidates));
        dependent.setDependencySlot("不存在的字段");
        assertNotNull(parser.validateSubQuestions(questions, candidates));
        dependent.setRewrittenQuestion("统计部门为{{2}}的访问人数");
        parser.normalizeSubQuestions(questions);
        assertNotNull(parser.validateSubQuestions(questions, candidates));
    }

    @Test
    void rejectsOrphanSlotsAndMissingPlaceholders() {
        SubQuestion upstream = subQuestion(1, 10L, "查询页面");
        upstream.setDependencySlot("页面");
        parser.normalizeSubQuestions(Collections.singletonList(upstream));
        assertNotNull(parser.validateSubQuestions(Collections.singletonList(upstream), candidates));

        upstream.setDependencySlot(null);
        SubQuestion dependent = subQuestion(2, 20L, "查询页面的访问人数");
        dependent.setDependsOn(1);
        dependent.setDependencySlot("页面");
        List<SubQuestion> questions = Arrays.asList(upstream, dependent);
        parser.normalizeSubQuestions(questions);
        assertNotNull(parser.validateSubQuestions(questions, candidates));
    }

    @Test
    void includesDatasetDescriptionWhenPresent() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().name("访问数据")
                .description("页面访问统计").build());
        DataSetCandidateInfo described = candidate(10L);
        described.setDataSetSchema(schema);

        String summary = parser.buildCandidateSummary(Collections.singletonList(described));

        assertTrue(summary.contains("name=访问数据"));
        assertTrue(summary.contains("description=页面访问统计"));

        schema.getDataSet().setDescription(" ");
        assertFalse(parser.buildCandidateSummary(Collections.singletonList(described))
                .contains("description="));
    }

    @Test
    void rendersDefaultDecompositionPromptWithLiteralPlaceholderExamples() {
        String question = "分别查询过去7天各页面的访问次数和访问人数、周杰伦 播放量";
        String text = parser.buildDecomposePrompt(null, question, "数据集描述").text();

        assertTrue(text.contains("用户问题：" + question));
        assertTrue(text.contains("候选数据集：\n数据集描述"));
        assertTrue(text.contains("{{slot}}"));
        assertTrue(text.contains("{{1}}"));
        assertTrue(text.contains("{{2}}"));
    }

    @Test
    void rendersPersistedDecompositionPromptWithNumberedExamples() {
        String instruction = "问题 {{question}} 候选 {{candidate_datasets}} "
                + "使用 {{slot}}，不要使用 {{1}} 或 {{2}}";

        assertEquals("问题 查询问题 候选 数据集描述 使用 {{slot}}，不要使用 {{1}} 或 {{2}}",
                parser.buildDecomposePrompt(instruction, "查询问题", "数据集描述").text());
    }

    @Test
    void reportsWhyDecompositionIsSkipped() {
        ChatParseReq request = ChatParseReq.builder().queryText("问题").build();
        ParseContext context = new ParseContext(request, null);
        Agent agent = new Agent();
        context.setAgent(agent);
        context.setAgentEnabled(true);

        assertEquals("app is not enabled for this agent", parser.decomposeSkipReason(context));
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).build()));
        assertNull(parser.decomposeSkipReason(context));
        request.setDataSetId(1L);
        assertEquals("request specifies a dataset", parser.decomposeSkipReason(context));
        request.setDataSetId(null);
        request.setDecompositionChild(true);
        assertEquals("request is a decomposition child", parser.decomposeSkipReason(context));
    }

    @Test
    void preservesMultipleCandidatesOnlyForDecompositionMapping() {
        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("问题").build(), null);
        Agent agent = new Agent();
        agent.setToolConfig("{\"tools\":[]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).build()));
        context.setAgent(agent);

        assertFalse(QueryReqConverter.buildQueryNLReq(context).isPreserveDataSetCandidates());
        assertTrue(QueryReqConverter.buildDecomposeQueryNLReq(context)
                .isPreserveDataSetCandidates());
        context.getRequest().setDecompositionChild(true);
        assertFalse(QueryReqConverter.buildQueryNLReq(context).isPreserveDataSetCandidates());
    }

    @Test
    void doesNotTreatComplementarySubquestionsAsFeedbackAlternatives() {
        ChatParseResp response = new ChatParseResp(1L);
        response.getSelectedParses().add(new SemanticParseInfo());
        response.getSelectedParses().add(new SemanticParseInfo());
        ParseContext context = new ParseContext(ChatParseReq.builder().build(), response);
        Agent agent = new Agent();
        agent.setEnableFeedback(1);
        context.setAgent(agent);
        assertTrue(context.needFeedback());

        response.getSubQuestionGroups().add(new SubQuestionGroup());
        assertFalse(context.needFeedback());
        response.getSubQuestionGroups().clear();
        context.getRequest().setDecompositionChild(true);
        assertFalse(context.needFeedback());
    }

    /**
     * 验证跨数据集复合问题的拆解流程：
     * 输入「过去30天访问次数最高的部门top3？周杰伦风格？」（agent 绑定数据集 10/20），
     * mock LLM 返回 2 条拆解计划。
     * 断言：各子问题在各自数据集（10/20）内解析，decompositionStatus=SUCCEEDED，
     * 并覆盖不确定警告、候选不足回退、筛选字段失败（FAILED/PARTIAL）分支。
     */
    @Test
    void decomposesIndependentQuestionsAndParsesEachInItsOwnDataset() {
        String question = "过去30天访问次数最高的部门top3？周杰伦风格？";
        ChatParseReq request = ChatParseReq.builder().queryText(question).queryId(1L).build();
        ChatParseResp response = new ChatParseResp(1L);
        ParseContext context = new ParseContext(request, response);
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        ChatModelConfig modelConfig = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(10L).build();
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(modelConfig).build()));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        for (DataSetCandidateInfo candidate : candidates) {
            DataSetSchema schema = new DataSetSchema();
            schema.setDataSet(SchemaElement.builder().id(candidate.getDataSetId())
                    .dataSetId(candidate.getDataSetId()).name("dataset").build());
            candidate.setDataSetSchema(schema);
        }

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(
                new MapResp(question, new SchemaMapInfo(), candidates),
                new MapResp(question, new SchemaMapInfo(), candidates),
                new MapResp(question, new SchemaMapInfo(), Collections.singletonList(candidates.get(0))),
                new MapResp(question, new SchemaMapInfo(), candidates),
                new MapResp(question, new SchemaMapInfo(), candidates));
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq child = invocation.getArgument(0);
            SemanticParseInfo parse = new SemanticParseInfo();
            parse.setDataSet(SchemaElement.builder().id(child.getDataSetId())
                    .dataSetId(child.getDataSetId()).name("dataset").build());
            parse.getSqlInfo().setQuerySQL("SELECT 1");
            ParseResp childResponse = new ParseResp(child.getQueryText());
            childResponse.setSelectedParses(Collections.singletonList(parse));
            childResponse.setState(ParseResp.ParseState.COMPLETED);
            return childResponse;
        });
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(any())).thenReturn("2");
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getMemoryCollectionName(1)).thenReturn("memory");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(anyString(), anyString(), anyInt()))
                .thenReturn(Collections.emptyList());
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"过去30天访问次数最高的部门top3\"},"
                        + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"周杰伦风格\"}]")))
                .thenReturn(Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"过去30天访问次数最高的部门top3\"}]")))
                .thenReturn(Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"访问次数\"},"
                        + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"播放量\"}]")))
                .thenReturn(Response.from(AiMessage.from(
                        "[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"访问次数\"},"
                        + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"播放量\"}]")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embeddingConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            parser.parse(context);
            ArgumentCaptor<UserMessage> prompt = ArgumentCaptor.forClass(UserMessage.class);
            // 多问句已由规则前置短路 NECESSITY，仅执行 1 次 DECOMPOSE 模型调用
            verify(model, times(1)).generate(prompt.capture());
            pipeline.verify(() -> KeyPipelineLogUtils.logTimedCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE"), eq(question), eq(prompt.getValue().singleText()),
                    eq("[{\"id\":1,\"dataSetId\":10,\"rewrittenQuestion\":\"过去30天访问次数最高的部门top3\"},"
                            + "{\"id\":2,\"dataSetId\":20,\"rewrittenQuestion\":\"周杰伦风格\"}]"), anyLong()));
            ChatParseResp singleResponse = new ChatParseResp(2L);
            ParseContext singleContext = new ParseContext(request, singleResponse);
            singleContext.setAgent(agent);
            singleContext.setAgentEnabled(true);
            parser.parse(singleContext);
            assertTrue(singleResponse.isDecompositionUncertain());
            assertNotNull(singleResponse.getDecompositionWarning());
            assertEquals(true, singleResponse.getSelectedParses().get(0)
                    .getProperties().get("decompositionUncertain"));

            ChatParseReq fallbackRequest = ChatParseReq.builder().queryText(question)
                    .queryId(3L).build();
            ParseContext fallback = new ParseContext(fallbackRequest, new ChatParseResp(3L));
            fallback.setAgent(agent);
            fallback.setAgentEnabled(true);
            parser.parse(fallback);
            assertNotNull(fallback.getResponse().getDecompositionWarning());
            assertNotNull(fallback.getResponse().getSelectedParses().get(0)
                    .getProperties().get("decompositionWarning"));

            QueryFilter unsupported = new QueryFilter();
            unsupported.setName("不存在的筛选字段");
            QueryFilters filters = new QueryFilters();
            filters.setFilters(Collections.singletonList(unsupported));
            ChatParseReq filteredRequest = ChatParseReq.builder().queryText(question)
                    .queryId(4L).queryFilters(filters).build();
            ParseContext filtered = new ParseContext(filteredRequest, new ChatParseResp(4L));
            filtered.setAgent(agent);
            filtered.setAgentEnabled(true);
            parser.parse(filtered);
            assertEquals(ParseResp.ParseState.FAILED, filtered.getResponse().getState());
            assertTrue(filtered.getResponse().getErrorMsg().contains("子问题 1"));
            assertTrue(filtered.getResponse().getErrorMsg().contains("子问题 2"));

            candidates.get(0).getDataSetSchema().setDimensions(Collections.singleton(
                    SchemaElement.builder().id(5L).name("部门").build()));
            unsupported.setName("部门");
            ChatParseReq mixedRequest = ChatParseReq.builder().queryText(question)
                    .queryId(5L).queryFilters(filters).build();
            ParseContext mixed = new ParseContext(mixedRequest, new ChatParseResp(5L));
            mixed.setAgent(agent);
            mixed.setAgentEnabled(true);
            parser.parse(mixed);
            assertEquals("PARTIAL", mixed.getResponse().getDecompositionStatus());
            assertEquals(SubQuestionGroup.GroupStatus.SUCCEEDED,
                    mixed.getResponse().getSubQuestionGroups().get(0).getStatus());
            assertEquals(SubQuestionGroup.GroupStatus.FAILED,
                    mixed.getResponse().getSubQuestionGroups().get(1).getStatus());
            assertTrue(mixed.getResponse().getSubQuestionGroups().get(1).getErrorMsg()
                    .contains("部门"));
        }

        ArgumentCaptor<QueryNLReq> mapped = ArgumentCaptor.forClass(QueryNLReq.class);
        verify(service, times(5)).map(mapped.capture());
        assertTrue(mapped.getAllValues().stream().allMatch(QueryNLReq::isPreserveDataSetCandidates));
        ArgumentCaptor<QueryNLReq> children = ArgumentCaptor.forClass(QueryNLReq.class);
        verify(service, times(6)).parse(children.capture());
        assertEquals(Arrays.asList(10L, 20L), Arrays.asList(
                children.getAllValues().get(0).getDataSetId(),
                children.getAllValues().get(1).getDataSetId()));
        assertTrue(children.getAllValues().subList(0, 3).stream()
                .allMatch(QueryNLReq::isDecompositionChild));
        assertTrue(children.getAllValues().stream()
                .noneMatch(QueryNLReq::isPreserveDataSetCandidates));
        assertEquals("SUCCEEDED", response.getDecompositionStatus());
        assertEquals(2, response.getSubQuestionGroups().size());
        assertEquals(2, response.getSelectedParses().size());
    }

    @Test
    void logsRejectedDecompositionResponseButNotModelExceptions() {
        String question = "question";
        ChatParseReq request = ChatParseReq.builder().queryText(question).queryId(1L).build();
        ParseContext context = new ParseContext(request, new ChatParseResp(1L));
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(10L).build();
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        for (DataSetCandidateInfo candidate : candidates) {
            DataSetSchema schema = new DataSetSchema();
            schema.setDataSet(SchemaElement.builder().id(candidate.getDataSetId())
                    .dataSetId(candidate.getDataSetId()).name("dataset").build());
            candidate.setDataSetSchema(schema);
        }
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class)))
                .thenReturn(new MapResp(question, new SchemaMapInfo(), candidates));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenReturn(Response.from(AiMessage.from("invalid json")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenThrow(new IllegalStateException("model failed"))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenReturn(null);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            // A：必要性=true，拆解返回非法 JSON → tryDecompose 回退，先后记录必要性与拆解
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));
            // B：必要性=true，拆解模型抛异常 → 仅记录必要性，不记录拆解
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));
            // C：必要性=true，拆解返回 null → 记录拆解为 null
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));

            // 三次拆解尝试各记录一次必要性；非法 JSON 与 null 各记录一次拆解
            pipeline.verify(() -> KeyPipelineLogUtils.logTimedCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE_NECESSITY"), eq(question), anyString(),
                    eq("{\"needs_decompose\": true}"), anyLong()), times(3));
            pipeline.verify(() -> KeyPipelineLogUtils.logTimedCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE"), eq(question), anyString(),
                    eq("invalid json"), anyLong()));
            pipeline.verify(() -> KeyPipelineLogUtils.logTimedCall(any(Logger.class),
                    eq("QUERY_DECOMPOSE"), eq(question), anyString(), isNull(), anyLong()));
            pipeline.verifyNoMoreInteractions();
        }
    }

    /**
     * 验证 parseNecessityDecision 仅接受明确的 JSON 布尔值或裸布尔值。
     * 输入：JSON 对象（needs_decompose 为 true/false）、裸 true/false、单元素 JSON 数组，
     * 以及无法解析的输出（自然语言、字符串型布尔、多元素数组、空白、null）。
     * 断言：明确判定返回 TRUE/FALSE，其余一律返回 null 交由调用方保守处理。
     */
    @Test
    void parsesDecomposeNecessityDecision() {
        // JSON 对象中明确给出 true/false
        assertTrue(Boolean.TRUE.equals(parser.parseNecessityDecision(
                "{\"needs_decompose\": true, \"reason\": \"跨两个数据集需合并\"}")));
        assertTrue(Boolean.FALSE.equals(parser.parseNecessityDecision(
                "{\"needs_decompose\": false, \"reason\": \"单数据集单条SQL即可\"}")));
        // 裸布尔
        assertTrue(Boolean.TRUE.equals(parser.parseNecessityDecision("true")));
        assertTrue(Boolean.FALSE.equals(parser.parseNecessityDecision("false")));
        assertTrue(Boolean.FALSE.equals(parser.parseNecessityDecision(
                "[{\"needs_decompose\": false}]")));
        assertNull(parser.parseNecessityDecision("The answer is false"));
        assertNull(parser.parseNecessityDecision("{\"reason\":\"false\"}"));
        assertNull(parser.parseNecessityDecision("{\"needs_decompose\":\"false\"}"));
        assertNull(parser.parseNecessityDecision(
                "[{\"needs_decompose\": false}, {\"needs_decompose\": true}]"));
        // 无法解析 / 空
        assertNull(parser.parseNecessityDecision("无法判断"));
        assertNull(parser.parseNecessityDecision("   "));
        assertNull(parser.parseNecessityDecision(null));
    }

    /**
     * 验证候选数据集可能无法覆盖问题时的拆解警告：
     * 输入 agent 绑定数据集 10/20，mock LLM 依次返回 needs_decompose=true/false/无法解析，
     * 以及候选为空、仅回退候选两种 map 结果。
     * 断言：tryDecompose 均返回 false；仅 needs_decompose=false 时无警告，其余场景均设置 decompositionWarning。
     */
    @Test
    void warnsWhenInsufficientCandidatesMayNotCoverTheQuestion() {
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(10L).build();
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config)
                        .intercept(true).build()));
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("dataset").build());
        candidates.get(0).setDataSetSchema(schema);
        DataSetCandidateInfo fallbackCandidate = candidate(10L);
        fallbackCandidate.setDataSetSchema(schema);
        fallbackCandidate.setFallback(true);
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class)))
                .thenReturn(new MapResp("question", new SchemaMapInfo(),
                        Collections.singletonList(candidates.get(0))))
                .thenReturn(new MapResp("question", new SchemaMapInfo(),
                        Collections.singletonList(candidates.get(0))))
                .thenReturn(new MapResp("question", new SchemaMapInfo(),
                        Collections.singletonList(candidates.get(0))))
                .thenReturn(new MapResp("question", new SchemaMapInfo(), Collections.emptyList()))
                .thenReturn(new MapResp("question", new SchemaMapInfo(),
                        Collections.singletonList(fallbackCandidate)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": false}")))
                .thenReturn(Response.from(AiMessage.from("possibly false")));
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            for (int i = 0; i < 5; i++) {
                ParseContext context = new ParseContext(ChatParseReq.builder().queryText("问题")
                        .queryId((long) i).build(), new ChatParseResp((long) i));
                context.setAgent(agent);
                context.setAgentEnabled(true);
                Boolean result = (Boolean) ReflectionTestUtils.invokeMethod(
                        parser, "tryDecompose", context);
                if (i == 1) {
                    assertEquals(Boolean.FALSE, result);
                    assertNull(context.getDecompositionWarning());
                } else if (i == 3) {
                    // 第四轮：map 返回空候选且 recallFailed=false → 真正无匹配数据集，
                    // 拦截开启时 tryDecompose 返回 true 并分流到 OUT_OF_SCOPE 拒答，
                    // 不再走旧兜底链路。
                    assertEquals(Boolean.TRUE, result);
                    assertNull(context.getDecompositionWarning());
                    assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE,
                            context.getResponse().getBizStatus());
                } else {
                    assertEquals(Boolean.FALSE, result);
                    assertNotNull(context.getDecompositionWarning());
                }
            }
            verify(model, times(3)).generate(any(UserMessage.class));
        }
    }

    /**
     * 验证：QUERY_DECOMPOSE 发现真正无匹配数据集（空候选且 recallFailed=false），
     * 但拦截开关关闭时，走旁路（返回 false），不产生 OUT_OF_SCOPE 拒答状态。
     */
    @Test
    void bypassesNoMatchingDatasetGuardWhenInterceptionDisabled() {
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(10L).build();
        Agent agent = new Agent();
        agent.setId(5);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                // intercept 保持 null → 回退全局参数，默认 false=旁路
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class)))
                .thenReturn(new MapResp("question", new SchemaMapInfo(),
                        Collections.emptyList()));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.INTENT_ANALYSIS_INTERCEPT))
                .thenReturn("false");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            ParseContext context = new ParseContext(ChatParseReq.builder().queryText("问题")
                    .queryId(99L).build(), new ChatParseResp(99L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));
            assertEquals(IntentDecision.BizStatus.NONE,
                    context.getResponse().getBizStatus());
        }
    }

    /**
     * 验证 checkDecomposeNecessity 在采纳"无需拆解"结论前会检查问题的所有片段。
     * 输入：启用 QUERY_DECOMPOSE 的 agent、带 schema 的候选数据集，mock LLM 依次返回 7 次
     * needs_decompose 判定（含 false/true/无法解析），分别传入 7 个不同问题。
     * 断言：7 次调用按预期返回 TRUE/FALSE；LLM 共被调用 7 次，且第 3、5 次 prompt
     * 分别包含"候选缺失"与"不得虚构数据集"提示。
     */
    @Test
    void checksAllQuestionSegmentsBeforeAcceptingNegativeNecessityDecision() {
        ChatModelConfig config = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(10L).build();
        ChatApp app = ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build();
        Agent agent = new Agent();
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE, app));
        ParseContext context = new ParseContext(ChatParseReq.builder().build(), new ChatParseResp(1L));
        context.setAgent(agent);
        for (DataSetCandidateInfo candidate : candidates) {
            DataSetSchema schema = new DataSetSchema();
            schema.setDataSet(SchemaElement.builder().id(candidate.getDataSetId())
                    .dataSetId(candidate.getDataSetId()).name("dataset").build());
            candidate.setDataSetSchema(schema);
        }
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": false}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": false}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": false}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": true}")))
                .thenReturn(Response.from(AiMessage.from("{\"reason\":\"false\"}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\": false}")));
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(parser,
                    "checkDecomposeNecessity", context, app, config,
                    "过去30天访问次数最高的部门top3？周杰伦风格？", candidates));
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(parser,
                    "checkDecomposeNecessity", context, app, config,
                    "过去30天访问次数最高的部门top3？？", candidates));
            assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(parser,
                    "checkDecomposeNecessity", context, app, config,
                    "列出部门访问次数，另外列出歌曲播放量", candidates));
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(parser,
                    "checkDecomposeNecessity", context, app, config,
                    "各部门访问次数和访客数", candidates));
            assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(parser,
                    "checkDecomposeNecessity", context, app, config,
                    "关联两个数据集后计算指标", candidates));
            assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(parser,
                    "checkDecomposeNecessity", context, app, config,
                    "各部门访问次数", candidates));
            assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(parser,
                    "checkDecomposeNecessity", context, app, config,
                    "统计 https://example.com/page?id=1 的访问次数", candidates));
            ArgumentCaptor<UserMessage> prompts = ArgumentCaptor.forClass(UserMessage.class);
            verify(model, times(7)).generate(prompts.capture());
            assertTrue(prompts.getAllValues().get(2).singleText().contains("候选缺失"));
            assertTrue(prompts.getAllValues().get(4).singleText().contains("不得虚构数据集"));
        }
    }

    private DataSetCandidateInfo candidate(long dataSetId) {
        DataSetCandidateInfo candidate = new DataSetCandidateInfo();
        candidate.setDataSetId(dataSetId);
        return candidate;
    }

    private DataSetSchema schemaWithDimension(String name, String bizName) {
        DataSetSchema schema = new DataSetSchema();
        schema.setDimensions(Collections.singleton(
                SchemaElement.builder().name(name).bizName(bizName).build()));
        return schema;
    }

    private SubQuestion subQuestion(int id, long dataSetId, String question) {
        SubQuestion subQuestion = new SubQuestion();
        subQuestion.setId(id);
        subQuestion.setDataSetId(dataSetId);
        subQuestion.setRewrittenQuestion(question);
        return subQuestion;
    }

    private SemanticParseInfo executableParse(long dataSetId, double score) {
        SemanticParseInfo parse = new SemanticParseInfo();
        parse.setDataSet(SchemaElement.builder().id(dataSetId).dataSetId(dataSetId).build());
        parse.setScore(score);
        parse.getSqlInfo().setQuerySQL("SELECT 1 FROM t_" + dataSetId);
        return parse;
    }

    // ---------- INTENT_ANALYSIS ----------

    private ChatModelConfig modelConfig(long timeOut) {
        return ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").modelName("test").timeOut(timeOut).build();
    }

    private Agent intentAgent(ChatApp app) {
        Agent agent = new Agent();
        agent.setId(1);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setName("数据查询助手");
        agent.setDescription("基于现有数据集回答指标、维度和筛选问题");
        if (app != null) {
            agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_INTENT_ANALYSIS, app));
        }
        return agent;
    }

    private ParseContext intentContext(Agent agent) {
        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("问题").queryId(1L).build(),
                new ChatParseResp(1L));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        return context;
    }

    private ChatApp intentApp() {
        return ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(modelConfig(10L)).build();
    }

    private ChatApp intentAppWithIntercept(Boolean intercept) {
        return ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(modelConfig(10L)).intercept(intercept).build();
    }

    @Test
    void plannerInterceptsGreetingBeforeAnySchemaRecall() {
        Agent agent = intentAgent(null);
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_QUERY_PLANNER, intentAppWithIntercept(true));
        apps.put(NL2SQLParser.APP_KEY_MULTI_TURN, ChatApp.builder().enable(true).build());
        agent.setChatAppConfig(apps);
        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("你好").chatId(1).queryId(12L).build(), new ChatParseResp(12L));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"问候\"}")));
        ChatLayerService service = mock(ChatLayerService.class);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            parser.parse(context);
            assertEquals(IntentDecision.BizStatus.NON_DATA_QUERY,
                    context.getResponse().getBizStatus());
            verify(service, times(0)).map(any(QueryNLReq.class));
            verify(model, times(1)).generate(any(UserMessage.class));
        }
    }

    @Test
    void disabledPlannerDoesNotOverrideLegacyNoMatchPolicy() {
        Agent agent = intentAgent(null);
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                ChatApp.builder().enable(false).intercept(false).build());
        apps.put(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).intercept(true).build());
        agent.setChatAppConfig(apps);
        assertTrue(parser.shouldRejectNoMatchingDataset(agent));
    }

    @Test
    void plannerBypassDoesNotUseTheIndependentNoMatchRejectDefault() {
        Agent agent = intentAgent(null);
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(false)));
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                + "{\"id\":1,\"source\":\"查天气\",\"description\":\"查天气\"}]}")));
        MapResp noMatch = new MapResp("查天气", new SchemaMapInfo(), Collections.emptyList());
        noMatch.setNoMatchingDataSet(true);
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(noMatch);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("查天气").queryId(13L).build(), new ChatParseResp(13L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            parser.parse(context);
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
            assertEquals(ParseResp.ParseState.FAILED, context.getResponse().getState());
            verify(service, times(1)).map(any(QueryNLReq.class));
            verify(service, times(0)).parse(any(QueryNLReq.class));
        }
    }

    @Test
    void plannerRechecksRewrittenFollowupWithoutChangingTheOriginalQuestion() {
        Agent agent = intentAgent(null);
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_QUERY_PLANNER, intentAppWithIntercept(true));
        apps.put(NL2SQLParser.APP_KEY_MULTI_TURN, ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(modelConfig(10L)).prompt("{{current_question}} {{history_question}}")
                .build());
        agent.setChatAppConfig(apps);
        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).build());
        lastParse.getSqlInfo().setCorrectedS2SQL("select 营收 from 企业");
        lastParse.setElementMatches(Collections.emptyList());
        QueryResult lastResult = new QueryResult();
        lastResult.setQueryState(QueryState.SUCCESS);
        QueryResp history = new QueryResp();
        history.setQueryText("去年营收");
        history.setQueryResult(lastResult);
        history.setParseInfos(Collections.singletonList(lastParse));
        ChatManageService historyService = mock(ChatManageService.class);
        when(historyService.getChatQueries(7)).thenReturn(Collections.singletonList(history));
        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);
        ChatLayerService service = mock(ChatLayerService.class);
        List<String> mappedQuestions = new java.util.ArrayList<>();
        when(service.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            mappedQuestions.add(req.getQueryText());
            SchemaMapInfo matches = new SchemaMapInfo();
            matches.setMatchedElements(10L, Collections.emptyList());
            return new MapResp(req.getQueryText(), matches, Collections.singletonList(candidate));
        });
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"UNCERTAIN\"}")))
                .thenReturn(Response.from(AiMessage.from("查询去年营收按部门")))
                .thenReturn(Response.from(AiMessage.from(
                        "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                        + "{\"id\":1,\"source\":\"去年营收\",\"description\":\"查询去年营收按部门\"}]}")));
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> configs =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(historyService);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class))).thenReturn(model);
            configs.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(any(ChatApp.class))).thenReturn(modelConfig(10L));
            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("按部门呢？").chatId(7).queryId(14L).build(), new ChatParseResp(14L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            assertFalse(parser.tryIntentAnalysis(context));
            assertEquals("按部门呢？", context.getRequest().getQueryText());
            assertEquals("查询去年营收按部门", context.resolveEffectiveQueryText());
            assertTrue(context.isSkipRewriteMultiTurn());
            assertFalse(context.isPlanUncertain());
            verify(service, times(2)).map(any(QueryNLReq.class));
            assertEquals(Arrays.asList("按部门呢？", "查询去年营收按部门"), mappedQuestions);
        }
    }

    @Test
    void recallFailureRemainsUncertainEvenWhenSomeCandidatesExist() {
        IntentDecision.Requirement requirement = new IntentDecision.Requirement();
        requirement.setId(1);
        requirement.setSource("利润");
        requirement.setDescription("利润");
        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        assertEquals(IntentDecision.CoverageState.UNCERTAIN,
                parser.judgeSingleRequirementCoverage(requirement,
                        Collections.singletonList(candidate), true, false).getState());
    }

    @Test
    void refusesToSilentlyDropUnsupportedRequirementsAtTheSubquestionLimit() {
        List<SubQuestion> subQuestions = new java.util.ArrayList<>();
        for (int id = 1; id <= 8; id++) {
            subQuestions.add(subQuestion(id, 10L, "问题" + id));
        }
        IntentDecision.IntentAnalysisResult result = new IntentDecision.IntentAnalysisResult();
        IntentDecision.RequirementCoverage unsupported = new IntentDecision.RequirementCoverage();
        unsupported.setRequirementId(9);
        unsupported.setDescription("超出范围的问题");
        unsupported.setState(IntentDecision.CoverageState.UNSUPPORTED);
        result.setCoverages(Collections.singletonList(unsupported));
        assertThrows(IllegalStateException.class, () -> ReflectionTestUtils.invokeMethod(parser,
                "appendUnsupportedSubQuestions", subQuestions, result));
        assertEquals(8, subQuestions.size());
    }

    @Test
    void plannerSplitsSupportedAndUnsupportedRequirementsForOneConfiguredDataset() {
        Agent agent = intentAgent(null);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(true)));
        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            MapResp response = new MapResp(req.getQueryText(), new SchemaMapInfo(),
                    req.getQueryText().contains("利润") ? Collections.singletonList(candidate)
                            : Collections.emptyList());
            if (response.getDataSetCandidates().isEmpty()) {
                response.setNoMatchingDataSet(true);
            }
            return response;
        });
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            ParseResp response = new ParseResp("利润");
            response.setState(ParseResp.ParseState.COMPLETED);
            response.setSelectedParses(Collections.singletonList(executableParse(10L, 1.0)));
            return response;
        });
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(Response.from(AiMessage.from(
                "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                + "{\"id\":1,\"source\":\"利润\",\"description\":\"查询利润\"},"
                + "{\"id\":2,\"source\":\"天气\",\"description\":\"查询天气\"}]}")));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("3");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER)).thenReturn("0");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(any(), any(), anyInt())).thenReturn(Collections.emptyList());
        EmbeddingConfig embedding = mock(EmbeddingConfig.class);
        when(embedding.getMemoryCollectionName(any())).thenReturn("test");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embedding);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("利润和天气").queryId(22L).build(), new ChatParseResp(22L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            parser.parse(context);
            assertEquals(IntentDecision.BizStatus.PARTIAL, context.getResponse().getBizStatus());
            assertEquals(2, context.getResponse().getSubQuestionGroups().size());
            assertEquals(SubQuestionGroup.GroupStatus.SUCCEEDED,
                    context.getResponse().getSubQuestionGroups().get(0).getStatus());
            assertEquals(SubQuestionGroup.GroupStatus.FAILED,
                    context.getResponse().getSubQuestionGroups().get(1).getStatus());
            verify(service, times(2)).map(any(QueryNLReq.class));

            QueryFilter missingFilter = new QueryFilter();
            missingFilter.setName("不存在的维度");
            QueryFilters filters = new QueryFilters();
            filters.setFilters(Collections.singletonList(missingFilter));
            ParseContext filtered = new ParseContext(ChatParseReq.builder().queryText("利润和天气")
                    .queryId(23L).queryFilters(filters).build(), new ChatParseResp(23L));
            filtered.setAgent(agent);
            filtered.setAgentEnabled(true);
            parser.parse(filtered);
            assertEquals(ParseResp.ParseState.FAILED, filtered.getResponse().getState());
            assertEquals("FAILED", filtered.getResponse().getDecompositionStatus());
            assertNull(filtered.getResponse().getDecompositionWarning());
            verify(service, times(1)).parse(any(QueryNLReq.class));
        }
    }

    @Test
    void plannerCanExecuteMultipleStepsOnOneDataset() {
        Agent agent = intentAgent(null);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(true)));
        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(new MapResp("查利润再查营收",
                new SchemaMapInfo(), Collections.singletonList(candidate)));
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            ParseResp response = new ParseResp("子问题");
            response.setState(ParseResp.ParseState.COMPLETED);
            response.setSelectedParses(Collections.singletonList(executableParse(10L, 1.0)));
            return response;
        });
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"DATA_QUERY\","
                        + "\"requirements\":[{\"id\":1,\"source\":\"查利润再查营收\","
                        + "\"description\":\"查利润再查营收\"}]}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\":true}")))
                .thenReturn(Response.from(AiMessage.from("[{\"id\":1,\"dataSetId\":10,"
                        + "\"rewrittenQuestion\":\"查利润\"},{\"id\":2,\"dataSetId\":10,"
                        + "\"rewrittenQuestion\":\"查营收\"}]")));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("3");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER)).thenReturn("0");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(any(), any(), anyInt())).thenReturn(Collections.emptyList());
        EmbeddingConfig embedding = mock(EmbeddingConfig.class);
        when(embedding.getMemoryCollectionName(any())).thenReturn("test");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embedding);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class))).thenReturn(model);
            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("查利润再查营收").queryId(24L).build(), new ChatParseResp(24L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            parser.parse(context);
            assertEquals("SUCCEEDED", context.getResponse().getDecompositionStatus());
            assertEquals(2, context.getResponse().getSubQuestionGroups().size());
            verify(service, times(1)).map(any(QueryNLReq.class));
            verify(service, times(2)).parse(any(QueryNLReq.class));
            verify(model, times(3)).generate(any(UserMessage.class));
        }
    }

    @Test
    void noneConfiguredAgentDoesNotRecallAndDoesNotLeakPluginDatasetInIntro() {
        Agent interceptAgent = new Agent();
        interceptAgent.setId(30);
        interceptAgent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[]},"
                + "{\"type\":\"PLUGIN\",\"dataSetIds\":[99]}]}");
        interceptAgent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(true)));

        Agent bypassAgent = new Agent();
        bypassAgent.setId(31);
        bypassAgent.setToolConfig(interceptAgent.getToolConfig());
        bypassAgent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(false)));

        ChatLayerService service = mock(ChatLayerService.class);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);

            ParseContext intercepted = new ParseContext(ChatParseReq.builder()
                    .queryText("查营收").queryId(25L).build(), new ChatParseResp(25L));
            intercepted.setAgent(interceptAgent);
            intercepted.setAgentEnabled(true);
            parser.parse(intercepted);
            assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE,
                    intercepted.getResponse().getBizStatus());
            assertEquals("当前数据范围内暂无可用数据集。",
                    intercepted.getResponse().getDataScopeIntro());

            ParseContext bypassed = new ParseContext(ChatParseReq.builder()
                    .queryText("查营收").queryId(26L).build(), new ChatParseResp(26L));
            bypassed.setAgent(bypassAgent);
            bypassed.setAgentEnabled(true);
            parser.parse(bypassed);
            assertEquals(IntentDecision.BizStatus.NONE, bypassed.getResponse().getBizStatus());
            assertEquals(ParseResp.ParseState.FAILED, bypassed.getResponse().getState());
            assertTrue(bypassed.isNoMatchingDataSet());

            verify(service, times(0)).map(any(QueryNLReq.class));
            verify(service, times(0)).parse(any(QueryNLReq.class));
        }
    }

    @Test
    void singleCandidatePartialFailureDoesNotFallThroughToNecessityOrClearWarning() {
        Agent agent = intentAgent(null);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(true)));

        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);
        SchemaElementMatch match = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(101L).dataSetId(10L).name("利润")
                        .bizName("profit").type(SchemaElementType.METRIC).build())
                .word("利润").detectWord("利润").similarity(1.0).build();
        candidate.setElementMatches(Collections.singletonList(match));

        IntentDecision.Requirement supportedReq = new IntentDecision.Requirement();
        supportedReq.setId(1);
        supportedReq.setSource("利润");
        supportedReq.setDescription("查询利润");
        IntentDecision.Requirement oversizedReq = new IntentDecision.Requirement();
        oversizedReq.setId(2);
        oversizedReq.setSource("天气");
        oversizedReq.setDescription("a".repeat(NL2SQLParser.MAX_DECOMPOSE_QUESTION_LENGTH + 1));

        IntentDecision.RequirementCoverage supportedCov = new IntentDecision.RequirementCoverage();
        supportedCov.setRequirementId(1);
        supportedCov.setState(IntentDecision.CoverageState.SUPPORTED);
        supportedCov.setSupportedDataSetIds(Collections.singletonList(10L));
        IntentDecision.RequirementCoverage unsupportedCov = new IntentDecision.RequirementCoverage();
        unsupportedCov.setRequirementId(2);
        unsupportedCov.setState(IntentDecision.CoverageState.UNSUPPORTED);

        IntentDecision.IntentAnalysisResult intentResult = new IntentDecision.IntentAnalysisResult();
        intentResult.setIntent(IntentDecision.IntentType.DATA_QUERY);
        intentResult.setRequirements(Arrays.asList(supportedReq, oversizedReq));
        intentResult.setCoverages(Arrays.asList(supportedCov, unsupportedCov));

        ParseContext context = new ParseContext(ChatParseReq.builder()
                .queryText("利润和天气").queryId(27L).build(), new ChatParseResp(27L));
        context.setAgent(agent);
        context.setAgentEnabled(true);
        context.setIntentResult(intentResult);
        context.getResponse().setBizStatus(IntentDecision.BizStatus.PARTIAL);
        context.cacheIntentMap(new MapResp("利润和天气", new SchemaMapInfo(),
                Collections.singletonList(candidate)), "利润和天气", Collections.singleton(10L));

        ChatLayerService service = mock(ChatLayerService.class);
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            assertFalse(QueryPlanner.executeDecomposition(parser, context));
            assertFalse(context.isSingleStep());
            assertNotNull(context.getDecompositionWarning());
            assertEquals(IntentDecision.BizStatus.PARTIAL, context.getResponse().getBizStatus());
            assertNotNull(context.getDecomposeMatchedParse());
            verify(model, times(0)).generate(any(UserMessage.class));
        }
    }

    @Test
    void rewriteCacheReusedOnlyForUnchangedSingleRequirementAndNeverForMultiRequirement() {
        Agent agent = intentAgent(null);
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_QUERY_PLANNER, intentAppWithIntercept(true));
        apps.put(NL2SQLParser.APP_KEY_MULTI_TURN, ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(modelConfig(10L)).prompt("{{current_question}} {{history_question}}")
                .build());
        agent.setChatAppConfig(apps);

        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).build());
        lastParse.getSqlInfo().setCorrectedS2SQL("select 营收 from 企业");
        lastParse.setElementMatches(Collections.emptyList());
        QueryResult lastResult = new QueryResult();
        lastResult.setQueryState(QueryState.SUCCESS);
        QueryResp history = new QueryResp();
        history.setQueryText("去年营收");
        history.setQueryResult(lastResult);
        history.setParseInfos(Collections.singletonList(lastParse));
        ChatManageService historyService = mock(ChatManageService.class);
        when(historyService.getChatQueries(8)).thenReturn(Collections.singletonList(history));

        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);

        ChatLayerService singleService = mock(ChatLayerService.class);
        when(singleService.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            SchemaMapInfo matches = new SchemaMapInfo();
            matches.setMatchedElements(10L, Collections.emptyList());
            return new MapResp(req.getQueryText(), matches, Collections.singletonList(candidate));
        });
        ChatLanguageModel singleModel = mock(ChatLanguageModel.class);
        when(singleModel.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"DATA_QUERY\","
                        + "\"requirements\":[{\"id\":1,\"source\":\"查利润\",\"description\":\"查利润\"}]}")))
                .thenReturn(Response.from(AiMessage.from("查利润")));

        ChatLayerService multiService = mock(ChatLayerService.class);
        List<String> multiMappedTexts = new java.util.ArrayList<>();
        when(multiService.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            multiMappedTexts.add(req.getQueryText());
            SchemaMapInfo matches = new SchemaMapInfo();
            matches.setMatchedElements(10L, Collections.emptyList());
            return new MapResp(req.getQueryText(), matches, Collections.singletonList(candidate));
        });
        ChatLanguageModel multiModel = mock(ChatLanguageModel.class);
        when(multiModel.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"DATA_QUERY\","
                        + "\"requirements\":["
                        + "{\"id\":1,\"source\":\"查利润\",\"description\":\"查利润\"},"
                        + "{\"id\":2,\"source\":\"查营收\",\"description\":\"查营收\"}]}")))
                .thenReturn(Response.from(AiMessage.from("查利润和查营收")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> configs =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(historyService);
            configs.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(any(ChatApp.class))).thenReturn(modelConfig(10L));

            // Single requirement + unchanged rewrite -> reuses rewrite MapResp (only 1 map call)
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(singleService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(singleModel);
            ParseContext singleContext = new ParseContext(ChatParseReq.builder()
                    .queryText("查利润").chatId(8).queryId(28L).build(), new ChatParseResp(28L));
            singleContext.setAgent(agent);
            singleContext.setAgentEnabled(true);
            assertFalse(parser.tryIntentAnalysis(singleContext));
            verify(singleService, times(1)).map(any(QueryNLReq.class));

            // Multi-requirement + unchanged rewrite -> must NOT reuse whole-sentence snapshot
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(multiService);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(multiModel);
            ParseContext multiContext = new ParseContext(ChatParseReq.builder()
                    .queryText("查利润和查营收").chatId(8).queryId(29L).build(), new ChatParseResp(29L));
            multiContext.setAgent(agent);
            multiContext.setAgentEnabled(true);
            assertFalse(parser.tryIntentAnalysis(multiContext));
            verify(multiService, times(3)).map(any(QueryNLReq.class));
            assertEquals(Arrays.asList("查利润和查营收", "查利润", "查营收"), multiMappedTexts);
        }
    }

    @Test
    void rewrittenFollowupFlowsToStage1ExemplarsAndStage2WithoutMutatingOriginalRequest() {
        Agent agent = intentAgent(null);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_QUERY_PLANNER, intentAppWithIntercept(true));
        apps.put(NL2SQLParser.APP_KEY_MULTI_TURN, ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(modelConfig(10L)).prompt("{{current_question}} {{history_question}}")
                .build());
        agent.setChatAppConfig(apps);

        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).build());
        lastParse.getSqlInfo().setCorrectedS2SQL("select 营收 from 企业");
        lastParse.setElementMatches(Collections.emptyList());
        QueryResult lastResult = new QueryResult();
        lastResult.setQueryState(QueryState.SUCCESS);
        QueryResp history = new QueryResp();
        history.setQueryText("去年营收");
        history.setQueryResult(lastResult);
        history.setParseInfos(Collections.singletonList(lastParse));
        ChatManageService historyService = mock(ChatManageService.class);
        when(historyService.getChatQueries(9)).thenReturn(Collections.singletonList(history));

        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);
        SchemaElementMatch match = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(101L).dataSetId(10L).name("营收")
                        .bizName("revenue").type(SchemaElementType.METRIC).build())
                .word("营收").detectWord("营收").similarity(1.0).build();
        candidate.setElementMatches(Collections.singletonList(match));

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            SchemaMapInfo matches = new SchemaMapInfo();
            matches.setMatchedElements(10L, Collections.singletonList(match));
            return new MapResp(req.getQueryText(), matches, Collections.singletonList(candidate));
        });
        ArgumentCaptor<QueryNLReq> parseCaptor = ArgumentCaptor.forClass(QueryNLReq.class);
        when(service.parse(parseCaptor.capture())).thenAnswer(invocation -> {
            ParseResp resp = new ParseResp("查询去年营收按部门");
            resp.setState(ParseResp.ParseState.COMPLETED);
            resp.setSelectedParses(Collections.singletonList(executableParse(10L, 1.0)));
            return resp;
        });

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"UNCERTAIN\"}")))
                .thenReturn(Response.from(AiMessage.from("查询去年营收按部门")))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"DATA_QUERY\","
                        + "\"requirements\":[{\"id\":1,\"source\":\"去年营收\","
                        + "\"description\":\"查询去年营收按部门\"}]}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\":false}")));

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("3");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(any(), any(), anyInt())).thenReturn(Collections.emptyList());
        EmbeddingConfig embedding = mock(EmbeddingConfig.class);
        when(embedding.getMemoryCollectionName(any())).thenReturn("test_mem");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> configs =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(historyService);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embedding);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            configs.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(any(ChatApp.class))).thenReturn(modelConfig(10L));

            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("按部门呢？").chatId(9).queryId(30L).build(), new ChatParseResp(30L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            parser.parse(context);

            assertEquals("按部门呢？", context.getRequest().getQueryText());
            assertEquals("查询去年营收按部门", context.resolveEffectiveQueryText());
            assertEquals(ParseResp.ParseState.COMPLETED, context.getResponse().getState());
            verify(exemplars, times(1)).recallExemplars("test_mem", "查询去年营收按部门", 3);
            assertEquals("查询去年营收按部门", parseCaptor.getValue().getQueryText());
            verify(service, times(1)).parse(any(QueryNLReq.class));
        }
    }

    @Test
    void planUncertainSkipsRedundantMapAndPreventsDownstreamOutOfScopeOverwrite() {
        Agent agent = intentAgent(null);
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(true)));

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"UNCERTAIN\"}")));

        ParseResp stage1NoMatch = new ParseResp("按部门呢");
        stage1NoMatch.setState(ParseResp.ParseState.FAILED);
        stage1NoMatch.setNoMatchingDataSet(true);
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.parse(any(QueryNLReq.class))).thenReturn(stage1NoMatch);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("按部门呢").queryId(31L).build(), new ChatParseResp(31L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            parser.parse(context);

            assertTrue(context.isPlanUncertain());
            assertEquals(IntentDecision.BizStatus.NEED_CLARIFICATION,
                    context.getResponse().getBizStatus());
            assertEquals(ParseResp.ParseState.FAILED, context.getResponse().getState());
            verify(service, times(0)).map(any(QueryNLReq.class));
            verify(service, times(1)).parse(any(QueryNLReq.class));
            verify(model, times(1)).generate(any(UserMessage.class));
        }
    }

    @Test
    void subQuestionFailureWithoutFiltersFallsBackOnceWithoutReenteringPlanning() {
        Agent agent = intentAgent(null);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                intentAppWithIntercept(true)));

        DataSetCandidateInfo candidate = candidate(10L);
        candidate.setScore(90);
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("企业").build());
        candidate.setDataSetSchema(schema);
        SchemaElementMatch match = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(101L).dataSetId(10L).name("利润")
                        .bizName("profit").type(SchemaElementType.METRIC).build())
                .word("利润").detectWord("利润").similarity(1.0).build();
        candidate.setElementMatches(Collections.singletonList(match));

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(new MapResp("查利润再查营收",
                new SchemaMapInfo(), Collections.singletonList(candidate)));
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            ParseResp resp = new ParseResp(req.getQueryText());
            if (req.isDecompositionChild()) {
                resp.setState(ParseResp.ParseState.FAILED);
                resp.setSelectedParses(Collections.emptyList());
                return resp;
            }
            resp.setState(ParseResp.ParseState.COMPLETED);
            resp.setSelectedParses(Collections.singletonList(executableParse(10L, 1.0)));
            return resp;
        });

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from("{\"intent\":\"DATA_QUERY\","
                        + "\"requirements\":[{\"id\":1,\"source\":\"查利润再查营收\","
                        + "\"description\":\"查利润再查营收\"}]}")))
                .thenReturn(Response.from(AiMessage.from("{\"needs_decompose\":true}")))
                .thenReturn(Response.from(AiMessage.from("[{\"id\":1,\"dataSetId\":10,"
                        + "\"rewrittenQuestion\":\"查利润\"},{\"id\":2,\"dataSetId\":10,"
                        + "\"rewrittenQuestion\":\"查营收\"}]")));

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("3");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("0");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(any(), any(), anyInt())).thenReturn(Collections.emptyList());
        EmbeddingConfig embedding = mock(EmbeddingConfig.class);
        when(embedding.getMemoryCollectionName(any())).thenReturn("test");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embedding);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("查利润再查营收").queryId(32L).build(), new ChatParseResp(32L));
            context.setAgent(agent);
            context.setAgentEnabled(true);
            parser.parse(context);

            assertEquals(ParseResp.ParseState.COMPLETED, context.getResponse().getState());
            assertNotNull(context.getResponse().getDecompositionWarning());
            assertTrue(context.getResponse().getSubQuestionGroups().isEmpty());
            // 1 map call in planner, 2 child parse attempts + 1 fallback Stage 2 parse, 3 planner LLM calls
            verify(service, times(1)).map(any(QueryNLReq.class));
            verify(service, times(3)).parse(any(QueryNLReq.class));
            verify(model, times(3)).generate(any(UserMessage.class));
        }
    }

    @Test
    void reportsWhyIntentAnalysisIsSkipped() {
        ParseContext context = intentContext(new Agent());
        assertNotNull(parser.intentSkipReason(context));

        Agent agent = intentAgent(intentApp());
        context = intentContext(agent);
        assertNull(parser.intentSkipReason(context));

        context.getRequest().setDataSetId(1L);
        assertEquals("request specifies a dataset", parser.intentSkipReason(context));
        context.getRequest().setDataSetId(null);
        context.getRequest().setDecompositionChild(true);
        assertEquals("request is a decomposition child", parser.intentSkipReason(context));
        context.getRequest().setDecompositionChild(false);
        context.getRequest().setDisableLLM(true);
        assertEquals("LLM is disabled for this request", parser.intentSkipReason(context));
    }

    @Test
    void parsesIntentOutputIntoRequirements() {
        String question = "查询各部门销售额，另外计算歌曲播放量";
        String output = "{\"intent\":\"DATA_QUERY\","
                + "\"requirements\":[{\"id\":1,\"source\":\"查询各部门销售额\",\"description\":\"各部门销售额\"},"
                + "{\"id\":2,\"source\":\"歌曲播放量\",\"description\":\"歌曲播放量\"}],"
                + "\"reason\":\"两个独立需求\"}";
        IntentDecision.IntentAnalysisResult result =
                parser.parseIntentOutput(question, output);
        assertEquals(IntentDecision.IntentType.DATA_QUERY, result.getIntent());
        assertEquals(2, result.getRequirements().size());
        assertEquals(Integer.valueOf(1), result.getRequirements().get(0).getId());
        assertFalse(result.isUncertain());

        // 非数据查询允许空需求
        IntentDecision.IntentAnalysisResult nonData =
                parser.parseIntentOutput("你好", "{\"intent\":\"NON_DATA_QUERY\"}");
        assertEquals(IntentDecision.IntentType.NON_DATA_QUERY, nonData.getIntent());
        assertFalse(nonData.isUncertain());

        // source 不在原文中 → uncertain
        IntentDecision.IntentAnalysisResult fabricated =
                parser.parseIntentOutput("查询各部门销售额",
                        "{\"intent\":\"DATA_QUERY\",\"requirements\":[{\"id\":1,"
                                + "\"source\":\"虚构字段\",\"description\":\"虚构\"}]}");
        assertTrue(fabricated.isUncertain());

        // source 在原文中出现两次 → uncertain
        IntentDecision.IntentAnalysisResult repeated =
                parser.parseIntentOutput("查询销售额查询销售额",
                        "{\"intent\":\"DATA_QUERY\",\"requirements\":[{\"id\":1,"
                                + "\"source\":\"查询销售额\",\"description\":\"销售额\"}]}");
        assertTrue(repeated.isUncertain());

        // DATA_QUERY 无需求 → uncertain
        IntentDecision.IntentAnalysisResult noRequirements =
                parser.parseIntentOutput("销售额", "{\"intent\":\"DATA_QUERY\"}");
        assertTrue(noRequirements.isUncertain());

        // 非法输出
        IntentDecision.IntentAnalysisResult invalid =
                parser.parseIntentOutput("销售额", "不是 JSON");
        assertEquals(IntentDecision.IntentType.UNCERTAIN, invalid.getIntent());
        assertTrue(invalid.isUncertain());

        // 空输出
        IntentDecision.IntentAnalysisResult blank =
                parser.parseIntentOutput("销售额", null);
        assertEquals(IntentDecision.IntentType.UNCERTAIN, blank.getIntent());
        assertTrue(blank.isUncertain());
    }

    @Test
    void judgesCoverageWithThreeStates() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("ds").build());
        candidates.get(0).setDataSetSchema(schema);
        candidates.get(0).setScore(90.0);
        candidates.get(1).setDataSetSchema(schema);
        candidates.get(1).setScore(85.0);
        List<IntentDecision.Requirement> requirements = Arrays.asList(
                requirement(1, "销售额"),
                requirement(2, "对比两个数据集的比例"));

        // 1) 候选为空但真实无匹配（recallFailed=false，LLM 明确返回 []）→ 均 UNSUPPORTED
        List<IntentDecision.RequirementCoverage> none =
                parser.judgeCoverage(requirements, Collections.emptyList(),
                        false, Collections.emptySet());
        assertEquals(2, none.size());
        assertTrue(none.stream().allMatch(coverage ->
                coverage.getState() == IntentDecision.CoverageState.UNSUPPORTED));

        // 1b) 候选为空且召回失败（recallFailed=true）→ 均 UNCERTAIN
        List<IntentDecision.RequirementCoverage> failedRecall =
                parser.judgeCoverage(requirements, Collections.emptyList(),
                        true, Collections.emptySet());
        assertTrue(failedRecall.stream().allMatch(coverage ->
                coverage.getState() == IntentDecision.CoverageState.UNCERTAIN));

        // 2) 普通高分候选 → SUPPORTED；跨数据集"比例"需求 → UNSUPPORTED
        List<IntentDecision.RequirementCoverage> supported = parser.judgeCoverage(
                requirements, candidates, false, Collections.emptySet());
        assertEquals(IntentDecision.CoverageState.SUPPORTED,
                supported.get(0).getState());
        assertEquals(IntentDecision.CoverageState.UNSUPPORTED,
                supported.get(1).getState());
        assertEquals(Arrays.asList(10L, 20L), supported.get(0).getSupportedDataSetIds());

        // 3) fallback 候选 → UNCERTAIN
        DataSetCandidateInfo fallback = candidate(10L);
        fallback.setDataSetSchema(schema);
        fallback.setFallback(true);
        List<IntentDecision.RequirementCoverage> fallbackCoverage =
                parser.judgeCoverage(Collections.singletonList(
                        requirement(1, "销售额")),
                        Collections.singletonList(fallback), false, Collections.emptySet());
        assertEquals(IntentDecision.CoverageState.UNCERTAIN,
                fallbackCoverage.get(0).getState());
        assertTrue(fallbackCoverage.get(0).isFallback());

        // 4) 低分候选（<60）→ UNCERTAIN
        DataSetCandidateInfo low = candidate(10L);
        low.setDataSetSchema(schema);
        low.setScore(30.0);
        List<IntentDecision.RequirementCoverage> lowCoverage =
                parser.judgeCoverage(Collections.singletonList(
                        requirement(1, "销售额")),
                        Collections.singletonList(low), false, Collections.emptySet());
        assertEquals(IntentDecision.CoverageState.UNCERTAIN,
                lowCoverage.get(0).getState());

        // 5) 无明确匹配依据候选（<=19）→ UNSUPPORTED，可触发 OUT_OF_SCOPE
        DataSetCandidateInfo noMatch = candidate(10L);
        noMatch.setDataSetSchema(schema);
        noMatch.setScore(10.0);
        List<IntentDecision.RequirementCoverage> noMatchCoverage =
                parser.judgeCoverage(Collections.singletonList(
                        requirement(1, "员工工资")),
                        Collections.singletonList(noMatch), false, Collections.emptySet());
        assertEquals(IntentDecision.CoverageState.UNSUPPORTED,
                noMatchCoverage.get(0).getState());

        // 6) 低分真实候选 + fallback 兜底 → 真实候选无匹配依据时仍判 UNSUPPORTED（兜底不构成匹配证据）
        DataSetCandidateInfo noMatchWithFallback = candidate(10L);
        noMatchWithFallback.setDataSetSchema(schema);
        noMatchWithFallback.setScore(10.0);
        DataSetCandidateInfo fallbackMixed = candidate(20L);
        fallbackMixed.setDataSetSchema(schema);
        fallbackMixed.setFallback(true);
        List<IntentDecision.RequirementCoverage> mixedCoverage =
                parser.judgeCoverage(Collections.singletonList(
                        requirement(1, "员工工资")),
                        Arrays.asList(noMatchWithFallback, fallbackMixed),
                        false, Collections.emptySet());
        assertEquals(IntentDecision.CoverageState.UNSUPPORTED,
                mixedCoverage.get(0).getState());
    }

    @Test
    void filtersCoverageCandidatesByAuthorization() {
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("ds").build());
        DataSetCandidateInfo inside = candidate(10L);
        inside.setDataSetSchema(schema);
        inside.setScore(90.0);
        DataSetCandidateInfo outside = candidate(30L);
        outside.setDataSetSchema(schema);
        outside.setScore(95.0);

        IntentDecision.IntentAnalysisResult result = new IntentDecision.IntentAnalysisResult();
        List<DataSetCandidateInfo> filtered = parser.filterCoverageCandidates(
                Arrays.asList(inside, outside), Collections.singleton(10L), false, result);
        assertEquals(Collections.singletonList(inside), filtered);
        assertFalse(result.isUncertain());

        // 授权范围内无候选 → uncertain，且越权候选被过滤不泄漏
        IntentDecision.IntentAnalysisResult emptyResult = new IntentDecision.IntentAnalysisResult();
        List<DataSetCandidateInfo> none = parser.filterCoverageCandidates(
                Collections.singletonList(outside), Collections.singleton(10L), false, emptyResult);
        assertTrue(none.isEmpty());
        assertTrue(emptyResult.isUncertain());

        // 候选为空但召回失败（recallFailed=true）→ uncertain
        IntentDecision.IntentAnalysisResult failedRecall = new IntentDecision.IntentAnalysisResult();
        assertTrue(parser.filterCoverageCandidates(Collections.emptyList(),
                Collections.emptySet(), true, failedRecall).isEmpty());
        assertTrue(failedRecall.isUncertain());

        // 候选为空但真实无匹配（recallFailed=false）→ 不标记 uncertain，留给覆盖判定判 UNSUPPORTED
        IntentDecision.IntentAnalysisResult genuineNoMatch = new IntentDecision.IntentAnalysisResult();
        assertTrue(parser.filterCoverageCandidates(Collections.emptyList(),
                Collections.emptySet(), false, genuineNoMatch).isEmpty());
        assertFalse(genuineNoMatch.isUncertain());
    }

    @Test
    void derivesBizStatusFromIntentAnalysisResult() {
        // NON_DATA_QUERY → 拒答
        IntentDecision.IntentAnalysisResult nonData = new IntentDecision.IntentAnalysisResult();
        nonData.setIntent(IntentDecision.IntentType.NON_DATA_QUERY);
        assertEquals(IntentDecision.BizStatus.NON_DATA_QUERY,
                parser.toBizStatus(nonData));
        assertTrue(nonData.isBlocked());

        // UNCERTAIN → NEED_CLARIFICATION
        IntentDecision.IntentAnalysisResult uncertain = new IntentDecision.IntentAnalysisResult();
        uncertain.setIntent(IntentDecision.IntentType.UNCERTAIN);
        assertEquals(IntentDecision.BizStatus.NEED_CLARIFICATION,
                parser.toBizStatus(uncertain));

        // 全部 SUPPORTED → NONE
        IntentDecision.IntentAnalysisResult allSupported = new IntentDecision.IntentAnalysisResult();
        allSupported.setIntent(IntentDecision.IntentType.DATA_QUERY);
        allSupported.setCoverages(Arrays.asList(
                coverage(1, IntentDecision.CoverageState.SUPPORTED),
                coverage(2, IntentDecision.CoverageState.SUPPORTED)));
        assertEquals(IntentDecision.BizStatus.NONE, parser.toBizStatus(allSupported));

        // 全部 UNSUPPORTED → OUT_OF_SCOPE 拒答
        IntentDecision.IntentAnalysisResult allUnsupported = new IntentDecision.IntentAnalysisResult();
        allUnsupported.setIntent(IntentDecision.IntentType.DATA_QUERY);
        allUnsupported.setCoverages(Arrays.asList(
                coverage(1, IntentDecision.CoverageState.UNSUPPORTED)));
        assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE,
                parser.toBizStatus(allUnsupported));
        assertTrue(allUnsupported.isBlocked());

        // 混合 → PARTIAL / NEED_CLARIFICATION
        IntentDecision.IntentAnalysisResult partial = new IntentDecision.IntentAnalysisResult();
        partial.setIntent(IntentDecision.IntentType.DATA_QUERY);
        partial.setCoverages(Arrays.asList(
                coverage(1, IntentDecision.CoverageState.SUPPORTED),
                coverage(2, IntentDecision.CoverageState.UNSUPPORTED)));
        assertEquals(IntentDecision.BizStatus.PARTIAL, parser.toBizStatus(partial));

        IntentDecision.IntentAnalysisResult needsClarification =
                new IntentDecision.IntentAnalysisResult();
        needsClarification.setIntent(IntentDecision.IntentType.DATA_QUERY);
        needsClarification.setCoverages(Arrays.asList(
                coverage(1, IntentDecision.CoverageState.SUPPORTED),
                coverage(2, IntentDecision.CoverageState.UNCERTAIN)));
        assertEquals(IntentDecision.BizStatus.NEED_CLARIFICATION,
                parser.toBizStatus(needsClarification));
    }

    private IntentDecision.Requirement requirement(int id, String description) {
        IntentDecision.Requirement requirement = new IntentDecision.Requirement();
        requirement.setId(id);
        requirement.setDescription(description);
        return requirement;
    }

    private IntentDecision.RequirementCoverage coverage(int id,
            IntentDecision.CoverageState state) {
        IntentDecision.RequirementCoverage coverage =
                new IntentDecision.RequirementCoverage();
        coverage.setRequirementId(id);
        coverage.setState(state);
        return coverage;
    }

    /**
     * 验证 tryIntentAnalysis 默认旁路：模型判定非数据查询时设置 bizStatus 但返回 false，
     * 后续原有解析流程照常执行。
     */
    @Test
    void runsIntentAnalysisInBypassModeWithoutIntercepting() {
        ChatParseReq request = ChatParseReq.builder().queryText("你叫什么名字").queryId(1L).build();
        ChatParseResp response = new ChatParseResp(1L);
        ParseContext context = new ParseContext(request, response);
        context.setAgent(intentAgent(intentApp()));
        context.setAgentEnabled(true);

        String output = "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"闲聊\"}";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(output)));
        ChatLayerService service = mock(ChatLayerService.class);
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            assertEquals(IntentDecision.BizStatus.NONE,
                    response.getBizStatus());
            assertNotNull(response.getAgentIntro());
            assertEquals(0, response.getRequirementCoverages().size());
            pipeline.verify(() -> KeyPipelineLogUtils.logTimedCall(any(Logger.class),
                    eq("INTENT_ANALYSIS"), eq("你叫什么名字"), anyString(), eq(output), anyLong()));
        }
    }

    /**
     * 验证拦截模式：INTENT_ANALYSIS_INTERCEPT=true 且模型判定非数据查询时，
     * tryIntentAnalysis 返回 true 短路后续解析。
     */
    @Test
    void interceptsNonDataQueryWhenEnabled() {
        ChatParseReq request = ChatParseReq.builder().queryText("你好").queryId(1L).build();
        ChatParseResp response = new ChatParseResp(1L);
        ParseContext context = new ParseContext(request, response);
        context.setAgent(intentAgent(intentApp()));
        context.setAgentEnabled(true);

        String output = "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"问候\"}";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(output)));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(any()))
                .thenReturn("true");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.TRUE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            assertEquals(IntentDecision.BizStatus.NON_DATA_QUERY,
                    response.getBizStatus());
        }
    }

    /**
     * 验证"无明确匹配依据"档位可真正触发 OUT_OF_SCOPE 拦截：召回诚实返回低分候选
     * （≤19 分，非 fallback）时覆盖判定为 UNSUPPORTED，拦截开启时 tryIntentAnalysis
     * 返回 true 短路后续解析。该场景依赖 AgentDataSetMapper 兜底解耦——若伪造
     * fallback 候选（score=50）会落入 UNCERTAIN，无法触发拒答。
     */
    @Test
    void interceptsOutOfScopeWhenRecallHasNoExplicitMatch() {
        ChatParseReq request = ChatParseReq.builder().queryText("查询员工工资").queryId(1L).build();
        ChatParseResp response = new ChatParseResp(1L);
        ParseContext context = new ParseContext(request, response);
        context.setAgent(intentAgent(intentApp()));
        context.setAgentEnabled(true);

        String output = "{\"intent\":\"DATA_QUERY\",\"requirements\":[{\"id\":1,"
                + "\"source\":\"员工工资\",\"description\":\"员工工资\"}]}";
        DataSetSchema schema = new DataSetSchema();
        schema.setDataSet(SchemaElement.builder().id(10L).dataSetId(10L).name("ds").build());
        DataSetCandidateInfo noMatch = candidate(10L);
        noMatch.setDataSetSchema(schema);
        noMatch.setScore(10.0);
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(output)));
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(new MapResp(
                "查询员工工资", new SchemaMapInfo(), Collections.singletonList(noMatch)));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(any())).thenReturn("true");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.TRUE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE, response.getBizStatus());
            assertNotNull(response.getDataScopeIntro());
            assertEquals(1, response.getRequirementCoverages().size());
            assertEquals(IntentDecision.CoverageState.UNSUPPORTED,
                    response.getRequirementCoverages().get(0).getState());
        }
    }

    /**
     * 验证模型配置不完整时不调用模型：意图 App 启用但缺少 provider/baseUrl/modelName。
     */
    @Test
    void skipsIntentAnalysisWhenModelConfigIsIncomplete() {
        ChatModelConfig incomplete = ChatModelConfig.builder().provider("test")
                .baseUrl("http://localhost").timeOut(10L).build();
        Agent agent = intentAgent(ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(incomplete).build());
        ParseContext context = intentContext(agent);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        try (MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            verify(model, times(0)).generate(any(UserMessage.class));
        }
    }

    /**
     * 验证 per-agent 拦截优先级：INTENT_ANALYSIS ChatApp 显式 intercept=true 时，
     * 即使全局参数为 false，仍拦截（agent 级优先）。
     */
    @Test
    void agentInterceptTrueOverridesGlobalParam() {
        ParseContext context = intentContext(intentAgent(intentAppWithIntercept(true)));
        String output = "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"问候\"}";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(output)));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(any()))
                .thenReturn("false");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.TRUE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            assertEquals(IntentDecision.BizStatus.NON_DATA_QUERY,
                    context.getResponse().getBizStatus());
        }
    }

    /**
     * 验证 per-agent 拦截优先级：INTENT_ANALYSIS ChatApp 显式 intercept=false 时，
     * 即使全局参数为 true，仍放行（agent 级优先，不拦截）。
     */
    @Test
    void agentInterceptFalseOverridesGlobalParam() {
        ParseContext context = intentContext(intentAgent(intentAppWithIntercept(false)));
        String output = "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"问候\"}";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(output)));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(any()))
                .thenReturn("true");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            assertEquals(IntentDecision.BizStatus.NONE,
                    context.getResponse().getBizStatus());
        }
    }

    /**
     * 验证 per-agent 拦截优先级：INTENT_ANALYSIS ChatApp 未设置 intercept 时，
     * 回退到全局参数（此处全局为 false → 旁路不拦截）。
     */
    @Test
    void agentUnsetInterceptFallsBackToGlobalParam() {
        ParseContext context = intentContext(intentAgent(intentApp()));
        String output = "{\"intent\":\"NON_DATA_QUERY\",\"reason\":\"问候\"}";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(output)));
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(any()))
                .thenReturn("false");
        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            assertEquals(IntentDecision.BizStatus.NONE,
                    context.getResponse().getBizStatus());
        }
    }

    @Test
    void appendsCoverageSummaryToDecomposePrompt() {
        String instruction = "拆解 {{question}} 使用候选 {{candidate_datasets}}";
        Prompt withSummary = parser.buildDecomposePrompt(instruction, "问题", "候选",
                "- 1: 销售额\n- 2: 播放量");
        assertTrue(withSummary.text().contains("已确认可覆盖的需求清单"));
        assertTrue(withSummary.text().contains("销售额"));

        // 空覆盖清单退化为原 3 参行为
        Prompt degraded = parser.buildDecomposePrompt(instruction, "问题", "候选", null);
        assertFalse(degraded.text().contains("已确认可覆盖的需求清单"));
        assertEquals(parser.buildDecomposePrompt(instruction, "问题", "候选").text(),
                degraded.text());
    }

    /** 数据范围简介以"数据集名：描述"呈现，无描述仅显名，元数据缺失回退占位。 */
    @Test
    void buildsDataScopeIntroFromDatasetMetadata() {
        Agent agent = intentAgent(intentApp());
        DataSetService dataSetService = mock(DataSetService.class);
        DataSetResp ds10 = new DataSetResp();
        ds10.setId(10L);
        ds10.setName("访问数据");
        ds10.setDescription("记录了用户访问明细");
        DataSetResp ds20 = new DataSetResp();
        ds20.setId(20L);
        ds20.setName("播放数据");
        when(dataSetService.getDataSet(10L)).thenReturn(ds10);
        when(dataSetService.getDataSet(20L)).thenReturn(ds20);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(DataSetService.class))
                    .thenReturn(dataSetService);
            assertEquals("本助手支持的数据集：访问数据：记录了用户访问明细、播放数据"
                    + "。可基于这些数据集的指标与维度进行查询。",
                    parser.buildDataScopeIntro(agent));
        }
    }

    /** 数据集描述为空时只显名称。 */
    @Test
    void dataScopeIntroOmitsDescriptionWhenBlank() {
        Agent agent = intentAgent(intentApp());
        DataSetService dataSetService = mock(DataSetService.class);
        DataSetResp ds10 = new DataSetResp();
        ds10.setId(10L);
        ds10.setName("访问数据");
        when(dataSetService.getDataSet(10L)).thenReturn(ds10);
        when(dataSetService.getDataSet(20L)).thenReturn(null);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(DataSetService.class))
                    .thenReturn(dataSetService);
            assertEquals("本助手支持的数据集：访问数据、数据集 20"
                    + "。可基于这些数据集的指标与维度进行查询。",
                    parser.buildDataScopeIntro(agent));
        }
    }

    /**
     * 验证 parseAgent 路径（单数据集/未开 QUERY_DECOMPOSE）：当 AgentDataSetMapper 确认
     * 真实无匹配（ParseResp.noMatchingDataSet=true）时，直接分流到 OUT_OF_SCOPE，
     * 严禁触发 MapModeEnum.ALL 二次全量兜底重试。
     */
    @Test
    void parseAgentRoutesNoMatchingDatasetToOutOfScopeWithoutAllModeRetry() {
        Agent agent = new Agent();
        agent.setId(21);
        agent.setName("销售助手");
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(Collections.emptyMap());

        ParseResp noMatchResp = new ParseResp("How many taxis are in Hangzhou?");
        noMatchResp.setState(ParseResp.ParseState.FAILED);
        noMatchResp.setNoMatchingDataSet(true);
        noMatchResp.setErrorMsg("未找到与问题相关的数据集，已超出本助手的数据查询范围。");

        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        when(chatLayerService.parse(any(QueryNLReq.class))).thenReturn(noMatchResp);
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.NO_MATCH_DATASET_REJECT_ENABLE))
                .thenReturn("true");
        DataSetService dataSetService = mock(DataSetService.class);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class))
                    .thenReturn(chatLayerService);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(DataSetService.class)).thenReturn(dataSetService);

            ParseContext context = new ParseContext(
                    ChatParseReq.builder().queryText("How many taxis are in Hangzhou?")
                            .queryId(201L).build(),
                    new ChatParseResp(201L));
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parseAgent(context);

            assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE,
                    context.getResponse().getBizStatus());
            assertNotNull(context.getResponse().getAgentIntro());
            assertNotNull(context.getResponse().getDataScopeIntro());
            // 仅调用一次 parse，未进入 LLM 阶段及 MapModeEnum.ALL 二次重试
            verify(chatLayerService, times(1)).parse(any(QueryNLReq.class));
        }
    }

    /**
     * 验证 tryDecompose 收到低分无匹配（noMatchingDataSet=true）时路由到 OUT_OF_SCOPE；
     * 而当原始候选非空但因 schema 缺失或越权被过滤为空时，不误判为 OUT_OF_SCOPE。
     */
    @Test
    void tryDecomposeDistinguishesNoMatchFlagFromFilteredEmptyCandidates() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(22);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));

        MapResp noMatchMap = new MapResp("question", new SchemaMapInfo(), Collections.emptyList());
        noMatchMap.setNoMatchingDataSet(true);

        // 原始候选非空，但 dataSetId=999 不在 allowedDataSetIds 中 → 过滤后变空，不能误判 OUT_OF_SCOPE
        DataSetCandidateInfo outOfAuth = candidate(999L);
        MapResp filteredEmptyMap = new MapResp("question", new SchemaMapInfo(),
                Collections.singletonList(outOfAuth));

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class)))
                .thenReturn(noMatchMap)
                .thenReturn(filteredEmptyMap);
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.NO_MATCH_DATASET_REJECT_ENABLE))
                .thenReturn("true");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);

            ParseContext noMatchCtx = new ParseContext(ChatParseReq.builder()
                    .queryText("杭州有多少辆出租车").queryId(301L).build(), new ChatParseResp(301L));
            noMatchCtx.setAgent(agent);
            noMatchCtx.setAgentEnabled(true);
            assertEquals(Boolean.TRUE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", noMatchCtx));
            assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE,
                    noMatchCtx.getResponse().getBizStatus());

            ParseContext filteredCtx = new ParseContext(ChatParseReq.builder()
                    .queryText("查询越权数据集").queryId(302L).build(), new ChatParseResp(302L));
            filteredCtx.setAgent(agent);
            filteredCtx.setAgentEnabled(true);
            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", filteredCtx));
            assertEquals(IntentDecision.BizStatus.NONE,
                    filteredCtx.getResponse().getBizStatus());
        }
    }

    /**
     * 验证 PARTIAL 状态下 tryDecompose 遇到真实无匹配时不覆盖 PARTIAL 且不错误返回 true 短路。
     */
    @Test
    void tryDecomposeDoesNotShortCircuitWhenBizStatusIsPartial() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(23);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10,20]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));

        MapResp noMatchMap = new MapResp("question", new SchemaMapInfo(), Collections.emptyList());
        noMatchMap.setNoMatchingDataSet(true);
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(noMatchMap);
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.NO_MATCH_DATASET_REJECT_ENABLE))
                .thenReturn("true");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);

            ChatParseResp resp = new ChatParseResp(303L);
            resp.setBizStatus(IntentDecision.BizStatus.PARTIAL);
            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("销售额和杭州出租车数").queryId(303L).build(), resp);
            context.setAgent(agent);
            context.setAgentEnabled(true);

            assertEquals(Boolean.FALSE,
                    ReflectionTestUtils.invokeMethod(parser, "tryDecompose", context));
            assertEquals(IntentDecision.BizStatus.PARTIAL,
                    context.getResponse().getBizStatus());
        }
    }

    /**
     * 验证 parseAgent 重建 ChatParseResp 时保留前置意图分析写入的非拒答状态（例如 NEED_CLARIFICATION），
     * 且即使开启拒答开关，Stage 2 遇到 noMatchingDataSet=true 也禁止将其覆写为 OUT_OF_SCOPE。
     */
    @Test
    void parseAgentPreservesExistingBizStatusAcrossLlmRespRebuild() {
        Agent agent = new Agent();
        agent.setId(24);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[10]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_INTENT_ANALYSIS,
                ChatApp.builder().enable(true).intercept(true).build()));

        ParseResp initialFailed = new ParseResp("query");
        initialFailed.setState(ParseResp.ParseState.FAILED);
        ParseResp llmNoMatch = new ParseResp("query");
        llmNoMatch.setState(ParseResp.ParseState.FAILED);
        llmNoMatch.setNoMatchingDataSet(true);

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.parse(any(QueryNLReq.class)))
                .thenReturn(initialFailed)
                .thenReturn(llmNoMatch);
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("3");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("5");
        ExemplarServiceImpl exemplarService = mock(ExemplarServiceImpl.class);
        when(exemplarService.recallExemplars(any(), any(), eq(5)))
                .thenReturn(Collections.emptyList());
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getMemoryCollectionName(24)).thenReturn("agent_24");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class))
                    .thenReturn(exemplarService);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class))
                    .thenReturn(embeddingConfig);

            ChatParseResp resp = new ChatParseResp(304L);
            resp.setBizStatus(IntentDecision.BizStatus.NEED_CLARIFICATION);
            resp.setAgentIntro("销售助手");
            resp.setDataScopeIntro("本助手支持的数据集：销售数据");
            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("query").queryId(304L).build(), resp);
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parseAgent(context);

            assertEquals(IntentDecision.BizStatus.NEED_CLARIFICATION,
                    context.getResponse().getBizStatus());
            assertEquals("销售助手", context.getResponse().getAgentIntro());
            assertEquals("本助手支持的数据集：销售数据",
                    context.getResponse().getDataScopeIntro());
            // LLM 阶段收到 noMatchingDataSet=true，不再触发第 3 次 MapModeEnum.ALL 重试，也不覆写为 OUT_OF_SCOPE
            verify(service, times(2)).parse(any(QueryNLReq.class));
        }
    }

    /**
     * 验证拒答关闭（旁路）时，parseAgent 阶段 1 确认 noMatchingDataSet=true 后直接返回 FAILED，
     * 不再重复进入阶段 2 重跑 EmbeddingMapper + AgentDataSetMapper。
     */
    @Test
    void parseAgentSkipsStage2WhenNoMatchingDatasetEvenInBypassMode() {
        Agent agent = new Agent();
        agent.setId(25);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[3]}]}");
        agent.setChatAppConfig(Collections.emptyMap());

        ParseResp noMatchResp = new ParseResp("杭州有多少辆出租车？");
        noMatchResp.setState(ParseResp.ParseState.FAILED);
        noMatchResp.setNoMatchingDataSet(true);
        noMatchResp.setErrorMsg("未找到与问题相关的数据集，已超出本助手的数据查询范围。");

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.parse(any(QueryNLReq.class))).thenReturn(noMatchResp);
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.NO_MATCH_DATASET_REJECT_ENABLE))
                .thenReturn("false");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);

            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("杭州有多少辆出租车？").queryId(305L).build(), new ChatParseResp(305L));
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parseAgent(context);

            assertEquals(ParseResp.ParseState.FAILED, context.getResponse().getState());
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
            assertEquals("未找到与问题相关的数据集，已超出本助手的数据查询范围。",
                    context.getResponse().getErrorMsg());
            // 仅调用阶段 1 一次 parse，不重复进入阶段 2
            verify(service, times(1)).parse(any(QueryNLReq.class));
        }
    }

    /**
     * 验证拒答关闭（旁路）且启用 QUERY_DECOMPOSE 时，tryDecompose 已确认真实无匹配后，
     * parseAgent 直接返回 FAILED，不再额外调用阶段 1 / 阶段 2 的 chatLayerService.parse。
     */
    @Test
    void parseAgentSkipsLegacyParseWhenTryDecomposeAlreadyConfirmedNoMatchInBypassMode() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(26);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1,2,3]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));

        MapResp noMatchMap = new MapResp("杭州有多少辆出租车？", new SchemaMapInfo(),
                Collections.emptyList());
        noMatchMap.setNoMatchingDataSet(true);

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(noMatchMap);
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.NO_MATCH_DATASET_REJECT_ENABLE))
                .thenReturn("false");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);

            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("杭州有多少辆出租车？").queryId(306L).build(), new ChatParseResp(306L));
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parse(context);

            assertEquals(ParseResp.ParseState.FAILED, context.getResponse().getState());
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
            assertNull(context.getDecompositionWarning());
            assertEquals("未找到与问题相关的数据集，已超出本助手的数据查询范围。",
                    context.getResponse().getErrorMsg());
            verify(service, times(1)).map(any(QueryNLReq.class));
            verify(service, times(0)).parse(any(QueryNLReq.class));
        }
    }

    /**
     * 回归验证：混合问题在 QUERY_DECOMPOSE 映射仅保留 1 个有效高分数据集（如访问次数 score=85）
     * 且拆解必要性判定返回 true 后回退 parseAgent 时：
     * 1) parseAgent 阶段 1 直接复用 tryDecompose 已命中的单数据集映射，不再重复调用 chatLayerService.parse 做路由；
     * 2) 阶段 2 仅携带该数据集的 selectedParseInfo 与 dataSetIds={1} 进入 NL2SQL，返回 COMPLETED 且保留拆解告警，
     *    不会被错误拦截为 OUT_OF_SCOPE。
     */
    @Test
    void parseAgentReusesSingleCandidateFromTryDecomposeForMixedQuery() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(27);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1,2,3]}]}");
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build()));

        DataSetCandidateInfo visitsCandidate = candidate(1L);
        visitsCandidate.setDataSetName("超音数数据集");
        visitsCandidate.setScore(85.0);
        visitsCandidate.setFallback(false);
        DataSetSchema visitsSchema = new DataSetSchema();
        visitsSchema.setDataSet(SchemaElement.builder().id(1L).dataSetId(1L)
                .name("超音数数据集").bizName("s2").type(SchemaElementType.DATASET).build());
        visitsCandidate.setDataSetSchema(visitsSchema);
        SchemaElementMatch metricMatch = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(101L).dataSetId(1L).name("访问次数")
                        .bizName("pv").type(SchemaElementType.METRIC).build())
                .word("访问次数").detectWord("访问次数").similarity(1.0).build();
        visitsCandidate.setElementMatches(Collections.singletonList(metricMatch));

        SchemaMapInfo mapInfo = new SchemaMapInfo();
        mapInfo.setMatchedElements(1L, Collections.singletonList(metricMatch));
        MapResp singleMatchMap = new MapResp("最近7天访问次数是多少？顺便查下杭州有多少辆出租车？",
                mapInfo, Collections.singletonList(visitsCandidate));

        SemanticParseInfo sqlParseInfo = new SemanticParseInfo();
        sqlParseInfo.setDataSet(visitsCandidate.getDataSetSchema().getDataSet());
        sqlParseInfo.setElementMatches(Collections.singletonList(metricMatch));
        ParseResp completedResp = new ParseResp("最近7天访问次数是多少？顺便查下杭州有多少辆出租车？");
        completedResp.setState(ParseResp.ParseState.COMPLETED);
        completedResp.setSelectedParses(Collections.singletonList(sqlParseInfo));

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(singleMatchMap);
        ArgumentCaptor<QueryNLReq> parseReqCaptor = ArgumentCaptor.forClass(QueryNLReq.class);
        when(service.parse(parseReqCaptor.capture())).thenReturn(completedResp);

        ChatLanguageModel necessityModel = mock(ChatLanguageModel.class);
        when(necessityModel.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from(
                        "{\"needs_decompose\":true,\"reason\":\"包含超出范围的杭州出租车子问题\"}")));
        ExemplarServiceImpl exemplarService = mock(ExemplarServiceImpl.class);
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("0");
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getText2sqlCollectionName()).thenReturn("test_collection");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class))
                    .thenReturn(exemplarService);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class))
                    .thenReturn(embeddingConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(necessityModel);

            ParseContext context = new ParseContext(ChatParseReq.builder()
                    .queryText("最近7天访问次数是多少？顺便查下杭州有多少辆出租车？").queryId(307L).build(),
                    new ChatParseResp(307L));
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parse(context);

            assertEquals(ParseResp.ParseState.COMPLETED, context.getResponse().getState());
            assertEquals(IntentDecision.BizStatus.NONE, context.getResponse().getBizStatus());
            assertEquals(1, context.getResponse().getSelectedParses().size());
            assertEquals(1L, context.getResponse().getSelectedParses().get(0).getDataSetId());
            assertNotNull(context.getResponse().getDecompositionWarning());
            assertFalse(context.getResponse().getDecompositionWarning().isEmpty());
            // 仅调用阶段 2 一次 parse（跳过了阶段 1 重复映射），且携带单数据集 selectedParseInfo 与 dataSetIds={1}
            verify(service, times(1)).map(any(QueryNLReq.class));
            verify(service, times(1)).parse(any(QueryNLReq.class));
            QueryNLReq stage2Req = parseReqCaptor.getValue();
            assertNotNull(stage2Req.getSelectedParseInfo());
            assertEquals(1L, stage2Req.getSelectedParseInfo().getDataSetId());
            assertEquals(1, stage2Req.getSelectedParseInfo().getElementMatches().size());
            assertEquals(Collections.singleton(1L), stage2Req.getDataSetIds());
        }
    }

    /**
     * 复现并验证：开启 INTENT_ANALYSIS + QUERY_DECOMPOSE 后，
     * 针对“利润同比增长，顺便查一下用户留存率？”这类“单数据集命中部分需求 + 其余需求超范围”的混合问题：
     * 1. INTENT_ANALYSIS 逐原子需求做数据集召回，避免用整句单候选把缺失指标的需求误判为 SUPPORTED；
     * 2. bizStatus 准确判为 PARTIAL，并记录逐需求覆盖明细（id=1 SUPPORTED，id=2 UNSUPPORTED）；
     * 3. tryDecompose 复用意图阶段召回结果（不再重复召回），且在单数据集部分覆盖场景下拆解为 2 组子问题：
     *    - 子问题 1：绑定企业数据集（id=2）独立解析“查询利润指标的同比增长率数据”；
     *    - 子问题 2：标记 FAILED 且 dataSetId=null，明确提示“用户留存率”超出数据范围。
     */
    @Test
    void decomposesSingleDatasetPartialIntentQueryIntoSupportedAndOutOfScopeGroups() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(4);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1,2,3]}]}");
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_INTENT_ANALYSIS,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build());
        apps.put(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build());
        agent.setChatAppConfig(apps);

        DataSetCandidateInfo corpCandidate = candidate(2L);
        corpCandidate.setDataSetName("企业数据集");
        corpCandidate.setScore(90.0);
        corpCandidate.setFallback(false);
        DataSetSchema corpSchema = new DataSetSchema();
        corpSchema.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L)
                .name("企业数据集").bizName("CorporateData").type(SchemaElementType.DATASET).build());
        corpCandidate.setDataSetSchema(corpSchema);
        SchemaElementMatch profitMatch = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(11L).dataSetId(2L).name("利润同比增长")
                        .bizName("profit_growth_year_on_year").type(SchemaElementType.METRIC).build())
                .word("利润同比增长").detectWord("利润同比增长").similarity(1.0).build();
        corpCandidate.setElementMatches(Collections.singletonList(profitMatch));

        SchemaMapInfo profitMapInfo = new SchemaMapInfo();
        profitMapInfo.setMatchedElements(2L, Collections.singletonList(profitMatch));
        MapResp profitMapResp = new MapResp("查询利润指标的同比增长率数据",
                profitMapInfo, Collections.singletonList(corpCandidate));

        MapResp noMatchResp = new MapResp("查询用户留存率指标数据",
                new SchemaMapInfo(), Collections.emptyList());
        noMatchResp.setNoMatchingDataSet(true);
        noMatchResp.setDataSetRecallFailed(false);

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            if (req.getQueryText().contains("利润")) {
                return profitMapResp;
            }
            return noMatchResp;
        });

        ArgumentCaptor<QueryNLReq> childParseCaptor = ArgumentCaptor.forClass(QueryNLReq.class);
        when(service.parse(childParseCaptor.capture())).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            ParseResp resp = new ParseResp(req.getQueryText());
            resp.setState(ParseResp.ParseState.COMPLETED);
            SemanticParseInfo parse = executableParse(2L, 1.0);
            parse.setDataSet(corpSchema.getDataSet());
            resp.setSelectedParses(Collections.singletonList(parse));
            return resp;
        });

        String intentOutput = "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                + "{\"id\":1,\"source\":\"利润同比增长\",\"description\":\"查询利润指标的同比增长率数据\"},"
                + "{\"id\":2,\"source\":\"用户留存率\",\"description\":\"查询用户留存率指标数据\"}"
                + "],\"reason\":\"包含两个独立指标查询\"}";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from(intentOutput)));

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("3");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("0");
        when(parserConfig.getParameterValue(ParserConfig.INTENT_ANALYSIS_INTERCEPT))
                .thenReturn("true");
        ExemplarServiceImpl exemplarService = mock(ExemplarServiceImpl.class);
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getMemoryCollectionName(any())).thenReturn("mem");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class))
                    .thenReturn(exemplarService);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class))
                    .thenReturn(embeddingConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            String question = "利润同比增长，顺便查一下用户留存率？";
            ChatParseResp response = new ChatParseResp(501L);
            ParseContext context = new ParseContext(
                    ChatParseReq.builder().queryText(question).queryId(501L).build(), response);
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parse(context);

            assertEquals(ParseResp.ParseState.COMPLETED, response.getState());
            assertEquals(IntentDecision.BizStatus.PARTIAL, response.getBizStatus());
            assertEquals("PARTIAL", response.getDecompositionStatus());
            assertEquals(2, response.getRequirementCoverages().size());
            assertEquals(IntentDecision.CoverageState.SUPPORTED,
                    response.getRequirementCoverages().get(0).getState());
            assertEquals(Collections.singletonList(2L),
                    response.getRequirementCoverages().get(0).getSupportedDataSetIds());
            assertEquals(IntentDecision.CoverageState.UNSUPPORTED,
                    response.getRequirementCoverages().get(1).getState());

            assertEquals(2, response.getSubQuestionGroups().size());
            SubQuestionGroup group1 = response.getSubQuestionGroups().get(0);
            assertEquals(1, group1.getSubQuestionId());
            assertEquals(2L, group1.getDataSetId());
            assertEquals(SubQuestionGroup.GroupStatus.SUCCEEDED, group1.getStatus());
            assertEquals("查询利润指标的同比增长率数据", group1.getRewrittenQuestion());

            SubQuestionGroup group2 = response.getSubQuestionGroups().get(1);
            assertEquals(2, group2.getSubQuestionId());
            assertNull(group2.getDataSetId());
            assertEquals(SubQuestionGroup.GroupStatus.FAILED, group2.getStatus());
            assertEquals("查询用户留存率指标数据", group2.getRewrittenQuestion());
            assertTrue(group2.getErrorMsg().contains("超出数据范围"));
            assertTrue(group2.getErrorMsg().contains("用户留存率"));

            assertNotNull(response.getDecompositionWarning());
            assertEquals("PARTIAL",
                    response.getSelectedParses().get(0).getProperties().get("bizStatus"));
            assertEquals(response.getDecompositionWarning(),
                    response.getSelectedParses().get(0).getProperties().get("decompositionWarning"));

            // 仅在意图阶段逐需求调用 2 次 map，tryDecompose 直接复用不再重复调用
            verify(service, times(2)).map(any(QueryNLReq.class));
            // 仅对可支持的子问题 1 发起一次子解析，且查询文本不含“用户留存率”噪音
            verify(service, times(1)).parse(any(QueryNLReq.class));
            assertEquals("查询利润指标的同比增长率数据", childParseCaptor.getValue().getQueryText());
            assertTrue(childParseCaptor.getValue().isDecompositionChild());
            assertEquals(Collections.singleton(2L), childParseCaptor.getValue().getDataSetIds());
        }
    }

    /**
     * 验证多数据集命中 + 存在超范围需求时，QUERY_DECOMPOSE 拆解可覆盖子问题并追加超范围子问题分组。
     */
    @Test
    void decomposesMultiDatasetPartialIntentQueryAndAppendsUnsupportedGroup() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(4);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1,2,3]}]}");
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_INTENT_ANALYSIS,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build());
        apps.put(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build());
        agent.setChatAppConfig(apps);

        DataSetCandidateInfo corpCandidate = candidate(2L);
        corpCandidate.setDataSetName("企业数据集");
        corpCandidate.setScore(90.0);
        DataSetSchema corpSchema = new DataSetSchema();
        corpSchema.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L)
                .name("企业数据集").type(SchemaElementType.DATASET).build());
        corpCandidate.setDataSetSchema(corpSchema);

        DataSetCandidateInfo singerCandidate = candidate(3L);
        singerCandidate.setDataSetName("歌手数据集");
        singerCandidate.setScore(88.0);
        DataSetSchema singerSchema = new DataSetSchema();
        singerSchema.setDataSet(SchemaElement.builder().id(3L).dataSetId(3L)
                .name("歌手数据集").type(SchemaElementType.DATASET).build());
        singerCandidate.setDataSetSchema(singerSchema);

        MapResp noMatchResp = new MapResp("查询用户留存率", new SchemaMapInfo(), Collections.emptyList());
        noMatchResp.setNoMatchingDataSet(true);

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            if (req.getQueryText().contains("利润")) {
                return new MapResp(req.getQueryText(), new SchemaMapInfo(),
                        Collections.singletonList(corpCandidate));
            }
            if (req.getQueryText().contains("歌手")) {
                return new MapResp(req.getQueryText(), new SchemaMapInfo(),
                        Collections.singletonList(singerCandidate));
            }
            return noMatchResp;
        });
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            ParseResp resp = new ParseResp(req.getQueryText());
            resp.setState(ParseResp.ParseState.COMPLETED);
            resp.setSelectedParses(Collections.singletonList(
                    executableParse(req.getDataSetId(), 1.0)));
            return resp;
        });

        String intentOutput = "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                + "{\"id\":1,\"source\":\"利润同比增长\",\"description\":\"查询利润同比增长\"},"
                + "{\"id\":2,\"source\":\"统计歌手数量\",\"description\":\"统计歌手数量\"},"
                + "{\"id\":3,\"source\":\"用户留存率\",\"description\":\"查询用户留存率\"}"
                + "],\"reason\":\"三个独立查询\"}";
        String decomposeOutput = "["
                + "{\"id\":1,\"dataSetId\":2,\"rewrittenQuestion\":\"查询利润同比增长\"},"
                + "{\"id\":2,\"dataSetId\":3,\"rewrittenQuestion\":\"统计歌手数量\"}"
                + "]";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from(intentOutput)))
                .thenReturn(Response.from(AiMessage.from(decomposeOutput)));

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("3");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("0");
        ExemplarServiceImpl exemplarService = mock(ExemplarServiceImpl.class);
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getMemoryCollectionName(any())).thenReturn("mem");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class))
                    .thenReturn(exemplarService);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class))
                    .thenReturn(embeddingConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            String question = "利润同比增长，统计歌手数量，顺便查一下用户留存率？";
            ChatParseResp response = new ChatParseResp(502L);
            ParseContext context = new ParseContext(
                    ChatParseReq.builder().queryText(question).queryId(502L).build(), response);
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parse(context);

            assertEquals(ParseResp.ParseState.COMPLETED, response.getState());
            assertEquals(IntentDecision.BizStatus.PARTIAL, response.getBizStatus());
            assertEquals("PARTIAL", response.getDecompositionStatus());
            assertEquals(3, response.getSubQuestionGroups().size());
            assertEquals(SubQuestionGroup.GroupStatus.SUCCEEDED,
                    response.getSubQuestionGroups().get(0).getStatus());
            assertEquals(SubQuestionGroup.GroupStatus.SUCCEEDED,
                    response.getSubQuestionGroups().get(1).getStatus());
            SubQuestionGroup outOfScopeGroup = response.getSubQuestionGroups().get(2);
            assertEquals(3, outOfScopeGroup.getSubQuestionId());
            assertNull(outOfScopeGroup.getDataSetId());
            assertEquals(SubQuestionGroup.GroupStatus.FAILED, outOfScopeGroup.getStatus());
            assertTrue(outOfScopeGroup.getErrorMsg().contains("超出数据范围"));
            verify(service, times(3)).map(any(QueryNLReq.class));
        }
    }

    /**
     * 验证多原子需求均命中同一数据集（全部 SUPPORTED）时，不误触发部分拆解，
     * 经必要性判定为 false 后干净跳过拆解并走单数据集解析。
     */
    @Test
    void skipsDecompositionWhenAllMultiRequirementsHitSingleDatasetAndNecessityIsFalse() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(4);
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1,2,3]}]}");
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_INTENT_ANALYSIS,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build());
        apps.put(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE,
                ChatApp.builder().enable(true).chatModelId(1).chatModelConfig(config).build());
        agent.setChatAppConfig(apps);

        DataSetCandidateInfo corpCandidate = candidate(2L);
        corpCandidate.setDataSetName("企业数据集");
        corpCandidate.setScore(92.0);
        DataSetSchema corpSchema = new DataSetSchema();
        corpSchema.setDataSet(SchemaElement.builder().id(2L).dataSetId(2L)
                .name("企业数据集").type(SchemaElementType.DATASET).build());
        corpCandidate.setDataSetSchema(corpSchema);
        SchemaElementMatch revenueMatch = SchemaElementMatch.builder()
                .element(SchemaElement.builder().id(8L).dataSetId(2L).name("营收")
                        .bizName("revenue").type(SchemaElementType.METRIC).build())
                .word("营收").detectWord("营收").similarity(1.0).build();
        corpCandidate.setElementMatches(Collections.singletonList(revenueMatch));

        SchemaMapInfo mapInfo = new SchemaMapInfo();
        mapInfo.setMatchedElements(2L, Collections.singletonList(revenueMatch));
        MapResp singleDatasetResp = new MapResp("查询营收", mapInfo,
                Collections.singletonList(corpCandidate));

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(singleDatasetResp);
        ParseResp completedResp = new ParseResp("查询营收和利润");
        completedResp.setState(ParseResp.ParseState.COMPLETED);
        completedResp.setSelectedParses(Collections.singletonList(executableParse(2L, 1.0)));
        when(service.parse(any(QueryNLReq.class))).thenReturn(completedResp);

        String intentOutput = "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                + "{\"id\":1,\"source\":\"营收\",\"description\":\"查询营收\"},"
                + "{\"id\":2,\"source\":\"利润\",\"description\":\"查询利润\"}"
                + "],\"reason\":\"同数据集双指标\"}";
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from(intentOutput)))
                .thenReturn(Response.from(AiMessage.from(
                        "{\"needs_decompose\":false,\"reason\":\"同数据集一次查询即可\"}")));

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("0");
        ExemplarServiceImpl exemplarService = mock(ExemplarServiceImpl.class);
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getMemoryCollectionName(any())).thenReturn("mem");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class))
                    .thenReturn(exemplarService);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class))
                    .thenReturn(embeddingConfig);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            ChatParseResp response = new ChatParseResp(503L);
            ParseContext context = new ParseContext(
                    ChatParseReq.builder().queryText("查询营收和利润").queryId(503L).build(), response);
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parse(context);

            assertEquals(IntentDecision.BizStatus.NONE, response.getBizStatus());
            assertTrue(response.getSubQuestionGroups().isEmpty());
            assertNull(response.getDecompositionWarning());
            assertEquals(1, response.getSelectedParses().size());
            verify(service, times(2)).map(any(QueryNLReq.class));
            verify(service, times(1)).parse(any(QueryNLReq.class));
        }
    }

    /**
     * 验证多原子需求全部无匹配时，准确判为 OUT_OF_SCOPE 并在拦截开启时短路拒答。
     */
    @Test
    void interceptsOutOfScopeWhenAllMultiRequirementsHaveNoMatch() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = intentAgent(ChatApp.builder().enable(true).chatModelId(1)
                .chatModelConfig(config).intercept(true).build());
        String intentOutput = "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                + "{\"id\":1,\"source\":\"员工工资\",\"description\":\"查询员工工资\"},"
                + "{\"id\":2,\"source\":\"杭州天气\",\"description\":\"查询杭州天气\"}"
                + "],\"reason\":\"两个需求\"}";
        MapResp noMatch = new MapResp("none", new SchemaMapInfo(), Collections.emptyList());
        noMatch.setNoMatchingDataSet(true);

        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class)))
                .thenReturn(Response.from(AiMessage.from(intentOutput)));
        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenReturn(noMatch);

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            ChatParseResp response = new ChatParseResp(504L);
            ParseContext context = new ParseContext(
                    ChatParseReq.builder().queryText("查询员工工资和杭州天气").queryId(504L).build(),
                    response);
            context.setAgent(agent);
            context.setAgentEnabled(true);

            assertEquals(Boolean.TRUE,
                    ReflectionTestUtils.invokeMethod(parser, "tryIntentAnalysis", context));
            assertEquals(IntentDecision.BizStatus.OUT_OF_SCOPE, response.getBizStatus());
            assertEquals(2, response.getRequirementCoverages().size());
            assertTrue(response.getRequirementCoverages().stream()
                    .allMatch(c -> c.getState() == IntentDecision.CoverageState.UNSUPPORTED));
        }
    }

    /**
     * 验证混合请求（数据查询 + 外部/无关诉求，如“周杰伦 播放量是多少？顺便查一下杭州的天气。”）：
     * 1. 内置意图提示词显式要求混合请求返回 DATA_QUERY 并拆解全部独立诉求，而非整体判为 NON_DATA_QUERY；
     * 2. 在 QUERY_PLANNER 开启且 intercept=true 时，可覆盖需求（歌手数据集）正常解析，超范围需求（杭州天气）
     *    以不可回答子问题保留，最终返回 PARTIAL 部分答案而不整句拒答。
     */
    @Test
    void mixedDataAndWeatherQueryProducesPartialAnswerWithPlannerEnabled() {
        ChatModelConfig config = modelConfig(10L);
        Agent agent = new Agent();
        agent.setId(4);
        agent.setName("多数据集查询助手");
        agent.setToolConfig("{\"tools\":[{\"type\":\"DATASET\",\"dataSetIds\":[1,2,3]}]}");
        Map<String, ChatApp> apps = new HashMap<>();
        apps.put(NL2SQLParser.APP_KEY_QUERY_PLANNER, ChatApp.builder()
                .enable(true).intercept(true).chatModelId(1).chatModelConfig(config).build());
        apps.put(NL2SQLParser.APP_KEY_INTENT_ANALYSIS, ChatApp.builder().enable(false).build());
        apps.put(NL2SQLParser.APP_KEY_QUERY_DECOMPOSE, ChatApp.builder().enable(false).build());
        agent.setChatAppConfig(apps);

        DataSetCandidateInfo singerCandidate = candidate(3L);
        singerCandidate.setDataSetName("歌手数据集");
        singerCandidate.setScore(95.0);
        DataSetSchema singerSchema = new DataSetSchema();
        singerSchema.setDataSet(
                SchemaElement.builder().id(3L).dataSetId(3L).name("歌手数据集").build());
        singerCandidate.setDataSetSchema(singerSchema);
        MapResp singerMatch = new MapResp("查询周杰伦的播放量", new SchemaMapInfo(),
                Collections.singletonList(singerCandidate));
        MapResp noMatch = new MapResp("查询杭州的天气", new SchemaMapInfo(), Collections.emptyList());
        noMatch.setNoMatchingDataSet(true);

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.map(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq req = invocation.getArgument(0);
            if (req.getQueryText() != null && req.getQueryText().contains("天气")) {
                return noMatch;
            }
            return singerMatch;
        });
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            ParseResp parseResp = new ParseResp("查询周杰伦的播放量");
            parseResp.setState(ParseResp.ParseState.COMPLETED);
            parseResp.setSelectedParses(Collections.singletonList(executableParse(3L, 1.0)));
            return parseResp;
        });

        final String[] capturedPrompt = new String[1];
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(any(UserMessage.class))).thenAnswer(invocation -> {
            UserMessage message = invocation.getArgument(0);
            capturedPrompt[0] = message.singleText();
            return Response.from(AiMessage.from(
                    "{\"intent\":\"DATA_QUERY\",\"requirements\":["
                            + "{\"id\":1,\"source\":\"周杰伦 播放量是多少\",\"description\":\"查询周杰伦的播放量\"},"
                            + "{\"id\":2,\"source\":\"顺便查一下杭州的天气\",\"description\":\"查询杭州的天气\"}"
                            + "],\"reason\":\"包含数据查询需求和外部天气查询诉求\"}"));
        });

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("3");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER)).thenReturn("0");
        ExemplarServiceImpl exemplars = mock(ExemplarServiceImpl.class);
        when(exemplars.recallExemplars(any(), any(), anyInt())).thenReturn(Collections.emptyList());
        EmbeddingConfig embedding = mock(EmbeddingConfig.class);
        when(embedding.getMemoryCollectionName(any())).thenReturn("test");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class);
                MockedStatic<KeyPipelineLogUtils> pipeline = mockStatic(KeyPipelineLogUtils.class)) {
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(service);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class)).thenReturn(exemplars);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class)).thenReturn(embedding);
            provider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(model);

            ChatParseResp response = new ChatParseResp(505L);
            ParseContext context = new ParseContext(
                    ChatParseReq.builder()
                            .queryText("周杰伦 播放量是多少？顺便查一下杭州的天气。")
                            .queryId(505L).build(),
                    response);
            context.setAgent(agent);
            context.setAgentEnabled(true);

            parser.parse(context);

            assertTrue(capturedPrompt[0].contains("至少一个数据查询需求"));
            assertTrue(capturedPrompt[0].contains("切勿因为包含其他诉求而整体判为 NON_DATA_QUERY"));
            assertEquals(IntentDecision.BizStatus.PARTIAL, response.getBizStatus());
            assertEquals("PARTIAL", response.getDecompositionStatus());
            assertEquals(2, response.getSubQuestionGroups().size());
            assertEquals(SubQuestionGroup.GroupStatus.SUCCEEDED,
                    response.getSubQuestionGroups().get(0).getStatus());
            assertEquals(3L, response.getSubQuestionGroups().get(0).getDataSetId());
            assertEquals(SubQuestionGroup.GroupStatus.FAILED,
                    response.getSubQuestionGroups().get(1).getStatus());
            assertTrue(response.getSubQuestionGroups().get(1).getErrorMsg() != null
                    && !response.getSubQuestionGroups().get(1).getErrorMsg().isEmpty());
        }
    }

    @Test
    void parseSubQuestionsRunsIndependentChildrenInParallelPreservingOrderAndExemplars() {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        java.util.concurrent.CountDownLatch allStarted = new java.util.concurrent.CountDownLatch(3);
        java.util.Set<String> observedTraceIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
        List<Boolean> childSkipEmbeddingFlags = Collections.synchronizedList(
                new java.util.ArrayList<>());

        ChatLayerService service = mock(ChatLayerService.class);
        when(service.parse(any(QueryNLReq.class))).thenAnswer(invocation -> {
            QueryNLReq child = invocation.getArgument(0);
            childSkipEmbeddingFlags.add(child.isSkipEmbeddingMapper());
            String trace = org.slf4j.MDC.get("traceId");
            if (trace != null) {
                observedTraceIds.add(trace);
            }
            allStarted.countDown();
            assertTrue(allStarted.await(3, java.util.concurrent.TimeUnit.SECONDS),
                    "All 3 independent sub-questions should be parsed concurrently");
            ParseResp resp = new ParseResp(child.getQueryText());
            resp.setState(ParseResp.ParseState.COMPLETED);
            resp.setSelectedParses(Collections.singletonList(
                    executableParse(child.getDataSetId(), 1.0)));
            return resp;
        });

        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SHOW_COUNT)).thenReturn("1");
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("1");
        EmbeddingConfig embeddingConfig = mock(EmbeddingConfig.class);
        when(embeddingConfig.getMemoryCollectionName(any())).thenReturn("mem");
        ExemplarServiceImpl exemplarService = mock(ExemplarServiceImpl.class);
        when(exemplarService.recallExemplars(anyString(), anyString(), anyInt()))
                .thenAnswer(invocation -> {
                    com.tencent.supersonic.common.pojo.Text2SQLExemplar ex =
                            new com.tencent.supersonic.common.pojo.Text2SQLExemplar();
                    ex.setQuestion(invocation.getArgument(1));
                    return Collections.singletonList(ex);
                });

        Agent agent = new Agent();
        agent.setId(1);
        ChatParseResp response = new ChatParseResp(901L);
        ParseContext context = new ParseContext(
                ChatParseReq.builder().queryText("q1？q2？q3？").queryId(901L).build(), response);
        context.setAgent(agent);
        context.setAgentEnabled(true);

        QueryNLReq originalReq = new QueryNLReq();
        originalReq.setQueryText("q1？q2？q3？");
        originalReq.setAgentEnabled(true);
        originalReq.setSkipEmbeddingMapper(true);

        SubQuestion sq1 = new SubQuestion();
        sq1.setId(1);
        sq1.setDataSetId(2L);
        sq1.setRewrittenQuestion("q1");
        SubQuestion sq2 = new SubQuestion();
        sq2.setId(2);
        sq2.setDataSetId(3L);
        sq2.setRewrittenQuestion("q2");
        SubQuestion sq3 = new SubQuestion();
        sq3.setId(3);
        sq3.setDataSetId(1L);
        sq3.setRewrittenQuestion("q3");

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class)) {
            beans.when(() -> ContextUtils.getBean("plannerExecutor",
                    java.util.concurrent.Executor.class)).thenReturn(pool);
            beans.when(() -> ContextUtils.getBean(ParserConfig.class)).thenReturn(parserConfig);
            beans.when(() -> ContextUtils.getBean(EmbeddingConfig.class))
                    .thenReturn(embeddingConfig);
            beans.when(() -> ContextUtils.getBean(ExemplarServiceImpl.class))
                    .thenReturn(exemplarService);

            org.slf4j.MDC.put("traceId", "trace-subq-parallel");
            try {
                boolean ok = new NL2SQLParser().prepareOrParseSubQuestions(
                        context, originalReq, Arrays.asList(sq1, sq2, sq3), service);
                assertTrue(ok);
            } finally {
                org.slf4j.MDC.remove("traceId");
            }

            assertEquals(3, response.getSubQuestionGroups().size());
            assertEquals(1, response.getSubQuestionGroups().get(0).getSubQuestionId());
            assertEquals(2, response.getSubQuestionGroups().get(1).getSubQuestionId());
            assertEquals(3, response.getSubQuestionGroups().get(2).getSubQuestionId());
            assertEquals(Arrays.asList(false, false, false), childSkipEmbeddingFlags);
            assertEquals(Collections.singleton("trace-subq-parallel"), observedTraceIds);
            assertEquals(3, response.getUsedExemplars().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void resolveHistoryQuestionPrefersRewrittenAndExemplarBeforeRawQueryText() {
        QueryResp lastQuery = new QueryResp();
        lastQuery.setQueryText("只看总部在加州的");

        SemanticParseInfo parseWithRewrittenProp = new SemanticParseInfo();
        parseWithRewrittenProp.getProperties().put(
                NL2SQLParser.REWRITTEN_QUERY_TEXT_PROPERTY,
                "2024年总部在加州的各公司的营收和利润是多少？");
        parseWithRewrittenProp.getProperties().put(
                com.tencent.supersonic.common.pojo.Text2SQLExemplar.PROPERTY_KEY,
                com.tencent.supersonic.common.pojo.Text2SQLExemplar.builder()
                        .question("来自 exemplar 的问句").build());
        assertEquals("2024年总部在加州的各公司的营收和利润是多少？",
                NL2SQLParser.resolveHistoryQuestion(lastQuery, parseWithRewrittenProp));

        SemanticParseInfo parseWithExemplarObj = new SemanticParseInfo();
        parseWithExemplarObj.getProperties().put(
                com.tencent.supersonic.common.pojo.Text2SQLExemplar.PROPERTY_KEY,
                com.tencent.supersonic.common.pojo.Text2SQLExemplar.builder()
                        .question("2024年总部在加州的各公司的营收和利润是多少？").build());
        assertEquals("2024年总部在加州的各公司的营收和利润是多少？",
                NL2SQLParser.resolveHistoryQuestion(lastQuery, parseWithExemplarObj));

        // JSON 反序列化后 properties 中的 exemplar 会成为 Map
        SemanticParseInfo parseWithExemplarMap = new SemanticParseInfo();
        parseWithExemplarMap.getProperties().put(
                com.tencent.supersonic.common.pojo.Text2SQLExemplar.PROPERTY_KEY,
                Collections.singletonMap("question", "  2024年总部在加州的各公司的营收和利润是多少？  "));
        assertEquals("2024年总部在加州的各公司的营收和利润是多少？",
                NL2SQLParser.resolveHistoryQuestion(lastQuery, parseWithExemplarMap));

        // 兜底回退原始问句
        SemanticParseInfo emptyParse = new SemanticParseInfo();
        assertEquals("只看总部在加州的",
                NL2SQLParser.resolveHistoryQuestion(lastQuery, emptyParse));
    }

    @Test
    void generateHistorySchemaPromptFiltersNoiseDimensionsAndDeduplicates() {
        List<SchemaElementMatch> matches = Arrays.asList(
                SchemaElementMatch.builder().word("营收").element(SchemaElement.builder()
                        .id(1L).name("营收").bizName("revenue")
                        .type(SchemaElementType.METRIC).build()).build(),
                SchemaElementMatch.builder().word("利润").element(SchemaElement.builder()
                        .id(2L).name("利润").bizName("profit")
                        .type(SchemaElementType.METRIC).build()).build(),
                SchemaElementMatch.builder().word("品牌成立时间").element(SchemaElement.builder()
                        .id(3L).name("品牌成立时间").bizName("brand_established_time")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司id").element(SchemaElement.builder()
                        .id(4L).name("公司id").bizName("company_id")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司id").element(SchemaElement.builder()
                        .id(5L).name("公司id").bizName("company_id")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司名称").element(SchemaElement.builder()
                        .id(6L).name("公司名称").bizName("company_name")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("财年").element(SchemaElement.builder()
                        .id(7L).name("财年").bizName("year_time")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("总部地点").element(SchemaElement.builder()
                        .id(8L).name("总部地点").bizName("headquarter_address")
                        .type(SchemaElementType.DIMENSION).build()).build()
        );
        String histSql = "SELECT `公司名称`, `营收`, `利润` FROM `企业数据集` "
                + "WHERE `财年` = '2024' AND `总部地点` = '加州' GROUP BY `公司名称`";

        String prompt = NL2SQLParser.generateHistorySchemaPrompt(matches, histSql);
        assertEquals("'metrics:':[营收,利润],'dimensions:':[公司名称,财年,总部地点],'values:':[]", prompt);
    }

    @Test
    void generateHistorySchemaPromptKeepsValueMatchesAndFallsBackSafely() {
        List<SchemaElementMatch> matches = Arrays.asList(
                SchemaElementMatch.builder().word("营收").element(SchemaElement.builder()
                        .id(1L).name("营收").bizName("revenue")
                        .type(SchemaElementType.METRIC).build()).build(),
                SchemaElementMatch.builder().word("品牌成立时间").element(SchemaElement.builder()
                        .id(2L).name("品牌成立时间").bizName("brand_established_time")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("加州").element(SchemaElement.builder()
                        .id(3L).name("总部地点").bizName("headquarter_address")
                        .type(SchemaElementType.VALUE).build()).build(),
                SchemaElementMatch.builder().word("纽约").element(SchemaElement.builder()
                        .id(4L).name("分支地点").bizName("branch_address")
                        .type(SchemaElementType.VALUE).build()).build()
        );
        String histSql = "SELECT `营收` FROM `企业数据集` WHERE `总部地点` = '加州'";
        assertEquals("'metrics:':[营收],'dimensions:':[],'values:':[加州]",
                NL2SQLParser.generateHistorySchemaPrompt(matches, histSql));

        // 非法 SQL 安全回退到去重后的原 schema
        List<SchemaElementMatch> dupMatches = Arrays.asList(
                SchemaElementMatch.builder().word("公司id").element(SchemaElement.builder()
                        .id(4L).name("公司id").bizName("company_id")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司id").element(SchemaElement.builder()
                        .id(5L).name("公司id").bizName("company_id")
                        .type(SchemaElementType.DIMENSION).build()).build()
        );
        assertEquals("'metrics:':[],'dimensions:':[公司id],'values:':[]",
                NL2SQLParser.generateHistorySchemaPrompt(dupMatches, "NOT A VALID SQL ???"));
    }

    @Test
    void rewriteMultiTurnIfNeededUsesRewrittenHistoryQuestionAndSqlScopedSchema() {
        String histSql = "SELECT `公司名称`, `营收`, `利润` FROM `企业数据集` "
                + "WHERE `财年` = '2024' AND `总部地点` = '加州' GROUP BY `公司名称`";
        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder()
                .id(2L).dataSetId(2L).name("企业数据集").type(SchemaElementType.DATASET).build());
        lastParse.getSqlInfo().setCorrectedS2SQL(histSql);
        lastParse.getProperties().put(
                com.tencent.supersonic.common.pojo.Text2SQLExemplar.PROPERTY_KEY,
                Collections.singletonMap("question", "2024年总部在加州的各公司的营收和利润是多少？"));
        lastParse.setElementMatches(Arrays.asList(
                SchemaElementMatch.builder().word("营收").element(SchemaElement.builder()
                        .id(1L).name("营收").bizName("revenue")
                        .type(SchemaElementType.METRIC).build()).build(),
                SchemaElementMatch.builder().word("利润").element(SchemaElement.builder()
                        .id(2L).name("利润").bizName("profit")
                        .type(SchemaElementType.METRIC).build()).build(),
                SchemaElementMatch.builder().word("品牌成立时间").element(SchemaElement.builder()
                        .id(3L).name("品牌成立时间").bizName("brand_established_time")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司id").element(SchemaElement.builder()
                        .id(4L).name("公司id").bizName("company_id")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司id").element(SchemaElement.builder()
                        .id(5L).name("公司id").bizName("company_id")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司名称").element(SchemaElement.builder()
                        .id(6L).name("公司名称").bizName("company_name")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("财年").element(SchemaElement.builder()
                        .id(7L).name("财年").bizName("year_time")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("总部地点").element(SchemaElement.builder()
                        .id(8L).name("总部地点").bizName("headquarter_address")
                        .type(SchemaElementType.DIMENSION).build()).build()
        ));

        QueryResult histResult = new QueryResult();
        histResult.setQueryState(QueryState.SUCCESS);
        QueryResp lastQuery = new QueryResp();
        lastQuery.setQueryText("只看总部在加州的");
        lastQuery.setQueryResult(histResult);
        lastQuery.setParseInfos(Collections.singletonList(lastParse));

        ChatApp multiTurnApp = ChatApp.builder()
                .enable(true)
                .chatModelId(1)
                .prompt(com.tencent.supersonic.common.prompt.PromptRegistry.getInstance()
                        .getTemplate(NL2SQLParser.APP_KEY_MULTI_TURN))
                .build();
        Agent agent = new Agent();
        agent.setId(4);
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_MULTI_TURN, multiTurnApp));

        ChatParseReq req = ChatParseReq.builder()
                .chatId(101)
                .queryId(11L)
                .queryText("再对比一下它们2023年的数据")
                .build();
        ParseContext parseContext = new ParseContext(req, new ChatParseResp(11L));
        parseContext.setAgent(agent);

        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText("再对比一下它们2023年的数据");
        queryNLReq.setAgentEnabled(true);

        ChatManageService chatManageService = mock(ChatManageService.class);
        when(chatManageService.getChatQueries(101)).thenReturn(Collections.singletonList(lastQuery));

        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        MapResp mapResp = new MapResp("再对比一下它们2023年的数据", new SchemaMapInfo());
        when(chatLayerService.map(any(QueryNLReq.class))).thenReturn(mapResp);

        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000/v1")
                .modelName("test-model")
                .apiKey("test-key")
                .build();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        ArgumentCaptor<UserMessage> promptCaptor = ArgumentCaptor.forClass(UserMessage.class);
        when(mockModel.generate(promptCaptor.capture())).thenReturn(
                Response.from(AiMessage.from("对比总部在加州的各公司2024年和2023年的营收和利润")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> cfgHelper =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(chatManageService);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            cfgHelper.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(multiTurnApp)).thenReturn(modelConfig);
            provider.when(() -> ModelProvider.getChatModel(modelConfig)).thenReturn(mockModel);

            String rewritten = parser.rewriteMultiTurnIfNeeded(parseContext, queryNLReq);

            assertEquals("对比总部在加州的各公司2024年和2023年的营收和利润", rewritten);
            String renderedPrompt = promptCaptor.getValue().singleText();
            assertTrue(renderedPrompt.contains(
                    "#History Question: 2024年总部在加州的各公司的营收和利润是多少？"),
                    "Expected rewritten history question in prompt, got:\n" + renderedPrompt);
            assertTrue(renderedPrompt.contains(
                    "#History Mapped Schema: 'metrics:':[营收,利润],'dimensions:':[公司名称,财年,总部地点],'values:':[]"),
                    "Expected SQL-scoped history schema without noise in prompt, got:\n" + renderedPrompt);
            assertFalse(renderedPrompt.contains("品牌成立时间"),
                    "Unrelated brand dimension must not leak into history schema");
            assertFalse(renderedPrompt.contains("公司id,公司id"),
                    "Duplicate dimension names must not appear in history schema");
        }
    }

    @Test
    void rewriteMultiTurnUpdatesParseContextAndUsesRewrittenHistoryContext() {
        String histSql = "SELECT `公司名称`, `营收`, `利润` FROM `企业数据集` "
                + "WHERE `财年` = '2024' AND `总部地点` = '加州' GROUP BY `公司名称`";
        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder()
                .id(2L).dataSetId(2L).name("企业数据集").type(SchemaElementType.DATASET).build());
        lastParse.getSqlInfo().setCorrectedS2SQL(histSql);
        lastParse.getProperties().put(
                NL2SQLParser.REWRITTEN_QUERY_TEXT_PROPERTY,
                "2024年总部在加州的各公司的营收和利润是多少？");
        lastParse.setElementMatches(Arrays.asList(
                SchemaElementMatch.builder().word("营收").element(SchemaElement.builder()
                        .id(1L).name("营收").bizName("revenue")
                        .type(SchemaElementType.METRIC).build()).build(),
                SchemaElementMatch.builder().word("品牌成立时间").element(SchemaElement.builder()
                        .id(3L).name("品牌成立时间").bizName("brand_established_time")
                        .type(SchemaElementType.DIMENSION).build()).build(),
                SchemaElementMatch.builder().word("公司名称").element(SchemaElement.builder()
                        .id(6L).name("公司名称").bizName("company_name")
                        .type(SchemaElementType.DIMENSION).build()).build()
        ));

        QueryResult histResult = new QueryResult();
        histResult.setQueryState(QueryState.SUCCESS);
        QueryResp lastQuery = new QueryResp();
        lastQuery.setQueryText("只看总部在加州的");
        lastQuery.setQueryResult(histResult);
        lastQuery.setParseInfos(Collections.singletonList(lastParse));

        ChatApp multiTurnApp = ChatApp.builder()
                .enable(true)
                .chatModelId(1)
                .prompt(com.tencent.supersonic.common.prompt.PromptRegistry.getInstance()
                        .getTemplate(NL2SQLParser.APP_KEY_MULTI_TURN))
                .build();
        Agent agent = new Agent();
        agent.setId(4);
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_MULTI_TURN, multiTurnApp));

        ChatParseReq req = ChatParseReq.builder()
                .chatId(102)
                .queryId(12L)
                .queryText("再对比一下它们2023年的数据")
                .build();
        ParseContext parseContext = new ParseContext(req, new ChatParseResp(12L));
        parseContext.setAgent(agent);

        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText("再对比一下它们2023年的数据");

        ChatManageService chatManageService = mock(ChatManageService.class);
        when(chatManageService.getChatQueries(102)).thenReturn(Collections.singletonList(lastQuery));

        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        MapResp mapResp = new MapResp("再对比一下它们2023年的数据", new SchemaMapInfo());
        when(chatLayerService.map(any(QueryNLReq.class))).thenReturn(mapResp);

        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000/v1")
                .modelName("test-model")
                .apiKey("test-key")
                .build();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        ArgumentCaptor<UserMessage> promptCaptor = ArgumentCaptor.forClass(UserMessage.class);
        when(mockModel.generate(promptCaptor.capture())).thenReturn(
                Response.from(AiMessage.from("对比总部在加州的各公司2024年和2023年的营收和利润")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> cfgHelper =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(chatManageService);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            cfgHelper.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(multiTurnApp)).thenReturn(modelConfig);
            provider.when(() -> ModelProvider.getChatModel(modelConfig)).thenReturn(mockModel);

            parser.rewriteMultiTurn(parseContext, queryNLReq);

            assertEquals("对比总部在加州的各公司2024年和2023年的营收和利润",
                    queryNLReq.getQueryText());
            assertEquals("对比总部在加州的各公司2024年和2023年的营收和利润",
                    parseContext.getRewrittenQueryText());
            String renderedPrompt = promptCaptor.getValue().singleText();
            assertTrue(renderedPrompt.contains(
                    "#History Question: 2024年总部在加州的各公司的营收和利润是多少？"));
            assertTrue(renderedPrompt.contains(
                    "#History Mapped Schema: 'metrics:':[营收],'dimensions:':[公司名称],'values:':[]"));
            assertFalse(renderedPrompt.contains("品牌成立时间"));
        }
    }

    @Test
    void isDegenerateHistoryEchoDetectsHistoryRepeatWithPunctuationAndAllowsNormalFollowUp() {
        String originalOutOfScope = "昨天北京的天气怎么样？ / 上个月各门店的退货率是多少？";
        String historyQuestion = "2025年营收最高的是哪个公司？";

        assertTrue(NL2SQLParser.isDegenerateHistoryEcho(
                "2025年营收最高的是哪个公司？", originalOutOfScope, historyQuestion, historyQuestion));
        assertTrue(NL2SQLParser.isDegenerateHistoryEcho(
                "2025年营收最高的是哪个公司", originalOutOfScope, historyQuestion, historyQuestion));
        assertTrue(NL2SQLParser.isDegenerateHistoryEcho(
                "只看总部在加州的", originalOutOfScope,
                "2024年总部在加州的各公司的营收和利润是多少？", "只看总部在加州的？"));

        // 正常多轮追问改写（带新条件）不应被拦截
        assertFalse(NL2SQLParser.isDegenerateHistoryEcho(
                "2024年营收最高的是哪个公司？", "那2024年呢？", historyQuestion, historyQuestion));
        // 用户自己重复提同一问题时，改写与原问题一致，不应判定为异常复读
        assertFalse(NL2SQLParser.isDegenerateHistoryEcho(
                historyQuestion, historyQuestion, historyQuestion, historyQuestion));
    }

    @Test
    void rewriteMultiTurnIfNeededRejectsDegenerateHistoryEchoOnOutOfScopeQuestion() {
        String histSql = "SELECT `公司名称`, SUM(`营收`) AS `总营收` FROM `企业数据集` "
                + "WHERE `财年` = 2025 GROUP BY `公司名称` ORDER BY `总营收` DESC LIMIT 1";
        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder()
                .id(2L).dataSetId(2L).name("企业数据集").type(SchemaElementType.DATASET).build());
        lastParse.getSqlInfo().setCorrectedS2SQL(histSql);
        lastParse.setElementMatches(Arrays.asList(
                SchemaElementMatch.builder().word("营收").element(SchemaElement.builder()
                        .id(1L).name("营收").bizName("revenue")
                        .type(SchemaElementType.METRIC).build()).build(),
                SchemaElementMatch.builder().word("财年").element(SchemaElement.builder()
                        .id(7L).name("财年").bizName("year_time")
                        .type(SchemaElementType.DIMENSION).build()).build()
        ));

        QueryResult histResult = new QueryResult();
        histResult.setQueryState(QueryState.SUCCESS);
        QueryResp lastQuery = new QueryResp();
        lastQuery.setQueryText("2025年营收最高的是哪个公司？");
        lastQuery.setQueryResult(histResult);
        lastQuery.setParseInfos(Collections.singletonList(lastParse));

        ChatApp multiTurnApp = ChatApp.builder()
                .enable(true)
                .chatModelId(1)
                .prompt(com.tencent.supersonic.common.prompt.PromptRegistry.getInstance()
                        .getTemplate(NL2SQLParser.APP_KEY_MULTI_TURN))
                .build();
        Agent agent = new Agent();
        agent.setId(4);
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_MULTI_TURN, multiTurnApp));

        String outOfScope = "昨天北京的天气怎么样？ / 上个月各门店的退货率是多少？";
        ChatParseReq req = ChatParseReq.builder()
                .chatId(103)
                .queryId(20L)
                .queryText(outOfScope)
                .build();
        ParseContext parseContext = new ParseContext(req, new ChatParseResp(20L));
        parseContext.setAgent(agent);

        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText(outOfScope);
        queryNLReq.setAgentEnabled(true);

        ChatManageService chatManageService = mock(ChatManageService.class);
        when(chatManageService.getChatQueries(103)).thenReturn(Collections.singletonList(lastQuery));

        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        MapResp mapResp = new MapResp(outOfScope, new SchemaMapInfo());
        mapResp.setNoMatchingDataSet(true);
        when(chatLayerService.map(any(QueryNLReq.class))).thenReturn(mapResp);

        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000/v1")
                .modelName("test-model")
                .apiKey("test-key")
                .build();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        ArgumentCaptor<UserMessage> promptCaptor = ArgumentCaptor.forClass(UserMessage.class);
        when(mockModel.generate(promptCaptor.capture())).thenReturn(
                Response.from(AiMessage.from("2025年营收最高的是哪个公司？")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> cfgHelper =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(chatManageService);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            cfgHelper.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(multiTurnApp)).thenReturn(modelConfig);
            provider.when(() -> ModelProvider.getChatModel(modelConfig)).thenReturn(mockModel);

            String rewritten = parser.rewriteMultiTurnIfNeeded(parseContext, queryNLReq);

            assertNull(rewritten, "Degenerate history echo must be rejected so original question is preserved");
            String renderedPrompt = promptCaptor.getValue().singleText();
            int standaloneRuleIdx = renderedPrompt.indexOf("最高优先级");
            int historySqlRuleIdx = renderedPrompt.indexOf("继承的分析主体与分组实体");
            assertTrue(standaloneRuleIdx > 0 && historySqlRuleIdx > standaloneRuleIdx,
                    "Standalone no-rewrite rule must appear before follow-up SQL anchor rule");
        }
    }

    @Test
    void rewriteMultiTurnRejectsDegenerateHistoryEchoAndPreservesOriginalQuestion() {
        String histSql = "SELECT `公司名称`, SUM(`营收`) AS `总营收` FROM `企业数据集` "
                + "WHERE `财年` = 2025 GROUP BY `公司名称` ORDER BY `总营收` DESC LIMIT 1";
        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder()
                .id(2L).dataSetId(2L).name("企业数据集").type(SchemaElementType.DATASET).build());
        lastParse.getSqlInfo().setCorrectedS2SQL(histSql);

        QueryResult histResult = new QueryResult();
        histResult.setQueryState(QueryState.SUCCESS);
        QueryResp lastQuery = new QueryResp();
        lastQuery.setQueryText("2025年营收最高的是哪个公司？");
        lastQuery.setQueryResult(histResult);
        lastQuery.setParseInfos(Collections.singletonList(lastParse));

        ChatApp multiTurnApp = ChatApp.builder()
                .enable(true)
                .chatModelId(1)
                .prompt(com.tencent.supersonic.common.prompt.PromptRegistry.getInstance()
                        .getTemplate(NL2SQLParser.APP_KEY_MULTI_TURN))
                .build();
        Agent agent = new Agent();
        agent.setId(4);
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_MULTI_TURN, multiTurnApp));

        String outOfScope = "昨天北京的天气怎么样？ / 上个月各门店的退货率是多少？";
        ChatParseReq req = ChatParseReq.builder()
                .chatId(104)
                .queryId(21L)
                .queryText(outOfScope)
                .build();
        ParseContext parseContext = new ParseContext(req, new ChatParseResp(21L));
        parseContext.setAgent(agent);

        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText(outOfScope);

        ChatManageService chatManageService = mock(ChatManageService.class);
        when(chatManageService.getChatQueries(104)).thenReturn(Collections.singletonList(lastQuery));

        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        MapResp mapResp = new MapResp(outOfScope, new SchemaMapInfo());
        when(chatLayerService.map(any(QueryNLReq.class))).thenReturn(mapResp);

        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000/v1")
                .modelName("test-model")
                .apiKey("test-key")
                .build();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        when(mockModel.generate(any(UserMessage.class))).thenReturn(
                Response.from(AiMessage.from("2025年营收最高的是哪个公司？")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> cfgHelper =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(chatManageService);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            cfgHelper.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(multiTurnApp)).thenReturn(modelConfig);
            provider.when(() -> ModelProvider.getChatModel(modelConfig)).thenReturn(mockModel);

            parser.rewriteMultiTurn(parseContext, queryNLReq);

            assertEquals(outOfScope, queryNLReq.getQueryText());
            assertNull(parseContext.getRewrittenQueryText());
        }
    }

    @Test
    void isInvalidRelativeTimeYearShiftBlocksHistoryAnchoredYearAndAllowsValidRewrites() {
        java.time.LocalDate today = java.time.LocalDate.of(2026, 12, 10);

        // Standalone "去年" wrongly anchored to history year 2024 -> 2023 must be blocked
        assertTrue(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "2023年访问超音数最多的用户是谁？", "去年访问超音数最多的用户是谁？", today));
        // Comparison follow-up wrongly rewriting "去年" to 2023 must be blocked
        assertTrue(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "对比2024年和2023年各部门访问次数", "和去年比呢", today));
        // "今年" wrongly rewritten to 2024 must be blocked
        assertTrue(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "2024年各部门访问次数", "今年呢？", today));
        // English "last year" wrongly rewritten to 2023 must be blocked
        assertTrue(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "Who visited most in 2023?", "Who visited most last year?", today));

        // Valid rewrites preserving relative wording or resolving to true calendar year pass
        assertFalse(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "2025年访问超音数最多的用户是谁？", "去年访问超音数最多的用户是谁？", today));
        assertFalse(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "对比2024年和去年各部门访问次数", "和去年比呢", today));
        assertFalse(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "对比2024年和2025年各部门访问次数", "和去年比呢", today));
        assertFalse(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "2026年各部门访问次数", "今年呢？", today));
        assertFalse(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "Who visited most in 2025?", "Who visited most last year?", today));
        // YoY phrase "去年同期" relative to historical period is excluded from blocking
        assertFalse(NL2SQLParser.isInvalidRelativeTimeYearShift(
                "2023年5月销售额", "去年同期呢？", today));
    }

    @Test
    void rewriteMultiTurnIfNeededRejectsHistoryAnchoredRelativeYearAndPassesCurrentDate() {
        String histSql = "SELECT `部门`, SUM(`访问次数`) AS `访问次数` FROM `超音数数据集` "
                + "WHERE `数据日期` >= '2024-01-01' AND `数据日期` <= '2024-12-31' "
                + "GROUP BY `部门` ORDER BY `访问次数` DESC";
        SemanticParseInfo lastParse = new SemanticParseInfo();
        lastParse.setDataSet(SchemaElement.builder()
                .id(1L).dataSetId(1L).name("超音数数据集").type(SchemaElementType.DATASET).build());
        lastParse.getSqlInfo().setCorrectedS2SQL(histSql);

        QueryResult histResult = new QueryResult();
        histResult.setQueryState(QueryState.SUCCESS);
        QueryResp lastQuery = new QueryResp();
        lastQuery.setQueryText("2024年超音数各部门的访问次数排名");
        lastQuery.setQueryResult(histResult);
        lastQuery.setParseInfos(Collections.singletonList(lastParse));

        ChatApp multiTurnApp = ChatApp.builder()
                .enable(true)
                .chatModelId(1)
                .prompt(com.tencent.supersonic.common.prompt.PromptRegistry.getInstance()
                        .getTemplate(NL2SQLParser.APP_KEY_MULTI_TURN))
                .build();
        Agent agent = new Agent();
        agent.setId(1);
        agent.setChatAppConfig(Collections.singletonMap(NL2SQLParser.APP_KEY_MULTI_TURN, multiTurnApp));

        String original = "去年访问超音数最多的用户是谁？";
        ChatParseReq req = ChatParseReq.builder()
                .chatId(105)
                .queryId(22L)
                .queryText(original)
                .build();
        ParseContext parseContext = new ParseContext(req, new ChatParseResp(22L));
        parseContext.setAgent(agent);

        QueryNLReq queryNLReq = new QueryNLReq();
        queryNLReq.setQueryText(original);
        queryNLReq.setAgentEnabled(true);

        ChatManageService chatManageService = mock(ChatManageService.class);
        when(chatManageService.getChatQueries(105)).thenReturn(Collections.singletonList(lastQuery));

        ChatLayerService chatLayerService = mock(ChatLayerService.class);
        MapResp mapResp = new MapResp(original, new SchemaMapInfo());
        when(chatLayerService.map(any(QueryNLReq.class))).thenReturn(mapResp);

        ChatModelConfig modelConfig = ChatModelConfig.builder()
                .provider("OPEN_AI")
                .baseUrl("http://localhost:8000/v1")
                .modelName("test-model")
                .apiKey("test-key")
                .build();
        ChatLanguageModel mockModel = mock(ChatLanguageModel.class);
        ArgumentCaptor<UserMessage> promptCaptor = ArgumentCaptor.forClass(UserMessage.class);
        // Simulate buggy model computing 2024 - 1 = 2023
        when(mockModel.generate(promptCaptor.capture())).thenReturn(
                Response.from(AiMessage.from("2023年访问超音数最多的用户是谁？")));

        try (MockedStatic<ContextUtils> beans = mockStatic(ContextUtils.class);
                MockedStatic<com.tencent.supersonic.headless.server.utils.ModelConfigHelper> cfgHelper =
                        mockStatic(com.tencent.supersonic.headless.server.utils.ModelConfigHelper.class);
                MockedStatic<ModelProvider> provider = mockStatic(ModelProvider.class)) {
            beans.when(() -> ContextUtils.getBean(ChatManageService.class)).thenReturn(chatManageService);
            beans.when(() -> ContextUtils.getBean(ChatLayerService.class)).thenReturn(chatLayerService);
            cfgHelper.when(() -> com.tencent.supersonic.headless.server.utils.ModelConfigHelper
                    .getChatModelConfig(multiTurnApp)).thenReturn(modelConfig);
            provider.when(() -> ModelProvider.getChatModel(modelConfig)).thenReturn(mockModel);

            String rewritten = parser.rewriteMultiTurnIfNeeded(parseContext, queryNLReq);

            assertNull(rewritten, "Wrong history-anchored year rewrite (2023) must be rejected");
            String renderedPrompt = promptCaptor.getValue().singleText();
            assertTrue(renderedPrompt.contains("#Current Date: " + java.time.LocalDate.now()),
                    "Prompt must include #Current Date");
            assertTrue(renderedPrompt.contains("相对时间严禁按历史年份推算"),
                    "Prompt must include relative-time grounding rule");
        }
    }
}
