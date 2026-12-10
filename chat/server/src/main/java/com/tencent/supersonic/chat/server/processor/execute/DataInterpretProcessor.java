package com.tencent.supersonic.chat.server.processor.execute;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryReviewResult;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryStatus;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryFilter;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryUpdateReq;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.parser.PlainTextParser;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.persistence.repository.ChatQueryRepository;
import com.tencent.supersonic.chat.server.pojo.ChatContext;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.ChatContextService;
import com.tencent.supersonic.chat.server.service.DebugTraceService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.chat.server.service.impl.ChatQueryServiceImpl;
import com.tencent.supersonic.chat.server.util.ResultFormatter;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.PipelineTraceContext;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.output.Response;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * DataInterpretProcessor verifies query result relevance/consistency and interprets query results
 * to make them clearer and more reliable for business users.
 */
@Slf4j
public class DataInterpretProcessor implements ExecuteResultProcessor {

    public static String tip = DataInterpretHelper.STREAMING_TIP;
    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    private static final long STREAM_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(5);
    private static final long SAVE_AWAIT_SECONDS = 5L;

    private static final ConcurrentHashMap<Long, DataInterpretHelper.StreamingInterpretState> STREAM_CACHE =
            new ConcurrentHashMap<>();

    public static final String APP_KEY = "DATA_INTERPRETER";
    private static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    public DataInterpretProcessor() {
        ChatAppManager.register(APP_KEY, ChatApp.builder().prompt(INSTRUCTION).name("结果数据解读")
                .appModule(AppModule.CHAT).description("通过大模型对结果数据做相关性校验与提炼总结")
                .enable(true).build());
    }

    public static String getTextSummary(Long queryId) {
        if (queryId == null) {
            return "";
        }
        evictExpiredCache();
        DataInterpretHelper.StreamingInterpretState state = STREAM_CACHE.get(queryId);
        return state != null ? state.getVisibleText() : "";
    }

    public static DataInterpretHelper.StreamingSnapshot getStreamingSnapshot(Long queryId) {
        if (queryId == null) {
            return null;
        }
        evictExpiredCache();
        DataInterpretHelper.StreamingInterpretState state = STREAM_CACHE.get(queryId);
        if (state == null) {
            return null;
        }
        DataInterpretHelper.StreamingSnapshot snapshot = state.toSnapshot();
        if (!snapshot.isInProgress()) {
            STREAM_CACHE.remove(queryId, state);
        }
        return snapshot;
    }

    public static void markQuerySaved(Long queryId) {
        if (queryId == null) {
            return;
        }
        DataInterpretHelper.StreamingInterpretState state = STREAM_CACHE.get(queryId);
        if (state != null) {
            state.markSaved();
        }
    }

    public static void clearCacheForTest() {
        STREAM_CACHE.clear();
    }

    private static void evictExpiredCache() {
        STREAM_CACHE.entrySet().removeIf(entry -> entry.getValue().isExpired(STREAM_CACHE_TTL_MS));
    }

    @Override
    public boolean accept(ExecuteContext executeContext) {
        if (executeContext == null || executeContext.getResponse() == null) {
            return false;
        }
        if (executeContext.getParseInfo() != null
                && PlainTextParser.QUERY_MODE.equals(executeContext.getParseInfo().getQueryMode())) {
            return false;
        }
        Agent agent = executeContext.getAgent();
        if (agent == null || agent.getChatAppConfig() == null) {
            return false;
        }
        ChatApp chatApp = agent.getChatAppConfig().get(APP_KEY);
        QueryResult response = executeContext.getResponse();
        boolean hasInterpretablePayload = StringUtils.isNotBlank(response.getTextResult())
                || (QueryState.SUCCESS.equals(response.getQueryState())
                && CollectionUtils.isNotEmpty(response.getQueryColumns()));
        return Objects.nonNull(chatApp) && chatApp.isEnable()
                && hasInterpretablePayload
                && StringUtils.isBlank(response.getTextSummary());
    }

