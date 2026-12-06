package com.tencent.supersonic.headless.server.utils;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.tencent.supersonic.common.pojo.Constants;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.TimeMode;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.Dimension;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.TimeDefaultConfig;
import com.tencent.supersonic.headless.api.pojo.enums.ChatWorkflowState;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.request.SemanticQueryReq;
import com.tencent.supersonic.headless.api.pojo.response.*;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.corrector.LLMPhysicalSqlCorrector;
import com.tencent.supersonic.headless.chat.corrector.SemanticCorrector;
import com.tencent.supersonic.headless.chat.mapper.SchemaMapper;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.parser.SemanticParser;
import com.tencent.supersonic.headless.chat.query.QueryManager;
import com.tencent.supersonic.headless.chat.query.SemanticQuery;
import com.tencent.supersonic.headless.server.facade.service.SemanticLayerService;
import com.tencent.supersonic.headless.server.service.SchemaService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.collections.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Service
@Slf4j
public class ChatWorkflowEngine {

    private static final int MAX_PARALLEL_CANDIDATES = 3;
    private static final AtomicInteger POOL_SEQ = new AtomicInteger(1);
    private static final Executor DEFAULT_CANDIDATE_EXECUTOR = new ThreadPoolExecutor(
            0, 6, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "s2-candidate-worker-" + POOL_SEQ.getAndIncrement());
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    private final List<SchemaMapper> schemaMappers;
    private final List<SemanticParser> semanticParsers;
    private final List<SemanticCorrector> semanticCorrectors;
    private final Executor candidateExecutor;

    public ChatWorkflowEngine() {
        this(CoreComponentFactory.getSchemaMappers(),
                CoreComponentFactory.getSemanticParsers(),
                CoreComponentFactory.getSemanticCorrectors(),
                DEFAULT_CANDIDATE_EXECUTOR);
    }

    ChatWorkflowEngine(List<SchemaMapper> schemaMappers,
            List<SemanticParser> semanticParsers,
            List<SemanticCorrector> semanticCorrectors,
            Executor candidateExecutor) {
        this.schemaMappers = schemaMappers;
        this.semanticParsers = semanticParsers;
        this.semanticCorrectors = semanticCorrectors;
        this.candidateExecutor = candidateExecutor == null ? DEFAULT_CANDIDATE_EXECUTOR : candidateExecutor;
    }

