package com.tencent.supersonic.headless.chat.mapper;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SemanticSchema;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import com.tencent.supersonic.headless.chat.knowledge.MetaEmbeddingService;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.langchain4j.store.embedding.Retrieval;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 基于 LLM Agent 的数据集路由映射器。
 *
 * <p>
 * 一句话概括：先用 LLM 按查询给候选数据集打分，再在候选间用指标/维度信息精选出最佳数据集。
 *
 * <p>
 * 调用方式：作为 SchemaMapper SPI 实现，由 S2ChatLayerService 在模式映射阶段经
 * ComponentFactory.getSchemaMappers() 统一调度；仅当
 * {@link ChatQueryContext#isAgentEnabled()} 为 true 时执行，否则被跳过。
 *
 * <p>
 * 处理流程：① LLM 初筛候选数据集并评分（仅非 preserveDataSetCandidates 流失败时回退到首个可用数据集，
 * preserve 流——拆解/意图分析——诚实返回空结果避免伪造候选）→ ② 对每个候选做指标、 维度、维度值的显式匹配 →
 * ③ 多候选时调用 LLM refine 选出最佳数据集并裁剪 mapInfo → ④ 开启 preserveDataSetCandidates 时保留全部候选快照
 * 供查询分解使用 → ⑤ 收集与命中数据集得分相差 10% 以内的相似数据集。
 *
 * <p>
 * 输出：将数据集及元素匹配写入 {@link ChatQueryContext} 的 SchemaMapInfo，同时设置
 * similarDataSets、dataSetCandidates、agentSelectedDataSetIds，供下游语义解析器使用。
 */
@Slf4j
public class AgentDataSetMapper extends BaseMapper {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    /** 代码级兜底候选分数：仅用于单数据集召回异常直通或紧急回滚开关开启时避免单数据集解析中断。 */
    private static final double FALLBACK_CANDIDATE_SCORE = 50.0;
    /** 无明确匹配依据的分数上限（与评分规则 0~19 档及意图覆盖判定阈值对齐）。 */
    static final double NO_MATCH_SCORE_THRESHOLD = 20.0;

    public static final String PROMPT_DATASET_MATCH = "DATASET_MATCH";
    public static final String PROMPT_DECOMPOSE_DATASET_MATCH = "DECOMPOSE_DATASET_MATCH";
    public static final String PROMPT_METRIC_DIMENSION_MATCH = "METRIC_DIMENSION_MATCH";
    public static final String PROMPT_REFINE_DATASET = "REFINE_DATASET";

    @Override
    public boolean accept(ChatQueryContext chatQueryContext) {
        return chatQueryContext.isAgentEnabled();
    }

    @Override
    public void doMap(ChatQueryContext chatQueryContext) {
        chatQueryContext.setNoMatchingDataSet(false);
        chatQueryContext.setDataSetRecallFailed(false);
        String queryText = chatQueryContext.getRequest().getQueryText();
        if (StringUtils.isBlank(queryText)) {
            return;
        }

        SemanticSchema semanticSchema = chatQueryContext.getSemanticSchema();
        if (semanticSchema == null) {
            return;
        }

        // Step 1: Use LLM to match datasets
        List<DataSetCandidate> candidates = matchDataSets(queryText, semanticSchema, chatQueryContext);
        if (CollectionUtils.isEmpty(candidates)) {
            if (chatQueryContext.isNoMatchingDataSet()) {
                // 确认真实无匹配时清除前置 EmbeddingMapper 的低质残留，并阻断后续非 Agent Mapper 污染
                if (chatQueryContext.getMapInfo() != null
                        && chatQueryContext.getMapInfo().getDataSetElementMatches() != null) {
                    chatQueryContext.getMapInfo().getDataSetElementMatches().clear();
                }
                chatQueryContext.setAgentSelectedDataSetIds(null);
                chatQueryContext.setDataSetCandidates(Collections.emptyList());
            }
            log.warn("No datasets matched by Agent for query: {}, noMatchingDataSet={}, recallFailed={}",
                    queryText, chatQueryContext.isNoMatchingDataSet(),
                    chatQueryContext.isDataSetRecallFailed());
            return;
        }
        log.info("Agent matched datasets: {}", candidates);

        // Step 2: Process each candidate dataset
        for (DataSetCandidate candidate : candidates) {
            Long dataSetId = candidate.getDataSetId();
            double datasetSimilarity = candidate.getScore() / 100.0;

            // Add the dataset itself as a matched element
            SchemaElement dataSetElement = semanticSchema.getDataSet(dataSetId);
            if (dataSetElement != null) {
                addToSchemaMap(chatQueryContext.getMapInfo(), dataSetId,
                        SchemaElementMatch.builder()
                                .element(dataSetElement)
                                .word(dataSetElement.getName())
                                .detectWord(dataSetElement.getName())
                                .similarity(datasetSimilarity)
                                .llmMatched(true)
                                .build());
            }

            // Step 3: Match metrics and dimensions within this dataset
            DataSetSchema dataSetSchema = semanticSchema.getDataSetSchema(dataSetId);
            if (dataSetSchema == null) {
                continue;
            }
            matchExplicitMetricsAndDimensions(queryText, dataSetSchema, dataSetId,
                    chatQueryContext.getMapInfo());
        }

        if (chatQueryContext.getRequest().isPreserveDataSetCandidates()) {
            List<DataSetCandidateInfo> candidateSnapshots = candidates.stream()
                    .filter(Objects::nonNull)
                    .filter(candidate -> candidate.getDataSetId() != null)
                    .map(candidate -> {
                        DataSetSchema dataSetSchema =
                                semanticSchema.getDataSetSchema(candidate.getDataSetId());
                        if (dataSetSchema == null || dataSetSchema.getDataSet() == null) {
                            return null;
                        }
                        DataSetCandidateInfo snapshot = new DataSetCandidateInfo();
                        snapshot.setDataSetId(candidate.getDataSetId());
                        snapshot.setDataSetName(candidate.getDataSetName());
                        snapshot.setScore(candidate.getScore());
                        snapshot.setFallback(candidate.isFallback());
                        snapshot.setDataSetSchema(dataSetSchema);
                        List<SchemaElementMatch> matches = chatQueryContext.getMapInfo()
                                .getMatchedElements(candidate.getDataSetId());
                        snapshot.setElementMatches(matches == null
                                ? new ArrayList<>() : new ArrayList<>(matches));
                        return snapshot;
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
            chatQueryContext.setDataSetCandidates(candidateSnapshots);
        }

        // Step 4: Keep only the best dataset for normal parsing.
        // When decomposition is enabled, preserve every candidate for the decomposition parser.
        Long hitDataSetId;
        if (chatQueryContext.getRequest().isPreserveDataSetCandidates()) {
            hitDataSetId = candidates.get(0).getDataSetId();
            Set<Long> candidateIds = candidates.stream()
                    .map(DataSetCandidate::getDataSetId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            pruneMapInfoToDataSetIds(chatQueryContext.getMapInfo(), candidateIds);
            chatQueryContext.setAgentSelectedDataSetIds(candidateIds);
            log.info("Agent preserved all {} datasets for QUERY_DECOMPOSE", candidateIds.size());
        } else if (candidates.size() > 1) {
            Long bestDataSetId = refineBestDataset(candidates, queryText, semanticSchema,
                    chatQueryContext);
           // log.warn("LLM semanticSchema: {}",JSONObject.toJSONString(semanticSchema));

            if (bestDataSetId == null) {
                bestDataSetId = candidates.get(0).getDataSetId();
                log.warn("LLM refine failed, fallback to top1: {}", bestDataSetId);
            }
            hitDataSetId = bestDataSetId;

            // Boost the best dataset
            boostBestDataset(bestDataSetId, chatQueryContext.getMapInfo());

            // Remove other datasets from mapInfo
            pruneMapInfoToDataSetIds(chatQueryContext.getMapInfo(),
                    Collections.singleton(bestDataSetId));
            // ★ 关键：写入 ChatQueryContext，让下游 HeuristicDataSetResolver 直接使用
            chatQueryContext.setAgentSelectedDataSetIds(Collections.singleton(bestDataSetId));

            log.info("Agent kept only dataset in mapInfo: {}", bestDataSetId);
        } else {
            // ★ 候选只有 1 个时，也要记录并清理前置 Mapper 的无关数据集残留
            hitDataSetId = candidates.get(0).getDataSetId();
            pruneMapInfoToDataSetIds(chatQueryContext.getMapInfo(),
                    Collections.singleton(hitDataSetId));
            chatQueryContext.setAgentSelectedDataSetIds(
                    Collections.singleton(hitDataSetId));
            log.info("Agent selected single dataset (no refine needed): {}", hitDataSetId);
        }

        // Step 5: 获取命中数据集以及与命中数据集分数相差10%以内的数据集（仅保留指标、维度、维度值及数据集基础信息）
        if (CollectionUtils.isNotEmpty(candidates)) {
            final Long targetHitId = hitDataSetId;
            DataSetCandidate hitCandidate = candidates.stream()
                    .filter(c -> Objects.equals(c.getDataSetId(), targetHitId))
                    .findFirst()
                    .orElse(null);
            final double hitScore = hitCandidate != null ? hitCandidate.getScore() : 0.0;

            Set<Long> seenIds = new HashSet<>();
            List<DataSetSchema> similarDataSets = candidates.stream()
                    .filter(c -> {
                        if (c == null || c.getDataSetId() == null) {
                            return false;
                        }
                        if (Objects.equals(c.getDataSetId(), targetHitId)) {
                            return true;
                        }
                        if (hitScore > 0) {
                            double diffRatio = Math.abs(c.getScore() - hitScore) / hitScore;
                            return diffRatio <= 0.10 + 1e-6;
                        } else {
                            return Math.abs(c.getScore() - hitScore) <= 1e-6;
                        }
                    })
                    .filter(c -> seenIds.add(c.getDataSetId()))
                    .sorted((a, b) -> {
                        if (Objects.equals(a.getDataSetId(), targetHitId)) {
                            return -1;
                        }
                        if (Objects.equals(b.getDataSetId(), targetHitId)) {
                            return 1;
                        }
                        return Double.compare(b.getScore(), a.getScore());
                    })
                    .map(c -> {
                        DataSetSchema originSchema = semanticSchema.getDataSetSchema(c.getDataSetId());
                        DataSetSchema filteredSchema = new DataSetSchema();
                        if (originSchema != null) {
                            filteredSchema.setDataSet(originSchema.getDataSet());
                            filteredSchema.setMetrics(originSchema.getMetrics());
                            filteredSchema.setDimensions(originSchema.getDimensions());
                            filteredSchema.setDimensionValues(originSchema.getDimensionValues());
                        } else {
                            SchemaElement ds = semanticSchema.getDataSet(c.getDataSetId());
                            if (ds == null) {
                                ds = SchemaElement.builder()
                                        .dataSetId(c.getDataSetId())
                                        .name(c.getDataSetName())
                                        .build();
                                ds.setId(c.getDataSetId());
                            }
                            filteredSchema.setDataSet(ds);
                        }
                        filteredSchema.setTags(null);
                        filteredSchema.setTerms(null);
                        filteredSchema.setQueryConfig(null);
                        filteredSchema.setDatabaseType(null);
                        filteredSchema.setDatabaseVersion(null);
                        return filteredSchema;
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());

            // 若候选列表中未包含命中的数据集，则兜底将其加到首位
            boolean containsHit = similarDataSets.stream()
                    .anyMatch(s -> s.getDataSet() != null && Objects.equals(s.getDataSet().getDataSetId(), targetHitId));
            if (!containsHit && targetHitId != null) {
                DataSetSchema hitSchema = semanticSchema.getDataSetSchema(targetHitId);
                DataSetSchema filteredHitSchema = new DataSetSchema();
                if (hitSchema != null) {
                    filteredHitSchema.setDataSet(hitSchema.getDataSet());
                    filteredHitSchema.setMetrics(hitSchema.getMetrics());
                    filteredHitSchema.setDimensions(hitSchema.getDimensions());
                    filteredHitSchema.setDimensionValues(hitSchema.getDimensionValues());
                } else {
                    SchemaElement ds = semanticSchema.getDataSet(targetHitId);
                    filteredHitSchema.setDataSet(ds);
                }
                similarDataSets.add(0, filteredHitSchema);
            }

            chatQueryContext.setSimilarDataSets(similarDataSets);
            log.info("AgentDataSetMapper hit dataset and similar datasets (within 10% diff): {}",
                    similarDataSets.stream()
                            .map(s -> s.getDataSet() != null ? s.getDataSet().getName() : "")
                            .collect(Collectors.toList()));
        }

        log.info("Agent mapper completed, matched dataSets: {}",
                chatQueryContext.getMapInfo().getMatchedDataSetInfos());
    }

    // ==================== Step 1: Match datasets ====================

    private List<DataSetCandidate> matchDataSets(String queryText, SemanticSchema semanticSchema,
            ChatQueryContext context) {
        List<SchemaElement> allDataSets = null;
        try {
            allDataSets = semanticSchema.getDataSets();
            if (CollectionUtils.isEmpty(allDataSets)) {
                log.warn("No available datasets found in semanticSchema for query: {}", queryText);
                context.setNoMatchingDataSet(true);
                context.setDataSetRecallFailed(false);
                return Collections.emptyList();
            }

            if (canShortCircuitChildSingleDataSet(context, allDataSets)) {
                SchemaElement targetDs = allDataSets.get(0);
                DataSetCandidate direct = new DataSetCandidate();
                direct.setDataSetId(targetDs.getDataSetId());
                direct.setDataSetName(targetDs.getName());
                direct.setScore(100.0);
                direct.setReason("Pre-assigned by decomposition planner");
                log.info("AgentDataSetMapper short-circuited LLM routing for decomposition child "
                        + "single dataset: {}", targetDs.getDataSetId());
                return Collections.singletonList(direct);
            }

            StringBuilder datasetInfo = buildDatasetInfo(allDataSets, semanticSchema);
            Map<String, Object> variable = new HashMap<>();
            variable.put("datasets", datasetInfo.toString());
            variable.put("query", queryText);

            String promptId = context.getRequest().isPreserveDataSetCandidates()
                    ? PROMPT_DECOMPOSE_DATASET_MATCH : PROMPT_DATASET_MATCH;
            String response = callManagedPrompt(promptId, variable, context);
            List<DataSetCandidate> candidates = new ArrayList<>();

            // 区分"真实无匹配"与"召回失败"：
            //  - LLM 明确返回 [] → 真实无匹配（recallFailed=false），覆盖判定应判为 UNSUPPORTED；
            //  - LLM 空响应 / 输出非法 / 候选 ID 全部无法解析 → 召回失败（recallFailed=true），
            //    覆盖判定应判为 UNCERTAIN（召回失败 ≠ 数据不存在）。
            boolean recallFailed = false;
            if (StringUtils.isBlank(response)) {
                log.warn("Dataset matching returned empty LLM response for query: {}", queryText);
                recallFailed = true;
            } else {
                String cleanJson = extractJsonArrayString(response);
                JSONArray jsonArray = null;
                try {
                    jsonArray = JSON.parseArray(cleanJson);
                } catch (Exception parseArrEx) {
                    try {
                        JSONObject obj = JSON.parseObject(cleanJson);
                        for (String key : obj.keySet()) {
                            if (obj.get(key) instanceof JSONArray) {
                                jsonArray = obj.getJSONArray(key);
                                break;
                            }
                        }
                        if (jsonArray == null && (obj.containsKey("dataSetId")
                                || obj.containsKey("datasetId") || obj.containsKey("id")
                                || obj.containsKey("dataSetName") || obj.containsKey("name"))) {
                            log.warn("Dataset matching returned an object instead of an array");
                            jsonArray = new JSONArray();
                            jsonArray.add(obj);
                        }
                    } catch (Exception parseObjEx) {
                        log.warn("Failed to parse LLM response as JSON array or object: {}",
                                response);
                    }
                }
                if (jsonArray == null) {
                    // LLM 输出既不是数组也不是可识别的对象 → 召回失败。
                    recallFailed = true;
                } else {
                    // 记录数组初始是否为空：真实 []（初始即空）与"有项但全部无法解析"要区分开。
                    boolean arrayInitiallyEmpty = jsonArray.isEmpty();
                    for (int i = 0; i < jsonArray.size(); i++) {
                        try {
                            JSONObject obj = jsonArray.getJSONObject(i);
                            if (obj == null) {
                                continue;
                            }
                            Long dataSetId = resolveDataSetId(obj, allDataSets);
                            if (dataSetId == null) {
                                log.warn("Could not resolve dataSetId from LLM candidate: {}", obj);
                                continue;
                            }
                            SchemaElement matchedDs = semanticSchema.getDataSet(dataSetId);
                            if (matchedDs == null) {
                                log.warn("Ignoring dataset candidate outside available datasets: {}",
                                        dataSetId);
                                continue;
                            }
                            DataSetCandidate candidate = new DataSetCandidate();
                            candidate.setDataSetId(dataSetId);
                            String dataSetName = obj.getString("dataSetName");
                            if (StringUtils.isBlank(dataSetName)) {
                                dataSetName = matchedDs.getName();
                            }
                            candidate.setDataSetName(dataSetName);
                            candidate.setScore(obj.getDoubleValue("score"));
                            candidate.setReason(obj.getString("reason"));
                            candidates.add(candidate);
                        } catch (Exception itemEx) {
                            log.warn("Error parsing dataset candidate item", itemEx);
                        }
                    }
                    // 真实 []（初始即空）→ 真实无匹配，recallFailed 保持 false；
                    // 数组非空但全部候选无法解析 → 召回失败。
                    if (!arrayInitiallyEmpty && CollectionUtils.isEmpty(candidates)) {
                        log.warn("All LLM dataset candidates were unresolvable for query: {}",
                                queryText);
                        recallFailed = true;
                    }
                }
            }
            context.setDataSetRecallFailed(recallFailed);

            // 剔除"无明确相关依据"的低分凑数候选（score <= 20），避免混合问题中无关数据集混入下游
            // QUERY_DECOMPOSE 捏造子问题；若原本即为空或剔除后为空（且 !recallFailed），
            // 则判定为真实无匹配（noMatchingDataSet=true），严禁伪造代码级 top-1 候选。
            if (!recallFailed) {
                int beforeFilter = candidates.size();
                List<DataSetCandidate> dropped = candidates.stream()
                        .filter(candidate -> candidate.getScore() <= NO_MATCH_SCORE_THRESHOLD)
                        .collect(Collectors.toList());
                if (!dropped.isEmpty()) {
                    candidates.removeIf(
                            candidate -> candidate.getScore() <= NO_MATCH_SCORE_THRESHOLD);
                    log.info("Filtered {} low-score dataset candidate(s) (score <= {}) for query '{}': {}",
                            dropped.size(), NO_MATCH_SCORE_THRESHOLD, queryText,
                            dropped.stream().map(c -> c.getDataSetId() + "(" + c.getScore() + ")")
                                    .collect(Collectors.toList()));
                }
                if (candidates.isEmpty()) {
                    log.info("LLM confirmed no matching dataset for query: '{}' "
                                    + "(empty={}, allLowScore={}); returning empty without fallback",
                            queryText, beforeFilter == 0, beforeFilter > 0);
                    context.setNoMatchingDataSet(true);
                    context.setDataSetRecallFailed(false);
                    return Collections.emptyList();
                }
            }

            // 召回失败（recallFailed=true）：
            // - preserve 流诚实返回空结果供覆盖判定判 UNCERTAIN；
            // - 多数据集默认关闭代码级 top-1 伪造，留空交由 EmbeddingMapper / KeywordMapper + HeuristicDataSetResolver 自然回退；
            // - 单数据集（不存在错选风险）或开启紧急回滚开关 s2.mapper.agent.top1-fallback.enable=true 时允许回退首个数据集。
            if (CollectionUtils.isEmpty(candidates)) {
                if (context.getRequest().isPreserveDataSetCandidates()) {
                    log.warn("Dataset recall failed for query: '{}' (preserve mode), "
                            + "returning empty candidates, no code-level fallback", queryText);
                    return candidates;
                }
                if (allDataSets.size() == 1 || isTop1FallbackEnabled()) {
                    log.warn("Dataset recall failed for query: '{}', applying fallback to dataset "
                                    + "(singleDataSet={}, rollbackEnabled={})",
                            queryText, allDataSets.size() == 1, isTop1FallbackEnabled());
                    candidates.add(buildFallbackCandidate(allDataSets.get(0),
                            "Code-level fallback to default available dataset"));
                } else {
                    log.warn("Dataset recall failed for query: '{}' across {} datasets; "
                                    + "skipping top-1 fallback so heuristic mappers can handle it",
                            queryText, allDataSets.size());
                    return candidates;
                }
            }

            candidates.sort((a, b) -> Double.compare(b.getScore(), a.getScore()));
            return candidates;

        } catch (Exception e) {
            log.error("Error matching datasets with Agent", e);
            context.setDataSetRecallFailed(true);
            context.setNoMatchingDataSet(false);
            if (CollectionUtils.isNotEmpty(allDataSets)
                    && !context.getRequest().isPreserveDataSetCandidates()
                    && (allDataSets.size() == 1 || isTop1FallbackEnabled())) {
                log.warn("Applying fallback to dataset after exception (singleDataSet={})",
                        allDataSets.size() == 1);
                return Collections.singletonList(buildFallbackCandidate(allDataSets.get(0),
                        "Exception fallback to default available dataset"));
            }
            return Collections.emptyList();
        }
    }

    private boolean canShortCircuitChildSingleDataSet(ChatQueryContext context,
            List<SchemaElement> allDataSets) {
        QueryNLReq request = context.getRequest();
        return request != null
                && request.isDecompositionChild()
                && !request.isPreserveDataSetCandidates()
                && allDataSets != null
                && allDataSets.size() == 1
                && allDataSets.get(0) != null
                && allDataSets.get(0).getDataSetId() != null;
    }

    private DataSetCandidate buildFallbackCandidate(SchemaElement fallbackDs, String reason) {
        DataSetCandidate fallback = new DataSetCandidate();
        fallback.setDataSetId(fallbackDs.getDataSetId());
        fallback.setDataSetName(fallbackDs.getName());
        fallback.setScore(FALLBACK_CANDIDATE_SCORE);
        fallback.setFallback(true);
        fallback.setReason(reason);
        return fallback;
    }

    private boolean isTop1FallbackEnabled() {
        try {
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            if (parserConfig == null) {
                return false;
            }
            String value = parserConfig.getParameterValue(ParserConfig.AGENT_TOP1_FALLBACK_ENABLE);
            return value != null && value.equalsIgnoreCase("true");
        } catch (Exception e) {
            return false;
        }
    }

    private Long resolveDataSetId(JSONObject obj, List<SchemaElement> allDataSets) {
        if (obj == null) {
            return null;
        }
        for (String key : new String[]{"dataSetId", "datasetId", "id"}) {
            Object val = obj.get(key);
            if (val instanceof Number) {
                return ((Number) val).longValue();
            }
            if (val instanceof String) {
                String str = ((String) val).trim();
                if (StringUtils.isNumeric(str)) {
                    try {
                        return Long.parseLong(str);
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        String idStr = obj.getString("dataSetId");
        if (StringUtils.isBlank(idStr)) {
            idStr = obj.getString("datasetId");
        }
        if (StringUtils.isBlank(idStr)) {
            idStr = obj.getString("id");
        }
        String nameStr = obj.getString("dataSetName");
        if (StringUtils.isBlank(nameStr)) {
            nameStr = obj.getString("name");
        }

        if (CollectionUtils.isNotEmpty(allDataSets)) {
            if (StringUtils.isNotBlank(idStr)) {
                String trimmedId = idStr.trim();
                for (SchemaElement ds : allDataSets) {
                    if (StringUtils.equalsIgnoreCase(ds.getBizName(), trimmedId)
                            || StringUtils.equalsIgnoreCase(ds.getName(), trimmedId)) {
                        return ds.getDataSetId();
                    }
                }
            }
            if (StringUtils.isNotBlank(nameStr)) {
                String trimmedName = nameStr.trim();
                for (SchemaElement ds : allDataSets) {
                    if (StringUtils.equalsIgnoreCase(ds.getName(), trimmedName)
                            || StringUtils.equalsIgnoreCase(ds.getBizName(), trimmedName)) {
                        return ds.getDataSetId();
                    }
                }
            }
        }
        return null;
    }

    private static String extractJsonArrayString(String response) {
        if (StringUtils.isBlank(response)) {
            return "";
        }
        String clean = response.trim();
        if (clean.startsWith("```json")) {
            clean = clean.substring(7);
        } else if (clean.startsWith("```JSON")) {
            clean = clean.substring(7);
        } else if (clean.startsWith("```")) {
            clean = clean.substring(3);
        }
        if (clean.endsWith("```")) {
            clean = clean.substring(0, clean.length() - 3);
        }
        clean = clean.trim();
        int start = clean.indexOf('[');
        int end = clean.lastIndexOf(']');
        if (start != -1 && end != -1 && end > start) {
            return clean.substring(start, end + 1);
        }
        return clean;
    }

   /* private StringBuilder buildDatasetInfo(List<SchemaElement> allDataSets,
                                           SemanticSchema semanticSchema) {
        StringBuilder datasetInfo = new StringBuilder();
        for (SchemaElement ds : allDataSets) {
            DataSetSchema dsSchema = semanticSchema.getDataSetSchema(ds.getDataSetId());
            datasetInfo.append("\n- DataSet ID: ").append(ds.getDataSetId())
                    .append(", Name: ").append(ds.getName())
                    .append(" (bizName: ").append(ds.getBizName()).append(")");
            if (StringUtils.isNotBlank(ds.getDescription())) {
                datasetInfo.append(" - ").append(ds.getDescription());
            }
            if (dsSchema != null) {
                datasetInfo.append(" [Metrics: ")
                        .append(dsSchema.getMetrics().stream()
                                .map(SchemaElement::getName)
                                .collect(Collectors.joining(", ")))
                        .append("] [Dimensions: ")
                        .append(dsSchema.getDimensions().stream()
                                .map(SchemaElement::getName)
                                .collect(Collectors.joining(", ")))
                        .append("]");
            }
        }
        return datasetInfo;
    }*/

    private StringBuilder buildDatasetInfo(List<SchemaElement> allDataSets,
                                           SemanticSchema semanticSchema) {
        StringBuilder datasetInfo = new StringBuilder();
        for (SchemaElement ds : allDataSets) {
            datasetInfo.append("\n")
                    .append("DataSet #").append(ds.getDataSetId()).append("\n")
                    .append("  Name: ").append(ds.getName())
                    .append(" (bizName: ").append(ds.getBizName()).append(")\n");

            if (StringUtils.isNotBlank(ds.getDescription())) {
                datasetInfo.append("  Description: ").append(ds.getDescription()).append("\n");
            }

            DataSetSchema dsSchema = semanticSchema.getDataSetSchema(ds.getDataSetId());
            if (dsSchema == null) {
                datasetInfo.append("  Metrics: (unknown, schema not loaded)\n")
                        .append("  Dimensions: (unknown, schema not loaded)\n");
                log.warn("DataSetSchema is null for dataSetId={}", ds.getDataSetId());
            } else {
                String metrics = dsSchema.getMetrics().stream()
                        .map(SchemaElement::getName)
                        .filter(StringUtils::isNotBlank)
                        .distinct()
                        .collect(Collectors.joining(", "));
                String dimensions = dsSchema.getDimensions().stream()
                        .map(SchemaElement::getName)
                        .filter(StringUtils::isNotBlank)
                        .distinct()
                        .collect(Collectors.joining(", "));
                if (StringUtils.isBlank(metrics)) {
                    metrics = "(none)";
                    log.warn("No metrics for dataSetId={}", ds.getDataSetId());
                }
                if (StringUtils.isBlank(dimensions)) {
                    dimensions = "(none)";
                    log.warn("No dimensions for dataSetId={}", ds.getDataSetId());
                }
                datasetInfo.append("  Metrics: ").append(metrics).append("\n")
                        .append("  Dimensions: ").append(dimensions).append("\n");
            }
        }
        return datasetInfo;
    }

    // ==================== Step 3: Match metrics/dimensions ====================

    private void matchMetricsAndDimensions(String queryText, DataSetSchema dataSetSchema,
            Long dataSetId, SchemaMapInfo mapInfo, ChatQueryContext context) {
        try {
            StringBuilder datasetInfo = buildMetricDimensionInfo(dataSetSchema);

            Map<String, Object> variable = new HashMap<>();
            variable.put("dataset", datasetInfo.toString());
            variable.put("query", queryText);

            String response = callManagedPrompt(PROMPT_METRIC_DIMENSION_MATCH, variable, context);
            if (StringUtils.isBlank(response)) {
                return;
            }

            JSONObject jsonResult = JSON.parseObject(response);

            JSONArray metrics = jsonResult.getJSONArray("metrics");
            if (metrics != null) {
                for (int i = 0; i < metrics.size(); i++) {
                    JSONObject metricObj = metrics.getJSONObject(i);
                    Long metricId = resolveElementId(metricObj, dataSetSchema.getMetrics());
                    if (metricId == null) {
                        continue;
                    }
                    double similarity = metricObj.getDoubleValue("similarity");
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.METRIC,
                            metricId, queryText, similarity, mapInfo);
                }
            }

            JSONArray dimensions = jsonResult.getJSONArray("dimensions");
            if (dimensions != null) {
                for (int i = 0; i < dimensions.size(); i++) {
                    JSONObject dimObj = dimensions.getJSONObject(i);
                    Long dimId = resolveElementId(dimObj, dataSetSchema.getDimensions());
                    if (dimId == null) {
                        continue;
                    }
                    double similarity = dimObj.getDoubleValue("similarity");
                    addElementToMap(dataSetSchema, dataSetId, SchemaElementType.DIMENSION,
                            dimId, queryText, similarity, mapInfo);
                }
            }

        } catch (Exception e) {
            log.error("Error matching metrics/dimensions with Agent for dataset {}", dataSetId, e);
        }
    }

    void matchExplicitMetricsAndDimensions(String queryText, DataSetSchema dataSetSchema,
            Long dataSetId, SchemaMapInfo mapInfo) {
        addExplicitMatches(queryText, dataSetSchema.getMetrics(), dataSetId, mapInfo);
        addExplicitMatches(queryText, dataSetSchema.getDimensions(), dataSetId, mapInfo);
    }

    private void addExplicitMatches(String queryText, Set<SchemaElement> elements,
            Long dataSetId, SchemaMapInfo mapInfo) {
        if (elements == null) {
            return;
        }
        for (SchemaElement element : elements) {
            if (element == null) {
                continue;
            }
            List<String> names = new ArrayList<>();
            names.add(element.getName());
            names.add(element.getBizName());
            if (element.getAlias() != null) {
                names.addAll(element.getAlias());
            }
            String matchedName = names.stream().filter(StringUtils::isNotBlank)
                    .filter(name -> containsExplicitName(queryText, name))
                    .max(Comparator.comparingInt(String::length)).orElse(null);
            if (matchedName != null) {
                addToSchemaMap(mapInfo, dataSetId, SchemaElementMatch.builder()
                        .element(element).word(matchedName).detectWord(matchedName)
                        .similarity(1.0).llmMatched(true).build());
            }
        }
    }

    private boolean containsExplicitName(String queryText, String name) {
        if (name.matches("[A-Za-z0-9_]+")) {
            return Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(name)
                    + "(?![A-Za-z0-9_])").matcher(queryText).find();
        }
        return StringUtils.containsIgnoreCase(queryText, name);
    }

    private Long resolveElementId(JSONObject obj, Set<SchemaElement> elements) {
        if (obj == null) {
            return null;
        }
        Object idVal = obj.get("id");
        if (idVal instanceof Number) {
            return ((Number) idVal).longValue();
        }
        if (idVal instanceof String) {
            String str = ((String) idVal).trim();
            if (StringUtils.isNumeric(str)) {
                try {
                    return Long.parseLong(str);
                } catch (Exception ignored) {
                }
            }
            if (CollectionUtils.isNotEmpty(elements)) {
                for (SchemaElement elem : elements) {
                    if (StringUtils.equalsIgnoreCase(elem.getBizName(), str)
                            || StringUtils.equalsIgnoreCase(elem.getName(), str)) {
                        return elem.getId();
                    }
                }
            }
        }
        return null;
    }

    private StringBuilder buildMetricDimensionInfo(DataSetSchema dataSetSchema) {
        StringBuilder info = new StringBuilder();
        info.append(dataSetSchema.getDataSet().getName());
        info.append("\nMetrics:");
        for (SchemaElement metric : dataSetSchema.getMetrics()) {
            info.append("\n  [").append(metric.getId()).append("] ")
                    .append(metric.getName()).append(" (").append(metric.getBizName()).append(")");
            if (StringUtils.isNotBlank(metric.getDescription())) {
                info.append(" - ").append(metric.getDescription());
            }
        }
        info.append("\nDimensions:");
        for (SchemaElement dim : dataSetSchema.getDimensions()) {
            info.append("\n  [").append(dim.getId()).append("] ")
                    .append(dim.getName()).append(" (").append(dim.getBizName()).append(")");
            if (StringUtils.isNotBlank(dim.getDescription())) {
                info.append(" - ").append(dim.getDescription());
            }
        }
        return info;
    }

    private void addElementToMap(DataSetSchema dataSetSchema, Long dataSetId,
                                 SchemaElementType elementType, Long elementId,
                                 String queryText, double similarity, SchemaMapInfo mapInfo) {
        SchemaElement element = dataSetSchema.getElement(elementType, elementId);
        if (element != null) {
            addToSchemaMap(mapInfo, dataSetId,
                    SchemaElementMatch.builder()
                            .element(element)
                            .word(element.getName())
                            .detectWord(queryText)
                            .similarity(similarity)
                            .llmMatched(true)
                            .build());
        }
    }

    // ==================== Step 4: Refine to best dataset ====================

    private Long refineBestDataset(List<DataSetCandidate> candidates, String queryText,
            SemanticSchema semanticSchema, ChatQueryContext context) {
        try {
            // 第一步：从向量库搜索匹配的维度值
           /* Map<Long, Integer> dataSetDimValueHits = findMatchingDimensionValues(
                    queryText, candidates, semanticSchema);

            if (!dataSetDimValueHits.isEmpty()) {
                log.info("Dimension value hits by dataSet: {}", dataSetDimValueHits);
                // 如果某数据集命中的维度值明显多于其他，直接胜出
                Long bestByDimValue = getBestByDimensionValue(dataSetDimValueHits);
                if (bestByDimValue != null) {
                    log.info("Selected dataset {} by dimension value vector match", bestByDimValue);
                    return bestByDimValue;
                }
            }*/

            StringBuilder candidateInfo = buildRefineInfo(candidates, semanticSchema);

            Map<String, Object> variable = new HashMap<>();
            variable.put("candidates", candidateInfo.toString());
            variable.put("query", queryText);

            String response = callManagedPrompt(PROMPT_REFINE_DATASET, variable, context);
            log.info("Agent refine response: {}", response);

            if (StringUtils.isNotBlank(response)) {
                String cleanNum = response.replaceAll("[^0-9]", "").trim();
                if (StringUtils.isNotBlank(cleanNum)) {
                    return Long.parseLong(cleanNum);
                }
                String trimmed = response.trim();
                for (DataSetCandidate candidate : candidates) {
                    SchemaElement ds = semanticSchema.getDataSet(candidate.getDataSetId());
                    if (ds != null && (StringUtils.containsIgnoreCase(trimmed, ds.getBizName())
                            || StringUtils.containsIgnoreCase(trimmed, ds.getName()))) {
                        return candidate.getDataSetId();
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error refining dataset selection with Agent", e);
        }
        return null;
    }

    private StringBuilder buildRefineInfo(List<DataSetCandidate> candidates,
                                          SemanticSchema semanticSchema) {
        StringBuilder candidateInfo = new StringBuilder();
        for (DataSetCandidate candidate : candidates) {
            DataSetSchema dsSchema = semanticSchema.getDataSetSchema(candidate.getDataSetId());
            if (dsSchema != null) {
                candidateInfo.append("\nDataSet ").append(candidate.getDataSetId())
                        .append(" (").append(candidate.getDataSetName()).append("):");
                candidateInfo.append("\n  Metrics: ").append(dsSchema.getMetrics().stream()
                        .map(m -> m.getId() + ":" + m.getName()+" ("
                                +m.getBizName()+")"+"("+m.getAlias()+")"
                                + (StringUtils.isNotBlank(m.getDescription())
                                ? "(" + m.getDescription() + ")" : ""))
                        .collect(Collectors.joining(", ")));
                candidateInfo.append("\n  Dimensions: ").append(dsSchema.getDimensions().stream()
                        .map(d -> d.getId() + ":" + d.getName()+" ("
                                +d.getBizName()+")"+"("+d.getAlias()+")"
                                + (StringUtils.isNotBlank(d.getDescription())
                                ? "(" + d.getDescription() + ")" : ""))
                        .collect(Collectors.joining(", ")));
                candidateInfo.append("\n  dimensionValues: ").append(dsSchema.getDimensionValues().stream()
                        .map(d -> d.getId() + ":" + d.getName()
                                + (d.getSchemaValueMaps()!=null?"("+d.getSchemaValueMaps().toString()+")":""))
                        .collect(Collectors.joining(", ")));
            }
        }
        return candidateInfo;
    }

    private void boostBestDataset(Long bestDataSetId, SchemaMapInfo mapInfo) {
        log.info("Agent selected best dataset: {}, boosting its similarity", bestDataSetId);

        mapInfo.getMatchedElements(bestDataSetId).stream()
                .filter(match -> SchemaElementType.DATASET.equals(match.getElement().getType()))
                .forEach(match -> match.setSimilarity(Math.min(match.getSimilarity() + 0.15, 1.0)));
    }

    private void pruneMapInfoToDataSetIds(SchemaMapInfo mapInfo, Set<Long> keepDataSetIds) {
        if (mapInfo == null || mapInfo.getDataSetElementMatches() == null) {
            return;
        }
        Set<Long> toRemove = new HashSet<>(mapInfo.getMatchedDataSetInfos());
        if (keepDataSetIds != null) {
            toRemove.removeAll(keepDataSetIds);
        }
        for (Long removeId : toRemove) {
            mapInfo.getDataSetElementMatches().remove(removeId);
        }
    }

    // ==================== LLM invocation ====================

    String callManagedPrompt(String promptId, Map<String, Object> variables,
            ChatQueryContext context) {
        RenderedPrompt rendered = PromptRegistry.getInstance().render(promptId, variables);
        return invokeLLM(rendered.toLangChainPrompt(), context);
    }

    String callLLM(String promptTemplate, Map<String, Object> variables,
            ChatQueryContext context) {
        Prompt prompt = PromptTemplate.from(promptTemplate).apply(variables);
        return invokeLLM(prompt, context);
    }

    private String invokeLLM(Prompt prompt, ChatQueryContext context) {
        QueryNLReq request = context.getRequest();
        ChatApp app = resolveRoutingApp(request.getChatAppConfig());
        ChatLanguageModel chatLanguageModel;
        if (request.isPreserveDataSetCandidates() || request.isDecompositionChild()
                || (app != null && app.isEnable())) {
            ChatModelConfig config = app == null ? null : app.getChatModelConfig();
            if (app == null || !app.isEnable() || app.getChatModelId() == null || config == null
                    || StringUtils.isBlank(config.getProvider())
                    || StringUtils.isBlank(config.getBaseUrl())
                    || StringUtils.isBlank(config.getModelName())
                    || config.getTimeOut() == null || config.getTimeOut() <= 0) {
                throw new IllegalStateException("Dataset mapping model configuration is incomplete");
            }
            ChatModelConfig bounded = new ChatModelConfig();
            BeanUtils.copyProperties(config, bounded);
            bounded.setTimeOut(Math.min(config.getTimeOut(), 30L));
            chatLanguageModel = ModelProvider.getChatModel(bounded);
        } else {
            chatLanguageModel = ModelProvider.getChatModel();
        }
        String response = KeyPipelineLogUtils.timedCall(keyPipelineLog, "AgentDataSetMapper",
                request.getQueryText(), prompt.text(),
                () -> chatLanguageModel.generate(prompt.toUserMessage().singleText()));
        return response;
    }

    private ChatApp resolveRoutingApp(Map<String, ChatApp> config) {
        if (config == null) {
            return null;
        }
        for (String key : Arrays.asList(QueryNLReq.APP_KEY_QUERY_PLANNER,
                QueryNLReq.APP_KEY_QUERY_DECOMPOSE, QueryNLReq.APP_KEY_INTENT_ANALYSIS,
                QueryNLReq.APP_KEY_QUERY_CLARIFICATION)) {
            ChatApp app = config.get(key);
            if (app != null && app.isEnable()) {
                return app;
            }
        }
        return null;
    }

    // ==================== Inner class ====================

    private static class DataSetCandidate {
        private Long dataSetId;
        private String dataSetName;
        private double score;
        private boolean fallback;
        private String reason;

        public Long getDataSetId() { return dataSetId; }
        public void setDataSetId(Long dataSetId) { this.dataSetId = dataSetId; }
        public String getDataSetName() { return dataSetName; }
        public void setDataSetName(String dataSetName) { this.dataSetName = dataSetName; }
        public double getScore() { return score; }
        public void setScore(double score) { this.score = score; }
        public boolean isFallback() { return fallback; }
        public void setFallback(boolean fallback) { this.fallback = fallback; }
        public String getReason() { return reason; }
        public void setReason(String reason) { this.reason = reason; }

        @Override
        public String toString() {
            return "DataSetCandidate{dataSetId=" + dataSetId
                    + ", name='" + dataSetName + '\''
                    + ", score=" + score
                    + ", reason='" + reason + '\'' + '}';
        }
    }


    /** ====== 新增：查向量库获取匹配的维度值，按数据集计数 ====== */
    private Map<Long, Integer> findMatchingDimensionValues(String queryText,
                                                           List<DataSetCandidate> candidates, SemanticSchema semanticSchema) {
        Map<Long, Integer> hits = new HashMap<>();
        try {
            MetaEmbeddingService metaEmbeddingService = ContextUtils.getBean(MetaEmbeddingService.class);
            if (metaEmbeddingService == null) {
                return hits;
            }

            List<Retrieval> matchedValues = metaEmbeddingService.searchDimensionValues(queryText, 5);
            if (CollectionUtils.isEmpty(matchedValues)) {
                return hits;
            }

            for (Retrieval retrieval : matchedValues) {
                Map<String, Object> meta = retrieval.getMetadata();
                if (meta == null) continue;

                String modelIdStr = meta.getOrDefault("modelId", "").toString()
                        .replace("_", "");
                if (StringUtils.isBlank(modelIdStr)) continue;

                Long modelId = Long.parseLong(modelIdStr);

                for (DataSetCandidate candidate : candidates) {
                    DataSetSchema dsSchema = semanticSchema.getDataSetSchema(candidate.getDataSetId());
                    if (dsSchema == null) continue;

                    boolean belongsToDataSet = dsSchema.getDimensions().stream()
                            .anyMatch(d -> Objects.equals(d.getModel(), modelId));
                    if (belongsToDataSet) {
                        hits.merge(candidate.getDataSetId(), 1, Integer::sum);
                        break;
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error searching dimension values from vector DB", e);
        }
        return hits;
    }

    /** ====== 新增：唯一领先则直接胜出 ====== */
    private Long getBestByDimensionValue(Map<Long, Integer> hits) {
        if (hits.isEmpty()) return null;

        int maxHits = hits.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        if (maxHits <= 0) return null;

        List<Long> topDataSets = hits.entrySet().stream()
                .filter(e -> e.getValue() == maxHits)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        // 只有唯一领先时才直接返回
        if (topDataSets.size() == 1) {
            return topDataSets.get(0);
        }
        return null; // 平局或无优势，回退 LLM
    }
}