    @Override
    public void process(ExecuteContext executeContext) {
        QueryResult queryResult = executeContext.getResponse();
        Agent agent = executeContext.getAgent();
        ChatApp chatApp = agent.getChatAppConfig().get(APP_KEY);

        String question = DataInterpretHelper.resolveQuestion(executeContext);
        String sql = DataInterpretHelper.resolveSql(executeContext);

        // Rule-layer short-circuit for 0-row SQL results (0ms, zero LLM token cost)
        if (DataInterpretHelper.isEmptyTabularResult(queryResult)) {
            DataInterpretHelper.InterpretOutcome emptyOutcome =
                    DataInterpretHelper.buildEmptyResultOutcome(question, sql, executeContext);
            applyOutcome(queryResult, emptyOutcome);
            queryResult.setInterpretStreaming(false);
            PipelineTrace.status(TraceNode.TraceStatus.FALLBACK);
            PipelineTrace.attr("shortCircuit", "EMPTY_TABULAR_RESULT");
            PipelineTrace.attr("interpretStatus", emptyOutcome.getStatus());
            PipelineTrace.summary("查询结果 0 行，规则短路跳过大模型解读");
            return;
        }

        RenderedPrompt renderedPrompt = renderInterpretPrompt(executeContext, chatApp, question, sql);

        Long queryId = executeContext.getRequest() != null
                ? executeContext.getRequest().getQueryId() : null;
        boolean useStreaming = executeContext.getRequest() != null
                && executeContext.getRequest().isStreamingResult()
                && queryId != null;

        if (useStreaming) {
            processStreaming(executeContext, chatApp, renderedPrompt, question, queryId);
        } else {
            processSync(executeContext, chatApp, renderedPrompt, question);
        }
    }

    private RenderedPrompt renderInterpretPrompt(ExecuteContext executeContext, ChatApp chatApp,
            String question, String sql) {
        String formattedData = DataInterpretHelper.formatDataForInterpret(
                executeContext, ResultFormatter.DEFAULT_INTERPRET_MAX_ROWS);
        String schemaContext = DataInterpretHelper.buildSchemaContext(executeContext);
        String ruleHints = DataInterpretHelper.buildRuleHints(
                executeContext, ResultFormatter.DEFAULT_INTERPRET_MAX_ROWS);

        Map<String, Object> variable = new HashMap<>();
        variable.put("question", question);
        variable.put("data", formattedData);
        variable.put("sql", sql);
        variable.put("schemaContext", schemaContext);
        variable.put("ruleHints", ruleHints);

        return PromptRegistry.getInstance()
                .render(APP_KEY, null, chatApp.getPrompt(), variable);
    }