    public void start(ChatWorkflowState initialState, ChatQueryContext queryCtx) {
        if (queryCtx != null) {
            queryCtx.setLatestDataTimeProvider(dataSetId -> fillLatestDataTime(queryCtx, dataSetId));
        }
        ParseResp parseResult = queryCtx.getParseResp();
        queryCtx.setChatWorkflowState(initialState);
        while (queryCtx.getChatWorkflowState() != ChatWorkflowState.FINISHED) {
            switch (queryCtx.getChatWorkflowState()) {
                case MAPPING:
                    performMapping(queryCtx);
                    if (queryCtx.isNoMatchingDataSet()) {
                        parseResult.setNoMatchingDataSet(true);
                        parseResult.setState(ParseResp.ParseState.FAILED);
                        parseResult.setErrorMsg(
                                "未找到与问题相关的数据集，已超出本助手的数据查询范围。");
                        queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    } else if (queryCtx.getMapInfo().isEmpty()) {
                        parseResult.setState(ParseResp.ParseState.FAILED);
                        parseResult.setErrorMsg(
                                "No semantic entities can be mapped against user question.");
                        queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    } else {
                        queryCtx.setChatWorkflowState(ChatWorkflowState.PARSING);
                    }
                    break;
                case PARSING:
                    performParsing(queryCtx);
                    if (queryCtx.getCandidateQueries().isEmpty()) {
                        parseResult.setState(ParseResp.ParseState.FAILED);
                        parseResult.setErrorMsg("No semantic queries can be parsed out.");
                        queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    } else {
                        List<SemanticParseInfo> parseInfos = queryCtx.getCandidateQueries().stream()
                                .map(SemanticQuery::getParseInfo).collect(Collectors.toList());
                        if (CollectionUtils.isNotEmpty(queryCtx.getSimilarDataSets())) {
                            parseInfos.forEach(info -> info.setSimilarDataSets(queryCtx.getSimilarDataSets()));
                        }
                        parseResult.setSelectedParses(parseInfos);
                        if (queryCtx.needSQL()) {
                            queryCtx.setChatWorkflowState(ChatWorkflowState.S2SQL_CORRECTING);
                        } else {
                            parseResult.setState(ParseResp.ParseState.COMPLETED);
                            queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                        }
                    }
                    break;
                case S2SQL_CORRECTING:
                    performCorrecting(queryCtx);
                    queryCtx.setChatWorkflowState(ChatWorkflowState.TRANSLATING);
                    break;
                case TRANSLATING:
                    long start = System.currentTimeMillis();
                    performTranslating(queryCtx, parseResult);
                    parseResult.getParseTimeCost().setSqlTime(System.currentTimeMillis() - start);
                    queryCtx.setChatWorkflowState(ChatWorkflowState.PHYSICAL_SQL_CORRECTING);
                    break;
                case PHYSICAL_SQL_CORRECTING:
                    performPhysicalSqlCorrecting(queryCtx);
                    queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    break;
                default:
                    if (parseResult.getState().equals(ParseResp.ParseState.PENDING)) {
                        parseResult.setState(ParseResp.ParseState.COMPLETED);
                    }
                    queryCtx.setChatWorkflowState(ChatWorkflowState.FINISHED);
                    break;
            }
        }
        if (CollectionUtils.isNotEmpty(queryCtx.getSimilarDataSets())) {
            if (CollectionUtils.isNotEmpty(parseResult.getSelectedParses())) {
                parseResult.getSelectedParses().forEach(info -> {
                    if (CollectionUtils.isEmpty(info.getSimilarDataSets())) {
                        info.setSimilarDataSets(queryCtx.getSimilarDataSets());
                    }
                });
            }
            if (CollectionUtils.isNotEmpty(queryCtx.getCandidateQueries())) {
                queryCtx.getCandidateQueries().forEach(q -> {
                    if (q.getParseInfo() != null && CollectionUtils.isEmpty(q.getParseInfo().getSimilarDataSets())) {
                        q.getParseInfo().setSimilarDataSets(queryCtx.getSimilarDataSets());
                    }
                });
            }
        }
    }

    private void performMapping(ChatQueryContext queryCtx) {
        if (Objects.isNull(queryCtx.getMapInfo())
                || MapUtils.isEmpty(queryCtx.getMapInfo().getDataSetElementMatches())) {
            PipelineTrace.span("MAPPING", "SchemaMapping", "RULE", () -> {
                for (SchemaMapper mapper : schemaMappers) {
                    PipelineTrace.runSpi("MAPPING", mapper, () -> true, () -> mapper.map(queryCtx));
                }
                if (queryCtx.isNoMatchingDataSet()) {
                    PipelineTrace.status(TraceNode.TraceStatus.FAILED);
                    PipelineTrace.summary("未命中相关数据集");
                } else if (queryCtx.getMapInfo() != null) {
                    Set<Long> matchedIds = queryCtx.getMapInfo().getMatchedDataSetInfos();
                    PipelineTrace.attr("matchedDataSetIds", matchedIds);
                    PipelineTrace.summary("命中数据集: " + matchedIds);
                }
            });
        }
    }

    private void performParsing(ChatQueryContext queryCtx) {
        PipelineTrace.span("PARSING", "SemanticParsing", "RULE", () -> {
            fillLatestDataTime(queryCtx);
            for (SemanticParser parser : semanticParsers) {
                PipelineTrace.runSpi("PARSING", parser, () -> true, () -> {
                    int beforeCount = queryCtx.getCandidateQueries().size();
                    parser.parse(queryCtx);
                    int added = queryCtx.getCandidateQueries().size() - beforeCount;
                    if (added > 0) {
                        PipelineTrace.summary("新增候选解析 " + added + " 条");
                        SemanticParseInfo topAdded = queryCtx.getCandidateQueries()
                                .get(beforeCount).getParseInfo();
                        if (topAdded != null && topAdded.getSqlInfo() != null) {
                            PipelineTrace.sql("解析 S2SQL", topAdded.getSqlInfo().getParsedS2SQL());
                        }
                    }
                    log.debug("{} result:{}", parser.getClass().getSimpleName(),
                            JsonUtil.toString(queryCtx));
                });
            }
            PipelineTrace.attr("candidateCount", queryCtx.getCandidateQueries().size());
        });
    }

    private void performCorrecting(ChatQueryContext queryCtx) {
        PipelineTrace.span("CORRECTING", "S2SqlCorrecting", "RULE", () -> {
            fillLatestDataTime(queryCtx);
            List<SemanticQuery> candidateQueries = queryCtx.getCandidateQueries();
            if (CollectionUtils.isEmpty(candidateQueries)) {
                return;
            }
            String strategy = resolveCandidateStrategy();
            PipelineTrace.attr("candidateStrategy", strategy);
            if (ParserConfig.CANDIDATE_STRATEGY_ALL_PARALLEL.equalsIgnoreCase(strategy)
                    && candidateQueries.size() > 1) {
                int limit = Math.min(candidateQueries.size(), MAX_PARALLEL_CANDIDATES);
                List<CompletableFuture<Void>> futures = new ArrayList<>(limit);
                for (int idx = 0; idx < limit; idx++) {
                    final int rank = idx + 1;
                    final SemanticQuery candidate = candidateQueries.get(idx);
                    futures.add(CompletableFuture.runAsync(
                            PromptScopeContext.wrap(() -> {
                                try {
                                    correctSingleCandidate(queryCtx, candidate, rank);
                                } catch (Exception e) {
                                    log.warn("Parallel correcting failed for candidate#{}: {}",
                                            rank, e.getMessage(), e);
                                }
                            }),
                            candidateExecutor));
                }
                futures.forEach(CompletableFuture::join);
                PipelineTrace.summary("并行语义修正完成 (" + limit + " 条候选)");
                return;
            }
            // LAZY_FALLBACK: 仅优先修正自洽胜出的 Top-1，备选候选仅在翻译失败时按需补跑
            correctSingleCandidate(queryCtx, candidateQueries.get(0), 1);
            if (candidateQueries.size() > 1) {
                PipelineTrace.summary("Top-1 修正完成，其余 " + (candidateQueries.size() - 1) + " 条备选按需回退");
            }
        });
    }

    private void correctSingleCandidate(ChatQueryContext queryCtx, SemanticQuery semanticQuery, int rank) {
        if (semanticQuery == null) {
            return;
        }
        SemanticParseInfo parseInfo = semanticQuery.getParseInfo();
        PipelineTrace.span("CORRECTING", "Candidate#" + rank, "RULE", () -> {
            for (SemanticCorrector corrector : semanticCorrectors) {
                // 物理SQL修正仅在 TRANSLATING 之后执行，语义修正阶段禁止触发
                if (corrector instanceof LLMPhysicalSqlCorrector) {
                    continue;
                }
                PipelineTrace.runSpi("CORRECTING", corrector, () -> true, () -> {
                    String beforeSql = parseInfo != null && parseInfo.getSqlInfo() != null
                            ? StringUtils.defaultIfBlank(
                                    parseInfo.getSqlInfo().getCorrectedS2SQL(),
                                    parseInfo.getSqlInfo().getParsedS2SQL())
                            : null;
                    corrector.correct(queryCtx, parseInfo);
                    String afterSql = parseInfo != null && parseInfo.getSqlInfo() != null
                            ? parseInfo.getSqlInfo().getCorrectedS2SQL() : null;
                    PipelineTrace.sqlDiff(
                            corrector.getClass().getSimpleName() + " 修正对比",
                            beforeSql, afterSql);
                });
                if (!ChatWorkflowState.S2SQL_CORRECTING
                        .equals(queryCtx.getChatWorkflowState())
                        && !ChatWorkflowState.TRANSLATING
                                .equals(queryCtx.getChatWorkflowState())) {
                    break;
                }
            }
        });
    }

    private void performTranslating(ChatQueryContext queryCtx, ParseResp parseResult) {
        PipelineTrace.span("TRANSLATING", "SemanticTranslating", "SQL", () -> {
            List<SemanticQuery> candidateQueries = queryCtx.getCandidateQueries();
            if (CollectionUtils.isEmpty(candidateQueries)) {
                return;
            }
            String strategy = resolveCandidateStrategy();
            PipelineTrace.attr("candidateStrategy", strategy);
            if (ParserConfig.CANDIDATE_STRATEGY_ALL_PARALLEL.equalsIgnoreCase(strategy)
                    && candidateQueries.size() > 1) {
                performTranslatingAllParallel(queryCtx, parseResult, candidateQueries);
            } else {
                performTranslatingLazyFallback(queryCtx, parseResult, candidateQueries);
            }
        });
    }