    private DataInterpretHelper.InterpretOutcome interpretOnceWithoutCorrection(
            ExecuteContext probeContext, ChatApp chatApp) {
        String probeQuestion = DataInterpretHelper.resolveQuestion(probeContext);
        String probeSql = DataInterpretHelper.resolveSql(probeContext);
        RenderedPrompt renderedPrompt =
                renderInterpretPrompt(probeContext, chatApp, probeQuestion, probeSql);
        Prompt prompt = renderedPrompt.toLangChainPrompt();
        ChatLanguageModel chatLanguageModel = resolveChatLanguageModel(chatApp);
        long startTime = System.currentTimeMillis();
        Response<AiMessage> response = chatLanguageModel.generate(prompt.toUserMessage());
        String rawAnswer = response != null && response.content() != null
                ? response.content().text() : "";
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "DataInterpretProcessorVerify",
                probeQuestion, renderedPrompt, rawAnswer, startTime);
        if (StringUtils.isBlank(rawAnswer)) {
            return null;
        }
        return DataInterpretHelper.parseResponse(rawAnswer);
    }

    private void processSync(ExecuteContext executeContext, ChatApp chatApp,
            RenderedPrompt renderedPrompt, String question) {
        Prompt prompt = renderedPrompt.toLangChainPrompt();
        QueryResult queryResult = executeContext.getResponse();
        ChatLanguageModel chatLanguageModel = resolveChatLanguageModel(chatApp);
        long startTime = System.currentTimeMillis();
        Response<AiMessage> response = chatLanguageModel.generate(prompt.toUserMessage());
        String rawAnswer = response != null && response.content() != null
                ? response.content().text() : "";
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "DataInterpretProcessor",
                question, renderedPrompt, rawAnswer, startTime);
        if (StringUtils.isNotBlank(rawAnswer)) {
            DataInterpretHelper.InterpretOutcome outcome =
                    DataInterpretHelper.parseResponse(rawAnswer);
            applyOutcome(queryResult, outcome);
            queryResult.setInterpretStreaming(false);
            PipelineTrace.attr("interpretStatus", outcome.getStatus());
            PipelineTrace.attr("interpretRelevance", outcome.getRelevance());
            PipelineTrace.summary("解读状态=" + outcome.getStatus()
                    + ", 相关性=" + outcome.getRelevance());
            if (DataInterpretHelper.STATUS_MISMATCH.equals(outcome.getStatus())) {
                ExecutionFeedbackCorrector corrector = resolveExecutionFeedbackCorrector();
                ExecutionFeedbackCorrector.CorrectionResult correction = corrector == null
                        ? null
                        : PipelineTrace.span("POST_PROCESS", "RESULT_FEEDBACK_CORRECTING",
                                "PROCESSOR", () -> corrector.tryCorrectOnMismatch(
                                        executeContext, outcome,
                                        probeCtx -> interpretOnceWithoutCorrection(
                                                probeCtx, chatApp)));
                if (correction != null && correction.isAdopted()
                        && correction.getVerifiedOutcome() != null) {
                    queryResult.setAggregateInfo(null);
                    reapplyUnitCompletion(queryResult, executeContext.getAgent());
                    applyOutcome(queryResult, correction.getVerifiedOutcome());
                    queryResult.setInterpretStreaming(false);
                    PipelineTrace.attr("mismatchCorrected", true);
                    PipelineTrace.attr("interpretStatus",
                            correction.getVerifiedOutcome().getStatus());
                    PipelineTrace.attr("interpretRelevance",
                            correction.getVerifiedOutcome().getRelevance());
                    PipelineTrace.summary("MISMATCH 经执行反馈修正后收敛为 "
                            + correction.getVerifiedOutcome().getStatus());
                } else {
                    handleMismatchProtection(executeContext, outcome);
                }
            }
        }
    }

    private void processStreaming(ExecuteContext executeContext, ChatApp chatApp,
            RenderedPrompt renderedPrompt, String question, Long queryId) {
        Prompt prompt = renderedPrompt.toLangChainPrompt();
        evictExpiredCache();
        StreamingChatLanguageModel chatLanguageModel = resolveStreamingChatLanguageModel(chatApp);
        DataInterpretHelper.StreamingInterpretState state =
                new DataInterpretHelper.StreamingInterpretState();
        STREAM_CACHE.put(queryId, state);
        executeContext.getResponse().setInterpretStreaming(true);
        PipelineTrace.summary("已启动异步流式结果解读（完成后归档至 DATA_INTERPRET 阶段）");

        boolean shouldPersist = shouldPersistResult(executeContext);
        boolean debugEnabled = executeContext.getAgent() != null
                && executeContext.getAgent().isDebugEnabled();
        long streamStart = System.currentTimeMillis();
        chatLanguageModel.generate(prompt.toUserMessage(),
                new StreamingResponseHandler<AiMessage>() {
                    @Override
                    public void onNext(String token) {
                        state.appendToken(token);
                    }

                    @Override
                    public void onComplete(Response<AiMessage> response) {
                        PipelineTraceContext.SessionScope traceScope = PipelineTrace.open(
                                "DATA_INTERPRET", "结果数据解读(流式)", debugEnabled, streamStart);
                        try {
                            String rawAnswer = state.getRawText();
                            if (StringUtils.isBlank(rawAnswer) && response != null
                                    && response.content() != null) {
                                rawAnswer = response.content().text();
                            }
                            KeyPipelineLogUtils.logTimedCall(keyPipelineLog,
                                    "DataInterpretProcessor", question, renderedPrompt,
                                    rawAnswer, streamStart);
                            DataInterpretHelper.InterpretOutcome outcome =
                                    DataInterpretHelper.parseResponse(rawAnswer);
                            state.complete(outcome);
                            PipelineTrace.attr("interpretStatus", outcome.getStatus());
                            PipelineTrace.attr("interpretRelevance", outcome.getRelevance());
                            PipelineTrace.summary("流式解读完成 · 状态=" + outcome.getStatus()
                                    + ", 相关性=" + outcome.getRelevance());
                            if (DataInterpretHelper.STATUS_MISMATCH.equals(outcome.getStatus())) {
                                handleMismatchProtection(executeContext, outcome);
                            }
                            if (shouldPersist) {
                                state.awaitSaved(SAVE_AWAIT_SECONDS, TimeUnit.SECONDS);
                                persistStreamingOutcome(queryId, outcome);
                                STREAM_CACHE.remove(queryId, state);
                            }
                        } catch (Exception e) {
                            PipelineTrace.status(TraceNode.TraceStatus.FAILED);
                            log.error("Failed to finalize streaming interpretation for queryId={}",
                                    queryId, e);
                            STREAM_CACHE.remove(queryId, state);
                        } finally {
                            if (traceScope.isActive()) {
                                TraceNode root = traceScope.finish();
                                traceScope.close();
                                persistStreamingTrace(queryId, root);
                            } else {
                                traceScope.close();
                            }
                        }
                    }

                    @Override
                    public void onError(Throwable error) {
                        log.error("DataInterpretProcessor streaming error for queryId={}",
                                queryId, error);
                        if (debugEnabled) {
                            try (PipelineTraceContext.SessionScope traceScope = PipelineTrace.open(
                                    "DATA_INTERPRET", "结果数据解读(流式)", true, streamStart)) {
                                PipelineTrace.status(TraceNode.TraceStatus.FAILED);
                                PipelineTrace.summary("流式解读失败: " + error.getMessage());
                                persistStreamingTrace(queryId, traceScope.finish());
                            }
                        }
                        STREAM_CACHE.remove(queryId, state);
                    }
                });
    }

    private void persistStreamingTrace(Long queryId, TraceNode root) {
        if (queryId == null || root == null) {
            return;
        }
        try {
            DebugTraceService traceService = ContextUtils.getBean(DebugTraceService.class);
            if (traceService != null) {
                traceService.savePhase(queryId, "DATA_INTERPRET", root);
            }
        } catch (Exception e) {
            log.debug("DebugTraceService unavailable during streaming finalize: {}", e.getMessage());
        }
    }

    private void persistStreamingOutcome(Long queryId,
            DataInterpretHelper.InterpretOutcome outcome) {
        ChatQueryRepository chatQueryRepository = resolveChatQueryRepository();
        if (chatQueryRepository == null) {
            return;
        }
        ChatQueryDO chatQueryDO = chatQueryRepository.getChatQueryDO(queryId);
        if (chatQueryDO == null || StringUtils.isBlank(chatQueryDO.getQueryResult())) {
            log.warn("Cannot persist streaming interpretation: ChatQueryDO missing or empty for queryId={}",
                    queryId);
            return;
        }
        JSONObject persisted = JSON.parseObject(chatQueryDO.getQueryResult());
        if (persisted == null) {
            return;
        }
        persisted.put("textSummary", outcome.getSummary());
        persisted.put("interpretStatus", outcome.getStatus());
        persisted.put("interpretRelevance", outcome.getRelevance());
        if (StringUtils.isNotBlank(outcome.getWarning())) {
            persisted.put("interpretWarning", outcome.getWarning());
        } else {
            persisted.remove("interpretWarning");
        }
        persisted.put("interpretStreaming", false);
        chatQueryDO.setQueryResult(persisted.toJSONString());
        chatQueryRepository.updateChatQuery(chatQueryDO);
    }

    private void applyOutcome(QueryResult queryResult,
            DataInterpretHelper.InterpretOutcome outcome) {
        if (queryResult == null || outcome == null) {
            return;
        }
        if (StringUtils.isNotBlank(outcome.getSummary())) {
            queryResult.setTextSummary(outcome.getSummary());
        }
        queryResult.setInterpretStatus(outcome.getStatus());
        queryResult.setInterpretRelevance(outcome.getRelevance());
        queryResult.setInterpretWarning(outcome.getWarning());
    }

    private boolean shouldPersistResult(ExecuteContext executeContext) {
        if (executeContext == null || executeContext.getRequest() == null) {
            return false;
        }
        if (executeContext.getRequest().isDecompositionChild()) {
            return false;
        }
        Integer parseId = executeContext.getRequest().getParseId();
        return parseId == null || parseId <= 1;
    }

    /**
     * Prevent MISMATCH results from polluting ChatMemory (few-shot store) and multi-turn ChatContext.
     */
    protected void handleMismatchProtection(ExecuteContext executeContext,
            DataInterpretHelper.InterpretOutcome outcome) {
        if (executeContext == null || executeContext.getRequest() == null) {
            return;
        }
        Long queryId = executeContext.getRequest().getQueryId();
        String comment = StringUtils.defaultIfBlank(outcome.getWarning(),
                "Flagged as MISMATCH by DataInterpretProcessor");

        // 1. Mark any PENDING ChatMemory created for this query as DISABLED / NEGATIVE
        if (queryId != null) {
            try {
                MemoryService memoryService = resolveMemoryService();
                if (memoryService != null) {
                    List<ChatMemory> memories = memoryService.getMemories(
                            ChatMemoryFilter.builder().queryId(queryId).build());
                    if (CollectionUtils.isNotEmpty(memories)) {
                        User user = executeContext.getRequest().getUser() != null
                                ? executeContext.getRequest().getUser() : User.getDefaultUser();
                        for (ChatMemory memory : memories) {
                            if (memory.getId() == null) {
                                continue;
                            }
                            ChatMemoryUpdateReq updateReq = ChatMemoryUpdateReq.builder()
                                    .id(memory.getId())
                                    .status(MemoryStatus.DISABLED)
                                    .llmReviewRet(MemoryReviewResult.NEGATIVE)
                                    .llmReviewCmt(comment)
                                    .build();
                            memoryService.updateMemory(updateReq, user);
                        }
                        log.info("Marked {} ChatMemory record(s) as DISABLED/NEGATIVE due to MISMATCH for queryId={}",
                                memories.size(), queryId);
                        PipelineTrace.attr("mismatchDisabledMemoryCount", memories.size());
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to mark ChatMemory as DISABLED for mismatched queryId={}",
                        queryId, e);
            }
        }

        // 2. Roll back ChatContext if it still points to this mismatched parseInfo
        if (!executeContext.getRequest().isDecompositionChild()
                && executeContext.getRequest().getChatId() != null
                && executeContext.getParseInfo() != null) {
            try {
                ChatContextService chatContextService = resolveChatContextService();
                if (chatContextService != null) {
                    ChatContext chatCtx = chatContextService
                            .getOrCreateContext(executeContext.getRequest().getChatId());
                    if (chatCtx != null && Objects.equals(
                            chatCtx.getParseInfo(), executeContext.getParseInfo())) {
                        SemanticParseInfo previous =
                                executeContext.getPreviousChatContextParseInfo();
                        chatCtx.setParseInfo(previous != null ? previous : new SemanticParseInfo());
                        chatContextService.updateContext(chatCtx);
                        log.info("Rolled back ChatContext for chatId={} due to MISMATCH on queryId={}",
                                executeContext.getRequest().getChatId(), queryId);
                        PipelineTrace.attr("mismatchChatContextRolledBack", true);
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to roll back ChatContext for mismatched queryId={}", queryId, e);
            }
        }
    }

    protected ChatLanguageModel resolveChatLanguageModel(ChatApp chatApp) {
        return ModelProvider.getChatModel(chatApp.getChatModelConfig());
    }

    protected StreamingChatLanguageModel resolveStreamingChatLanguageModel(ChatApp chatApp) {
        return ModelProvider.getChatStreamingModel(chatApp.getChatModelConfig());
    }

    protected MemoryService resolveMemoryService() {
        return ContextUtils.getBean(MemoryService.class);
    }

    protected ChatContextService resolveChatContextService() {
        return ContextUtils.getBean(ChatContextService.class);
    }

    protected ChatQueryRepository resolveChatQueryRepository() {
        return ContextUtils.getBean(ChatQueryRepository.class);
    }

    protected ExecutionFeedbackCorrector resolveExecutionFeedbackCorrector() {
        try {
            return ContextUtils.getBean(ExecutionFeedbackCorrector.class);
        } catch (Exception e) {
            return null;
        }
    }

    protected void reapplyUnitCompletion(QueryResult queryResult, Agent agent) {
        try {
            ChatQueryServiceImpl chatQueryService = ContextUtils.getBean(ChatQueryServiceImpl.class);
            if (chatQueryService != null) {
                chatQueryService.completeQueryColumnUnits(queryResult, agent);
            }
        } catch (Exception e) {
            log.debug("Skip unit completion after P1 result correction: {}", e.getMessage());
        }
    }
}