    private void performTranslatingLazyFallback(ChatQueryContext queryCtx, ParseResp parseResult,
            List<SemanticQuery> candidateQueries) {
        List<String> errorMsg = new ArrayList<>();
        if (StringUtils.isNotBlank(parseResult.getErrorMsg())) {
            errorMsg.add(parseResult.getErrorMsg());
        }
        SemanticQuery winningQuery = null;
        for (int idx = 0; idx < candidateQueries.size(); idx++) {
            final int rank = idx + 1;
            final boolean isFallback = idx > 0;
            SemanticQuery candidate = candidateQueries.get(idx);
            SemanticParseInfo parseInfo = candidate == null ? null : candidate.getParseInfo();
            if (parseInfo == null) {
                continue;
            }
            String spanName = isFallback ? "FallbackCandidate#" + rank : "Candidate#" + rank;
            boolean ok = PipelineTrace.span("TRANSLATING", spanName, "SQL", () -> {
                if (isFallback) {
                    try {
                        correctSingleCandidate(queryCtx, candidate, rank);
                    } catch (Exception e) {
                        log.warn("Fallback correcting failed for candidate#{}: {}",
                                rank, e.getMessage(), e);
                    }
                }
                TranslationOutcome outcome = translateSingleParseInfo(queryCtx, parseInfo);
                if (outcome.ok) {
                    if (isFallback) {
                        PipelineTrace.attr("fallbackPromoted", true);
                        PipelineTrace.attr("originalRank", rank);
                        PipelineTrace.summary("候选#" + rank + " 翻译成功，晋升为 Top-1");
                    } else {
                        PipelineTrace.summary("Top-1 语义翻译成功");
                    }
                    return true;
                }
                if (StringUtils.isNotBlank(outcome.error)) {
                    errorMsg.add(outcome.error);
                }
                if (rank < candidateQueries.size()) {
                    PipelineTrace.status(TraceNode.TraceStatus.FALLBACK);
                    PipelineTrace.summary("候选#" + rank + " 翻译失败，回退至下一候选");
                } else {
                    PipelineTrace.status(TraceNode.TraceStatus.FAILED);
                    PipelineTrace.summary("候选#" + rank + " 翻译失败");
                }
                return false;
            });
            if (ok) {
                winningQuery = candidate;
                break;
            }
        }
        if (winningQuery != null) {
            winningQuery.getParseInfo().setId(1);
            queryCtx.setCandidateQueries(Lists.newArrayList(winningQuery));
            parseResult.setSelectedParses(Lists.newArrayList(winningQuery.getParseInfo()));
            parseResult.setState(ParseResp.ParseState.COMPLETED);
            parseResult.setErrorMsg(null);
            PipelineTrace.summary("语义翻译成功");
        } else {
            parseResult.setState(ParseResp.ParseState.FAILED);
            PipelineTrace.status(TraceNode.TraceStatus.FAILED);
            if (!errorMsg.isEmpty()) {
                parseResult.setErrorMsg(String.join("\n", errorMsg));
            }
        }
    }

    private void performTranslatingAllParallel(ChatQueryContext queryCtx, ParseResp parseResult,
            List<SemanticQuery> candidateQueries) {
        int limit = Math.min(candidateQueries.size(), MAX_PARALLEL_CANDIDATES);
        List<String> errorMsg = Collections.synchronizedList(new ArrayList<>());
        if (StringUtils.isNotBlank(parseResult.getErrorMsg())) {
            errorMsg.add(parseResult.getErrorMsg());
        }
        List<CompletableFuture<SemanticQuery>> futures = new ArrayList<>(limit);
        for (int idx = 0; idx < limit; idx++) {
            final int rank = idx + 1;
            final SemanticQuery candidate = candidateQueries.get(idx);
            futures.add(CompletableFuture.supplyAsync(PromptScopeContext.wrap(() -> {
                SemanticParseInfo parseInfo = candidate == null ? null : candidate.getParseInfo();
                if (parseInfo == null) {
                    return null;
                }
                return PipelineTrace.span("TRANSLATING", "Candidate#" + rank, "SQL", () -> {
                    TranslationOutcome outcome = translateSingleParseInfo(queryCtx, parseInfo);
                    if (outcome.ok) {
                        PipelineTrace.summary("候选#" + rank + " 翻译成功");
                        return candidate;
                    }
                    if (StringUtils.isNotBlank(outcome.error)) {
                        errorMsg.add(outcome.error);
                    }
                    PipelineTrace.status(TraceNode.TraceStatus.FAILED);
                    PipelineTrace.summary("候选#" + rank + " 翻译失败");
                    return null;
                });
            }), candidateExecutor));
        }
        List<SemanticQuery> succeededQueries = futures.stream()
                .map(CompletableFuture::join)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (!succeededQueries.isEmpty()) {
            List<SemanticParseInfo> succeededParses = new ArrayList<>(succeededQueries.size());
            for (int i = 0; i < succeededQueries.size(); i++) {
                SemanticParseInfo info = succeededQueries.get(i).getParseInfo();
                info.setId(i + 1);
                succeededParses.add(info);
            }
            queryCtx.setCandidateQueries(succeededQueries);
            parseResult.setSelectedParses(succeededParses);
            parseResult.setState(ParseResp.ParseState.COMPLETED);
            parseResult.setErrorMsg(null);
            PipelineTrace.summary("并行翻译完成：" + succeededQueries.size() + "/" + limit + " 条候选成功");
        } else {
            parseResult.setState(ParseResp.ParseState.FAILED);
            PipelineTrace.status(TraceNode.TraceStatus.FAILED);
            if (!errorMsg.isEmpty()) {
                parseResult.setErrorMsg(String.join("\n", errorMsg));
            }
        }
    }

    private TranslationOutcome translateSingleParseInfo(ChatQueryContext queryCtx,
            SemanticParseInfo parseInfo) {
        try {
            SemanticQuery semanticQuery = createSemanticQuery(parseInfo);
            if (Objects.isNull(semanticQuery)) {
                return new TranslationOutcome(false,
                        "Unsupported queryMode: " + parseInfo.getQueryMode());
            }
            semanticQuery.setParseInfo(parseInfo);
            SemanticQueryReq semanticQueryReq = semanticQuery.buildSemanticQueryReq();
            SemanticTranslateResp explain = translateSemanticQuery(
                    semanticQueryReq, queryCtx.getRequest().getUser());
            if (explain != null && explain.isOk()) {
                parseInfo.getSqlInfo().setTranslatedQuerySQL(explain.getQuerySQL());
                parseInfo.getSqlInfo().setQuerySQL(explain.getQuerySQL());
                log.info(
                        "SqlInfoProcessor results:\n"
                                + "Parsed S2SQL: {}\nCorrected S2SQL: {}\nQuery SQL: {}",
                        StringUtils.normalizeSpace(parseInfo.getSqlInfo().getParsedS2SQL()),
                        StringUtils.normalizeSpace(parseInfo.getSqlInfo().getCorrectedS2SQL()),
                        StringUtils.normalizeSpace(parseInfo.getSqlInfo().getQuerySQL()));
                return new TranslationOutcome(true, null);
            }
            return new TranslationOutcome(false,
                    explain == null ? "Translate returned null" : explain.getErrMsg());
        } catch (Exception e) {
            log.warn("get sql info failed: {}", e.getMessage(), e);
            String activeS2Sql = StringUtils.defaultIfBlank(
                    parseInfo.getSqlInfo().getCorrectedS2SQL(),
                    parseInfo.getSqlInfo().getParsedS2SQL());
            return new TranslationOutcome(false,
                    String.format("S2SQL:%s %s", activeS2Sql, e.getMessage()));
        }
    }

    private void performPhysicalSqlCorrecting(ChatQueryContext queryCtx) {
        List<SemanticQuery> candidateQueries = queryCtx.getCandidateQueries();
        if (CollectionUtils.isEmpty(candidateQueries)) {
            return;
        }
        if (queryCtx.getParseResp() != null
                && queryCtx.getParseResp().getState() != ParseResp.ParseState.COMPLETED) {
            return;
        }
        String strategy = resolveCandidateStrategy();
        if (ParserConfig.CANDIDATE_STRATEGY_ALL_PARALLEL.equalsIgnoreCase(strategy)
                && candidateQueries.size() > 1) {
            int limit = Math.min(candidateQueries.size(), MAX_PARALLEL_CANDIDATES);
            List<CompletableFuture<Void>> futures = new ArrayList<>(limit);
            for (int idx = 0; idx < limit; idx++) {
                final int rank = idx + 1;
                final SemanticQuery candidate = candidateQueries.get(idx);
                futures.add(CompletableFuture.runAsync(
                        PromptScopeContext.wrap(() -> {
                            try {
                                correctPhysicalSqlForCandidate(queryCtx, candidate, rank);
                            } catch (Exception e) {
                                log.warn("Parallel physical SQL correcting failed for candidate#{}: {}",
                                        rank, e.getMessage(), e);
                            }
                        }),
                        candidateExecutor));
            }
            futures.forEach(CompletableFuture::join);
            return;
        }
        // 仅对胜出的 Top-1 候选执行物理 SQL 修正
        correctPhysicalSqlForCandidate(queryCtx, candidateQueries.get(0), 1);
    }

    private void correctPhysicalSqlForCandidate(ChatQueryContext queryCtx,
            SemanticQuery candidateQuery, int rank) {
        if (candidateQuery == null) {
            return;
        }
        for (SemanticCorrector corrector : semanticCorrectors) {
            if (corrector instanceof LLMPhysicalSqlCorrector) {
                PipelineTrace.runSpi("CORRECTING", corrector, () -> true, () -> {
                    PipelineTrace.attr("candidateRank", rank);
                    SemanticParseInfo parseInfo = candidateQuery.getParseInfo();
                    if (parseInfo == null || parseInfo.getSqlInfo() == null
                            || StringUtils.isBlank(parseInfo.getSqlInfo().getQuerySQL())) {
                        PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
                        PipelineTrace.summary("无待修正物理 SQL");
                        return;
                    }
                    String beforeSql = parseInfo.getSqlInfo().getQuerySQL();
                    if (beforeSql.contains("s2_fact_1")) {
                        PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
                        PipelineTrace.summary("多事实表分治预聚合 SQL 已下推过滤，跳过物理 SQL 改写");
                        return;
                    }
                    if (StringUtils.isBlank(parseInfo.getSqlInfo().getTranslatedQuerySQL())) {
                        parseInfo.getSqlInfo().setTranslatedQuerySQL(beforeSql);
                    }
                    // 清空旧值，避免模型返回 POSITIVE 时被历史脏数据覆写
                    parseInfo.getSqlInfo().setCorrectedQuerySQL(null);
                    corrector.correct(queryCtx, parseInfo);
                    if (StringUtils.isNotBlank(parseInfo.getSqlInfo().getCorrectedQuerySQL())) {
                        String afterSql = parseInfo.getSqlInfo().getCorrectedQuerySQL();
                        parseInfo.getSqlInfo().setQuerySQL(afterSql);
                        PipelineTrace.sqlDiff("物理 SQL 修正对比", beforeSql, afterSql);
                        PipelineTrace.summary("物理 SQL 已优化");
                        log.info("Physical SQL corrected and updated querySQL: {}", afterSql);
                    }
                });
                break;
            }
        }
    }

    protected String resolveCandidateStrategy() {
        try {
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            if (parserConfig != null) {
                String value = parserConfig.getParameterValue(ParserConfig.PARSER_CANDIDATE_STRATEGY);
                if (StringUtils.isNotBlank(value)) {
                    return value.trim();
                }
            }
        } catch (Exception e) {
            log.debug("ParserConfig unavailable when resolving {}, fallback to {}",
                    ParserConfig.PARSER_CANDIDATE_STRATEGY.getName(),
                    ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK);
        }
        return ParserConfig.CANDIDATE_STRATEGY_LAZY_FALLBACK;
    }

    protected SemanticQuery createSemanticQuery(SemanticParseInfo parseInfo) {
        return QueryManager.createQuery(parseInfo.getQueryMode());
    }

    protected SemanticTranslateResp translateSemanticQuery(SemanticQueryReq req, User user)
            throws Exception {
        SemanticLayerService queryService = ContextUtils.getBean(SemanticLayerService.class);
        return queryService.translate(req, user);
    }

    private record TranslationOutcome(boolean ok, String error) {
    }



    public void fillLatestDataTime(ChatQueryContext queryCtx) {
        if (queryCtx == null) {
            return;
        }
        Set<Long> hitDataSetIds = getHitDataSetIds(queryCtx);
        fillLatestDataTime(queryCtx, hitDataSetIds);
    }

    public void fillLatestDataTime(ChatQueryContext queryCtx, Set<Long> dataSetIds) {
        if (queryCtx == null || CollectionUtils.isEmpty(dataSetIds)) {
            return;
        }
        for (Long dataSetId : dataSetIds) {
            fillLatestDataTime(queryCtx, dataSetId);
        }
    }

    public String fillLatestDataTime(ChatQueryContext queryCtx, Long dataSetId) {
        if (queryCtx == null || dataSetId == null) {
            return null;
        }
        String cached = queryCtx.getDataSetIdToLatestDataTime() != null
                ? queryCtx.getDataSetIdToLatestDataTime().get(dataSetId) : null;
        if (StringUtils.isNotBlank(cached)) {
            return cached;
        }
        try {
            if (queryCtx.getSemanticSchema() == null) {
                return null;
            }
            Map<Long, DataSetSchema> schemaMap =
                    queryCtx.getSemanticSchema().getDataSetSchemaMap();
            if (MapUtils.isEmpty(schemaMap)) {
                return null;
            }
            DataSetSchema dataSetSchema = schemaMap.get(dataSetId);
            if (Objects.isNull(dataSetSchema) || Objects.isNull(dataSetSchema.getPartitionDimension())) {
                return null;
            }
            TimeDefaultConfig detailConfig = dataSetSchema.getDetailTypeTimeDefaultConfig();
            TimeDefaultConfig metricConfig = dataSetSchema.getMetricTypeTimeDefaultConfig();
            if (!isNewRecent(detailConfig) && !isNewRecent(metricConfig)) {
                return null;
            }
            String partitionBizName = dataSetSchema.getPartitionDimension().getBizName();
            Long modelId = dataSetSchema.getPartitionDimension().getModel();
            if (modelId == null && !CollectionUtils.isEmpty(dataSetSchema.getDimensions())) {
                modelId = dataSetSchema.getDimensions().stream()
                        .map(SchemaElement::getModel)
                        .filter(Objects::nonNull)
                        .findFirst().orElse(null);
            }
            if (modelId == null) {
                return null;
            }
            String dataSetName = dataSetSchema.getDataSet() != null ? dataSetSchema.getDataSet().getName() : null;
            SemanticLayerService queryService = ContextUtils.getBean(SemanticLayerService.class);
            String latestDataTime = queryLatestDataTime(queryService, dataSetId, dataSetName, modelId, partitionBizName);
            log.info("fillLatestDataTime: dataSetId:{}, dataSetName:{}, partitionBizName:{}, latestDataTime:{}",
                    dataSetId, dataSetName, partitionBizName, latestDataTime);
            if (StringUtils.isNotBlank(latestDataTime)) {
                queryCtx.setLatestDataTime(dataSetId, latestDataTime);
                PipelineTrace.attr("latestDataTime#" + dataSetId, latestDataTime);
                return latestDataTime;
            }
        } catch (Exception e) {
            log.info("fill latest data time failed for dataSetId {}: {}", dataSetId, e.getMessage(), e);
        }
        return null;
    }

    public Set<Long> getHitDataSetIds(ChatQueryContext queryCtx) {
        Set<Long> hitDataSetIds = new HashSet<>();
        // 1. 纠错阶段：优先取解析后的候选查询对应的数据集
        if (CollectionUtils.isNotEmpty(queryCtx.getCandidateQueries())) {
            for (SemanticQuery query : queryCtx.getCandidateQueries()) {
                if (query.getParseInfo() != null && query.getParseInfo().getDataSetId() != null) {
                    hitDataSetIds.add(query.getParseInfo().getDataSetId());
                }
            }
            if (CollectionUtils.isNotEmpty(hitDataSetIds)) {
                return hitDataSetIds;
            }
        }
        // 2. Agent 模式下已筛选出的明确数据集
        if (CollectionUtils.isNotEmpty(queryCtx.getAgentSelectedDataSetIds())) {
            hitDataSetIds.addAll(queryCtx.getAgentSelectedDataSetIds());
            return hitDataSetIds;
        }
        // 3. SchemaMapping 阶段命中的数据集
        if (queryCtx.getMapInfo() != null
                && CollectionUtils.isNotEmpty(queryCtx.getMapInfo().getMatchedDataSetInfos())) {
            hitDataSetIds.addAll(queryCtx.getMapInfo().getMatchedDataSetInfos());
            return hitDataSetIds;
        }
        // 4. 请求中显式指定的数据集（单数据集问答模式）
        if (queryCtx.getRequest() != null
                && CollectionUtils.isNotEmpty(queryCtx.getRequest().getDataSetIds())) {
            hitDataSetIds.addAll(queryCtx.getRequest().getDataSetIds());
            return hitDataSetIds;
        }
        // 5. 若 Schema 仅包含单个数据集（直接针对特定数据集执行查询场景），直接使用
        if (queryCtx.getSemanticSchema() != null
                && queryCtx.getSemanticSchema().getDataSetSchemaMap() != null
                && queryCtx.getSemanticSchema().getDataSetSchemaMap().size() == 1) {
            hitDataSetIds.addAll(queryCtx.getSemanticSchema().getDataSetSchemaMap().keySet());
            return hitDataSetIds;
        }
        return hitDataSetIds;
    }

    private boolean isNewRecent(TimeDefaultConfig timeConfig) {
        return Objects.nonNull(timeConfig)
                && TimeMode.NEWRECENT.equals(timeConfig.getTimeMode())
                && Objects.nonNull(timeConfig.getUnit()) && timeConfig.getUnit() >= 0;
    }

    private String queryLatestDataTime(SemanticLayerService queryService, Long dataSetId,
                                       String dataSetName, Long modelId,
                                       String partitionBizName) {
        try {
            String tableName = dataSetName;
            if (StringUtils.isBlank(tableName)) {
                SchemaService schemaService = ContextUtils.getBean(SchemaService.class);
                List<ModelResp> modelResps =
                        schemaService.getModelList(Collections.singletonList(modelId));
                if (CollectionUtils.isNotEmpty(modelResps)) {
                    tableName = modelResps.get(0).getName();
                }
            }
            if (StringUtils.isBlank(tableName)) {
                return null;
            }

            // 用反引号包裹表名，防止表名含中划线、空格等特殊字符导致 JSqlParser 解析报错
            String escapedTable = String.format("`%s`", tableName.replace("`", ""));
            String sql = String.format("select max(%s) as latest_time from %s", partitionBizName,
                    escapedTable);
            QuerySqlReq querySqlReq = new QuerySqlReq();
            querySqlReq.setSql(sql);
            querySqlReq.getSqlInfo().setCorrectedS2SQL(sql);
            querySqlReq.setDataSetId(dataSetId);
            querySqlReq.setDataSetName(dataSetName);
            if (modelId != null) {
                querySqlReq.setModelIds(Collections.singleton(modelId));
            }
            querySqlReq.setNeedAuth(false);
            SemanticQueryResp response =
                    queryService.queryByReq(querySqlReq, User.getDefaultUser());
            if (Objects.nonNull(response)
                    && CollectionUtils.isNotEmpty(response.getResultList())) {
                for (Map<String, Object> line : response.getResultList()) {
                    if (Objects.isNull(line) || line.isEmpty()) {
                        continue;
                    }
                    Object value = line.values().iterator().next();
                    if (Objects.nonNull(value)) {
                        String dateStr = value.toString().trim();
                        if (dateStr.contains(" ")) {
                            dateStr = dateStr.split(" ")[0];
                        } else if (dateStr.contains("T")) {
                            dateStr = dateStr.split("T")[0];
                        }
                        return dateStr;
                    }
                }
            }
        } catch (Exception e) {
            log.info("query latest data time error, modelId:{}, partition:{}", modelId,
                    partitionBizName, e);
        }
        return null;
    }


}
