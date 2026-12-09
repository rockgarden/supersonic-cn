package com.tencent.supersonic.chat.server.parser;

import com.tencent.supersonic.common.pojo.enums.FilterOperatorEnum;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilter;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import java.util.HashSet;
import java.util.Objects;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONException;
import com.alibaba.fastjson.JSONObject;
import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.chat.api.pojo.QueryPlan;
import com.tencent.supersonic.chat.api.pojo.response.QueryResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.executor.PlainTextExecutor;
import com.tencent.supersonic.headless.api.pojo.DataSetCandidateInfo;
import com.tencent.supersonic.headless.api.pojo.request.QueryNLReq;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.PromptTraceContext;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SchemaMapInfo;
import com.tencent.supersonic.headless.api.pojo.SubQuestion;
import com.tencent.supersonic.headless.api.pojo.response.MapResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.server.facade.service.ChatLayerService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.util.QueryReqConverter;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.BeanUtils;

/** 把意图分析与拆解准备编排为一次规划，子问题解析仍由调用方执行。 */
class QueryPlanner {
    private static final Logger LOGGER = LoggerFactory.getLogger(QueryPlanner.class);
    private static final Logger PLANNER_LOG = LoggerFactory.getLogger("keyPipeline");
    private static final Pattern URL_PATTERN =
            Pattern.compile("(?i)\\bhttps?://[a-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+");
    private static final double INTENT_LOW_SCORE_THRESHOLD = 60.0;
    private static final double INTENT_NO_MATCH_SCORE_THRESHOLD = 20.0;
    private static final Set<String> ALLOWED_AMBIGUITY_TYPES = new HashSet<>(Arrays.asList(
            "METRIC_CONFLICT", "DIMENSION_CONFLICT", "TIME_CALIBER",
            "DATASET_CONFLICT", "MISSING_SLOT", "OTHER"));
    static final int DEFAULT_SUBQUESTION_MAX_CONCURRENCY = 3;
    private final Consumer<ParseContext> followUpPreparer;
    private final Predicate<ParseContext> intentAnalysis;
    private final Predicate<ParseContext> clarification;
    private final Predicate<ParseContext> decomposition;

    static void linkDependentSubQuestions(List<SubQuestion> subQuestions) {
        for (SubQuestion subQuestion : subQuestions) {
            if (subQuestion.getDependsOn() == null
                    || StringUtils.isNotBlank(subQuestion.getCannotAnswerReason())) {
                continue;
            }
            SubQuestion upstream = subQuestions.get(subQuestion.getDependsOn() - 1);
            if (upstream.getPendingSubQuestions() == null) {
                upstream.setPendingSubQuestions(new ArrayList<>());
            }
            upstream.getPendingSubQuestions().add(subQuestion);
        }
    }

    static List<DataSetCandidateInfo> filterCoverageCandidates(
            List<DataSetCandidateInfo> candidates, Set<Long> allowedDataSetIds,
            boolean recallFailed, IntentDecision.IntentAnalysisResult result) {
        if (CollectionUtils.isEmpty(candidates)) {
            // 只有"召回真的失败"才标记不确定；LLM 明确返回 [] 时为真实无匹配，交给覆盖判定判 UNSUPPORTED。
            result.setUncertain(result.isUncertain() || recallFailed);
            return Collections.emptyList();
        }
        if (recallFailed) {
            result.setUncertain(true);
        }
        List<DataSetCandidateInfo> filtered = candidates.stream()
                .filter(candidate -> candidate != null && candidate.getDataSetId() != null
                        && (CollectionUtils.isEmpty(allowedDataSetIds)
                                || allowedDataSetIds.contains(candidate.getDataSetId()))
                        && candidate.getDataSetSchema() != null
                        && candidate.getDataSetSchema().getDataSet() != null)
                .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                        .thenComparing(DataSetCandidateInfo::getDataSetId))
                .collect(Collectors.toList());
        if (filtered.isEmpty()) {
            result.setUncertain(true);
        }
        return filtered;
    }

    static List<IntentDecision.RequirementCoverage> judgeCoverage(
            List<IntentDecision.Requirement> requirements,
            List<DataSetCandidateInfo> candidates, boolean recallFailed,
            Set<Long> allowedDataSetIds) {
        List<IntentDecision.RequirementCoverage> coverages = new ArrayList<>();
        if (CollectionUtils.isEmpty(requirements)) {
            return coverages;
        }
        boolean multiDataSetScope = candidates != null && candidates.size() > 1;
        for (IntentDecision.Requirement requirement : requirements) {
            coverages.add(judgeSingleRequirementCoverage(
                    requirement, candidates, recallFailed, multiDataSetScope));
        }
        return coverages;
    }

    static boolean isPlannerEnabled(Agent agent) {
        ChatApp planner = agent == null || agent.getChatAppConfig() == null ? null
                : agent.getChatAppConfig().get(NL2SQLParser.APP_KEY_QUERY_PLANNER);
        return planner != null && planner.isEnable();
    }

    static boolean isSmallTalkEnabled(Agent agent) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return false;
        }
        ChatApp smallTalkApp = agent.getChatAppConfig().get(PlainTextExecutor.APP_KEY);
        return smallTalkApp != null && smallTalkApp.isEnable() && hasConfiguredModel(smallTalkApp);
    }

    private static boolean hasConfiguredModel(ChatApp app) {
        return app != null && (app.getChatModelId() != null
                || hasValidModelConfig(app.getChatModelConfig()));
    }

    /** 新主场景启用时按字段继承模型，旧场景保持各自的开关语义。 */
    static ChatApp resolveStepApp(Agent agent, String key) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return null;
        }
        Map<String, ChatApp> config = agent.getChatAppConfig();
        ChatApp override = config.get(key);
        if (!isPlannerEnabled(agent)) {
            return override;
        }
        ChatApp planner = config.get(NL2SQLParser.APP_KEY_QUERY_PLANNER);
        ChatApp effective = new ChatApp();
        BeanUtils.copyProperties(planner, effective);
        // 每个内部步骤使用自己的内置模板，而非将主场景模板错误用于所有步骤。
        effective.setPrompt(null);
        if (override != null && override.isEnable()) {
            if (StringUtils.isNotBlank(override.getPrompt())) {
                effective.setPrompt(override.getPrompt());
            }
            if (override.getChatModelId() != null) {
                effective.setChatModelId(override.getChatModelId());
                effective.setChatModelConfig(override.getChatModelConfig());
            }
        }
        return effective;
    }

    static IntentDecision.RequirementCoverage judgeSingleRequirementCoverage(
            IntentDecision.Requirement requirement,
            List<DataSetCandidateInfo> candidates, boolean recallFailed,
            boolean multiDataSetScope) {
        IntentDecision.RequirementCoverage coverage =
                new IntentDecision.RequirementCoverage();
        coverage.setRequirementId(requirement.getId());
        coverage.setSource(requirement.getSource());
        coverage.setDescription(requirement.getDescription());
        if (recallFailed) {
            coverage.setState(IntentDecision.CoverageState.UNCERTAIN);
            coverage.setEvidence("数据集召回失败，无法确认覆盖");
            return coverage;
        }
        if (CollectionUtils.isEmpty(candidates)) {
            boolean genuinelyNoMatch = !recallFailed;
            coverage.setState(genuinelyNoMatch
                    ? IntentDecision.CoverageState.UNSUPPORTED
                    : IntentDecision.CoverageState.UNCERTAIN);
            coverage.setEvidence(genuinelyNoMatch
                    ? "数据集召回无任何匹配结果，判定为数据范围外"
                    : "数据集召回失败（无候选），无法确认覆盖");
            return coverage;
        }
        boolean crossDataSet = multiDataSetScope
                && hasCrossDataSetRequirement(requirement.getDescription());
        if (crossDataSet) {
            coverage.setState(IntentDecision.CoverageState.UNSUPPORTED);
            coverage.setEvidence("需求需要跨数据集关联计算，当前执行器不支持，无法在一次请求内完成");
            return coverage;
        }
        boolean anyFallback = candidates.stream()
                .anyMatch(DataSetCandidateInfo::isFallback);
        List<DataSetCandidateInfo> normalCandidates = candidates.stream()
                .filter(candidate -> !candidate.isFallback())
                .collect(Collectors.toList());
        // 无明确匹配依据带：所有真实候选（非 fallback）都低于"没有明确相关依据"上限时，
        // 判定为授权范围内无可用数据集；伪造的兜底候选不能算作匹配证据。
        if (CollectionUtils.isNotEmpty(normalCandidates)
                && normalCandidates.stream()
                        .mapToDouble(DataSetCandidateInfo::getScore)
                        .max().orElse(0.0) <= INTENT_NO_MATCH_SCORE_THRESHOLD) {
            coverage.setState(IntentDecision.CoverageState.UNSUPPORTED);
            coverage.setEvidence("候选数据集最高分不高于"
                    + INTENT_NO_MATCH_SCORE_THRESHOLD + "，无明确匹配依据，判定为数据范围外");
            return coverage;
        }
        List<DataSetCandidateInfo> strongCandidates = normalCandidates.stream()
                .filter(candidate -> candidate.getScore()
                        >= INTENT_LOW_SCORE_THRESHOLD)
                .collect(Collectors.toList());
        if (!strongCandidates.isEmpty()) {
            coverage.setState(IntentDecision.CoverageState.SUPPORTED);
            coverage.setSupportedDataSetIds(strongCandidates.stream()
                    .map(DataSetCandidateInfo::getDataSetId)
                    .collect(Collectors.toList()));
            coverage.setEvidence("候选数据集满足需求（score="
                    + strongCandidates.get(0).getScore() + "）");
        } else if (anyFallback) {
            coverage.setState(IntentDecision.CoverageState.UNCERTAIN);
            coverage.setFallback(true);
            coverage.setEvidence(CollectionUtils.isEmpty(normalCandidates)
                    ? "仅命中代码层兜底候选（fallback），无法确认真实覆盖"
                    : "包含代码层兜底候选（fallback）或低分候选，无法确认真实覆盖");
        } else {
            coverage.setState(IntentDecision.CoverageState.UNCERTAIN);
            coverage.setEvidence("候选分数低于阈值，无法确认覆盖");
        }
        return coverage;
    }

    private static boolean hasCrossDataSetRequirement(String description) {
        if (StringUtils.isBlank(description)) {
            return false;
        }
        String text = description.trim().toLowerCase(Locale.ROOT);
        if (text.contains("对比") || text.contains("比例") || text.contains("交叉")
                || text.contains("关联计算") || text.contains("join")
                || text.contains("之比") || text.contains("对比分析")) {
            return true;
        }
        return Pattern.compile("(每一个|每个).{0,8}(和|与).{0,8}之比").matcher(text).find()
                || Pattern.compile("(和|与).{0,8}之比").matcher(text).find();
    }

    static Boolean parseNecessityDecision(String output) {
        if (StringUtils.isBlank(output)) {
            return null;
        }
        String text = output.trim();
        if ("true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        try {
            Object value = JSON.parse(text);
            if (value instanceof JSONArray) {
                JSONArray array = (JSONArray) value;
                value = array.size() == 1 ? array.get(0) : null;
            }
            if (value instanceof JSONObject) {
                Object decision = ((JSONObject) value).get("needs_decompose");
                return decision instanceof Boolean ? (Boolean) decision : null;
            }
        } catch (JSONException e) {
            LOGGER.warn("QUERY_DECOMPOSE necessity output is not valid JSON: {}", e.getMessage());
        }
        return null;
    }

    static IntentDecision.IntentAnalysisResult parseIntentOutput(String question, String output) {
        IntentDecision.IntentAnalysisResult result =
                new IntentDecision.IntentAnalysisResult();
        if (StringUtils.isBlank(output)) {
            result.setIntent(IntentDecision.IntentType.UNCERTAIN);
            result.setReason("model returned no output");
            result.setUncertain(true);
            return result;
        }
        String text;
        try {
            text = output.trim();
            if (text.startsWith("```")) {
                int firstNewline = text.indexOf('\n');
                if (firstNewline > 0 && text.contains("```")) {
                    text = text.substring(firstNewline + 1,
                            text.lastIndexOf("```"));
                } else {
                    text = text.replace("```json", "").replace("```", "");
                }
            }
            JSONObject json = JSON.parseObject(text);
            if (json == null) {
                throw new JSONException("not a JSON object");
            }
            String intentValue = json.getString("intent");
            if (StringUtils.isBlank(intentValue)) {
                result.setIntent(IntentDecision.IntentType.UNCERTAIN);
                result.setReason("intent field is missing");
                result.setUncertain(true);
                return result;
            }
            IntentDecision.IntentType intent =
                    parseIntentType(intentValue);
            result.setIntent(intent);
            result.setReason(json.getString("reason"));
            JSONArray array = json.getJSONArray("requirements");
            if (array != null) {
                for (int i = 0; i < array.size(); i++) {
                    Object item = array.get(i);
                    if (item == null) {
                        continue;
                    }
                    IntentDecision.Requirement requirement = JSON.parseObject(
                            item.toString(), IntentDecision.Requirement.class);
                    if (requirement == null || requirement.getId() == null
                            || StringUtils.isBlank(requirement.getDescription())) {
                        result.setUncertain(true);
                        continue;
                    }
                    String source = StringUtils.defaultIfBlank(requirement.getSource(), "");
                    if (StringUtils.isBlank(source)
                            || !question.contains(source)
                            || StringUtils.countMatches(question, source) != 1) {
                        // source 必须是原文中唯一出现的一次连续子串，防止模型拼凑或重复锚点
                        result.setUncertain(true);
                    }
                    result.getRequirements().add(requirement);
                }
            }
            result.getRequirements()
                    .sort(Comparator.comparing(IntentDecision.Requirement::getId,
                            Comparator.nullsLast(Comparator.naturalOrder())));
            if (intent == IntentDecision.IntentType.NON_DATA_QUERY) {
                // 非数据查询允许空需求清单；有需求也不影响拒答
                return result;
            }
            if (CollectionUtils.isEmpty(result.getRequirements())) {
                result.setUncertain(true);
                result.setReason("DATA_QUERY but model returned no requirements");
            }
            return result;
        } catch (Exception e) {
            LOGGER.warn("INTENT_ANALYSIS output is not valid JSON: {}", e.getMessage());
            result.setIntent(IntentDecision.IntentType.UNCERTAIN);
            result.setReason("invalid model output: " + e.getMessage());
            result.setUncertain(true);
            return result;
        }
    }

    private static IntentDecision.IntentType parseIntentType(String value) {
        try {
            return IntentDecision.IntentType.valueOf(
                    StringUtils.trim(value).toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            return IntentDecision.IntentType.UNCERTAIN;
        }
    }

    static IntentDecision.BizStatus toBizStatus(
            IntentDecision.IntentAnalysisResult result) {
        if (result.isUncertain()) {
            result.setBlocked(false);
            return IntentDecision.BizStatus.NEED_CLARIFICATION;
        }
        if (result.getIntent() == IntentDecision.IntentType.NON_DATA_QUERY) {
            result.setBlocked(true);
            return IntentDecision.BizStatus.NON_DATA_QUERY;
        }
        if (result.getIntent() == IntentDecision.IntentType.UNCERTAIN) {
            result.setBlocked(false);
            return IntentDecision.BizStatus.NEED_CLARIFICATION;
        }
        List<IntentDecision.RequirementCoverage> coverages =
                result.getCoverages();
        if (CollectionUtils.isEmpty(coverages)) {
            result.setBlocked(false);
            return IntentDecision.BizStatus.NEED_CLARIFICATION;
        }
        long supported = coverages.stream().filter(coverage ->
                coverage.getState() == IntentDecision.CoverageState.SUPPORTED).count();
        long unsupported = coverages.stream().filter(coverage ->
                coverage.getState() == IntentDecision.CoverageState.UNSUPPORTED).count();
        long uncertain = coverages.stream().filter(coverage ->
                coverage.getState() == IntentDecision.CoverageState.UNCERTAIN).count();
        if (unsupported == coverages.size()) {
            result.setBlocked(true);
            return IntentDecision.BizStatus.OUT_OF_SCOPE;
        }
        if (supported == coverages.size()) {
            result.setBlocked(false);
            return IntentDecision.BizStatus.NONE;
        }
        result.setBlocked(false);
        if (uncertain > 0) {
            return IntentDecision.BizStatus.NEED_CLARIFICATION;
        }
        return IntentDecision.BizStatus.PARTIAL;
    }

    static String resolveRequirementQueryText(IntentDecision.Requirement requirement) {
        if (requirement == null) {
            return "";
        }
        return StringUtils.defaultIfBlank(requirement.getDescription(),
                StringUtils.defaultString(requirement.getSource())).trim();
    }

    static Prompt buildDecomposePrompt(String instruction, String question, String candidateSummary) {
        return buildDecomposePrompt(instruction, question, candidateSummary, null);
    }

    /**
     * 带覆盖清单的拆解 Prompt 构造：在 instruction 后动态附加已确认可覆盖的需求清单，
     * 要求拆解结果必须完整覆盖这些需求。requirementCoverageSummary 为空时退化为 3 参行为，
     * 不改动既有 NL2SQLParser.QUERY_DECOMPOSE_INSTRUCTION 常量。
     */
    static Prompt buildDecomposePrompt(String instruction, String question,
            String candidateSummary, String requirementCoverageSummary) {
        return buildDecomposePrompt(instruction, question, candidateSummary,
                requirementCoverageSummary, null);
    }

    static Prompt buildDecomposePrompt(String instruction, String question,
            String candidateSummary, String requirementCoverageSummary,
            String unsupportedRequirementSummary) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", question);
        variables.put("candidate_datasets", candidateSummary);
        RenderedPrompt rendered = PromptRegistry.getInstance().render(
                NL2SQLParser.APP_KEY_QUERY_DECOMPOSE, null, instruction, variables);
        String text = rendered.getText();
        if (StringUtils.isNotBlank(requirementCoverageSummary)) {
            String coverageSuffix = PromptRegistry.getInstance()
                    .render("DECOMPOSE_COVERAGE_SUFFIX",
                            Collections.singletonMap("requirements", requirementCoverageSummary))
                    .getText();
            text = text + "\n" + coverageSuffix;
        }
        if (StringUtils.isNotBlank(unsupportedRequirementSummary)) {
            String unsupportedSuffix = PromptRegistry.getInstance()
                    .render("DECOMPOSE_UNSUPPORTED_SUFFIX",
                            Collections.singletonMap("requirements", unsupportedRequirementSummary))
                    .getText();
            text = text + "\n" + unsupportedSuffix;
        }
        rendered.setText(text);
        PromptTraceContext.record(rendered);
        return rendered.toLangChainPrompt();
    }

    /** 汇总意图分析中 UNSUPPORTED 的需求清单文本，避免拆解模型把超范围需求强行塞进现有数据集。 */
    static String buildUnsupportedRequirementSummary(
            IntentDecision.IntentAnalysisResult intentResult) {
        if (intentResult == null || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return "";
        }
        Map<Integer, IntentDecision.Requirement> byId = new HashMap<>();
        for (IntentDecision.Requirement requirement : intentResult.getRequirements()) {
            byId.put(requirement.getId(), requirement);
        }
        StringBuilder summary = new StringBuilder();
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            if (coverage.getState() != IntentDecision.CoverageState.UNSUPPORTED) {
                continue;
            }
            IntentDecision.Requirement requirement = byId.get(coverage.getRequirementId());
            String description = requirement == null
                    ? String.valueOf(coverage.getRequirementId())
                    : resolveRequirementQueryText(requirement);
            summary.append("- ").append(coverage.getRequirementId())
                    .append(": ").append(description).append("\n");
        }
        return summary.toString();
    }

    /** 汇总意图分析中 SUPPORTED 的需求为覆盖清单文本，供拆解 prompt 校验需求覆盖率。 */
    static String buildRequirementCoverageSummary(
            IntentDecision.IntentAnalysisResult intentResult) {
        if (intentResult == null || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return "";
        }
        Map<Integer, IntentDecision.Requirement> byId = new HashMap<>();
        for (IntentDecision.Requirement requirement : intentResult.getRequirements()) {
            byId.put(requirement.getId(), requirement);
        }
        StringBuilder summary = new StringBuilder();
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            if (coverage.getState() != IntentDecision.CoverageState.SUPPORTED) {
                continue;
            }
            IntentDecision.Requirement requirement = byId.get(coverage.getRequirementId());
            String description = requirement == null
                    ? String.valueOf(coverage.getRequirementId())
                    : requirement.getDescription();
            summary.append("- ").append(coverage.getRequirementId())
                    .append(": ").append(description)
                    .append("（候选数据集 ").append(coverage.getSupportedDataSetIds())
                    .append("）\n");
        }
        return summary.toString();
    }

    static String buildCandidateSummary(List<DataSetCandidateInfo> candidates) {
        StringBuilder summary = new StringBuilder();
        for (DataSetCandidateInfo candidate : candidates) {
            DataSetSchema schema = candidate.getDataSetSchema();
            String dataSetName = StringUtils.defaultIfBlank(candidate.getDataSetName(),
                    schema.getDataSet().getName());
            summary.append("dataSetId=").append(candidate.getDataSetId())
                    .append(", name=").append(dataSetName)
                    .append(", score=").append(candidate.getScore());
            if (StringUtils.isNotBlank(schema.getDataSet().getDescription())) {
                summary.append(", description=").append(schema.getDataSet().getDescription());
            }
            summary.append("\nMetrics:");
            deduplicateElementsForSummary(schema.getMetrics())
                    .forEach(element -> appendElement(summary, element));
            summary.append("\nDimensions:");
            deduplicateElementsForSummary(schema.getDimensions())
                    .forEach(element -> appendElement(summary, element));
            summary.append("\n");
        }
        return summary.toString();
    }

    private static List<SchemaElement> deduplicateElementsForSummary(
            Collection<SchemaElement> elements) {
        if (CollectionUtils.isEmpty(elements)) {
            return Collections.emptyList();
        }
        Map<String, SchemaElement> merged = new LinkedHashMap<>();
        elements.stream()
                .filter(Objects::nonNull)
                .filter(e -> StringUtils.isNotBlank(e.getName()))
                .sorted(Comparator.comparing(SchemaElement::getName)
                        .thenComparing(e -> StringUtils.defaultString(e.getBizName())))
                .forEach(element -> {
                    String key = element.getName() + "::"
                            + StringUtils.defaultString(element.getBizName());
                    SchemaElement existing = merged.get(key);
                    if (existing == null) {
                        SchemaElement copy = SchemaElement.builder()
                                .name(element.getName())
                                .bizName(element.getBizName())
                                .description(element.getDescription())
                                .alias(CollectionUtils.isEmpty(element.getAlias())
                                        ? null : new ArrayList<>(new LinkedHashSet<>(element.getAlias())))
                                .build();
                        merged.put(key, copy);
                    } else {
                        if (StringUtils.isBlank(existing.getDescription())
                                && StringUtils.isNotBlank(element.getDescription())) {
                            existing.setDescription(element.getDescription());
                        }
                        if (!CollectionUtils.isEmpty(element.getAlias())) {
                            LinkedHashSet<String> aliases = new LinkedHashSet<>();
                            if (!CollectionUtils.isEmpty(existing.getAlias())) {
                                aliases.addAll(existing.getAlias());
                            }
                            aliases.addAll(element.getAlias());
                            existing.setAlias(new ArrayList<>(aliases));
                        }
                    }
                });
        return new ArrayList<>(merged.values());
    }

    private static void appendElement(StringBuilder summary, SchemaElement element) {
        summary.append(" [").append(element.getName()).append("]");
        if (StringUtils.isNotBlank(element.getBizName())) {
            summary.append(" (").append(element.getBizName()).append(")");
        }
        if (!CollectionUtils.isEmpty(element.getAlias())) {
            summary.append(" alias=").append(String.join(",", element.getAlias()));
        }
        if (StringUtils.isNotBlank(element.getDescription())) {
            summary.append(" - ").append(element.getDescription());
        }
    }

    static void normalizeSubQuestions(List<SubQuestion> subQuestions) {
        if (CollectionUtils.isEmpty(subQuestions)) {
            return;
        }
        for (SubQuestion subQuestion : subQuestions) {
            if (subQuestion == null) {
                continue;
            }
            if (subQuestion.getDependsOn() != null
                    && StringUtils.isNotBlank(subQuestion.getRewrittenQuestion())) {
                subQuestion.setRewrittenQuestion(
                        subQuestion.getRewrittenQuestion()
                                .replace("{{" + subQuestion.getDependsOn() + "}}", "{{slot}}"));
            }
            if (subQuestion.getDependsOn() == null) {
                continue;
            }
            String slot = subQuestion.getDependencySlot();
            if (StringUtils.isBlank(slot)
                    || slot.matches("\\{\\{.*\\}\\}")
                    || slot.matches("\\d+")) {
                SubQuestion upstream = subQuestions.stream()
                        .filter(candidate -> candidate != null
                                && Objects.equals(candidate.getId(),
                                        subQuestion.getDependsOn()))
                        .findFirst()
                        .orElse(null);
                slot = inferDependencySlot(upstream);
            }
            subQuestion.setDependencySlot(slot);
        }
    }

    private static String inferDependencySlot(SubQuestion upstream) {
        if (upstream == null || StringUtils.isBlank(upstream.getRewrittenQuestion())) {
            return null;
        }
        String upstreamQuestion = upstream.getRewrittenQuestion().toLowerCase(Locale.ROOT);
        if (upstreamQuestion.contains("页面") || upstreamQuestion.contains("page")) {
            return "页面";
        }
        if (upstreamQuestion.contains("部门") || upstreamQuestion.contains("department")) {
            return "部门";
        }
        if (upstreamQuestion.contains("用户名") || upstreamQuestion.contains("user_name")
                || upstreamQuestion.contains("username")) {
            return "用户名";
        }
        if (upstreamQuestion.contains("日期") || upstreamQuestion.contains("date")) {
            return "数据日期";
        }
        return null;
    }

    static String validateSubQuestions(List<SubQuestion> subQuestions,
            List<DataSetCandidateInfo> candidates) {
        if (CollectionUtils.isEmpty(subQuestions)
                || subQuestions.size() > NL2SQLParser.MAX_DECOMPOSE_SUBQUESTIONS) {
            return "empty or oversized subquestion list";
        }
        Set<Long> allowedDataSetIds = candidates.stream().map(DataSetCandidateInfo::getDataSetId)
                .collect(Collectors.toSet());
        Set<String> uniqueQuestions = new HashSet<>();
        for (int i = 0; i < subQuestions.size(); i++) {
            SubQuestion subQuestion = subQuestions.get(i);
            if (subQuestion == null || !Objects.equals(subQuestion.getId(), i + 1)
                    || subQuestion.getDataSetId() == null
                    || !allowedDataSetIds.contains(subQuestion.getDataSetId())
                    || StringUtils.isBlank(subQuestion.getRewrittenQuestion())
                    || subQuestion.getRewrittenQuestion().length()
                            > NL2SQLParser.MAX_DECOMPOSE_QUESTION_LENGTH) {
                return "missing, invalid, or unauthorized subquestion fields";
            }
            String deduplicationKey = subQuestion.getDataSetId() + "\n"
                    + subQuestion.getRewrittenQuestion().trim();
            if (!uniqueQuestions.add(deduplicationKey)) {
                return "duplicate subquestion";
            }
            String questionWithoutSlot = subQuestion.getRewrittenQuestion().replace("{{slot}}", "");
            if (questionWithoutSlot.contains("{{") || questionWithoutSlot.contains("}}")) {
                return "invalid dependency placeholder";
            }
            if (subQuestion.getDependsOn() != null) {
                if (subQuestion.getDependsOn() < 1
                        || subQuestion.getDependsOn() >= subQuestion.getId()
                        || StringUtils.isBlank(subQuestion.getDependencySlot())
                        || !subQuestion.getRewrittenQuestion().contains("{{slot}}")) {
                    return "invalid dependency or slot reference";
                }
                SubQuestion upstream = subQuestions.get(subQuestion.getDependsOn() - 1);
                DataSetSchema upstreamSchema = candidates.stream()
                        .filter(candidate -> Objects.equals(candidate.getDataSetId(),
                                upstream.getDataSetId()) && candidate.getDataSetSchema() != null)
                        .map(DataSetCandidateInfo::getDataSetSchema).findFirst().orElse(null);
                DataSetSchema dependentSchema = candidates.stream()
                        .filter(candidate -> Objects.equals(candidate.getDataSetId(),
                                subQuestion.getDataSetId()) && candidate.getDataSetSchema() != null)
                        .map(DataSetCandidateInfo::getDataSetSchema).findFirst().orElse(null);
                if (!hasCompatibleDependency(upstream, upstreamSchema, subQuestion,
                        dependentSchema)) {
                    return "dependency slot does not match the upstream and dependent fields";
                }
            } else if (StringUtils.isNotBlank(subQuestion.getDependencySlot())
                    || subQuestion.getRewrittenQuestion().contains("{{slot}}")) {
                return "slot specified without a dependency";
            }
        }
        return null;
    }

    private static boolean hasCompatibleDependency(SubQuestion upstream, DataSetSchema upstreamSchema,
            SubQuestion dependent, DataSetSchema dependentSchema) {
        List<SchemaElement> upstreamElements = dependencyElements(upstreamSchema);
        List<SchemaElement> dependentElements = dependencyElements(dependentSchema);
        String slot = dependent.getDependencySlot().toLowerCase(Locale.ROOT);
        String upstreamQuestion = upstream.getRewrittenQuestion().toLowerCase(Locale.ROOT);
        String dependentQuestion = dependent.getRewrittenQuestion().toLowerCase(Locale.ROOT);
        for (SchemaElement upstreamElement : upstreamElements) {
            Set<String> upstreamNames = dependencyNames(upstreamElement);
            if (!upstreamNames.contains(slot)
                    || upstreamNames.stream().noneMatch(upstreamQuestion::contains)) {
                continue;
            }
            for (SchemaElement dependentElement : dependentElements) {
                Set<String> dependentNames = dependencyNames(dependentElement);
                if (dependentNames.stream().anyMatch(upstreamNames::contains)
                        && isSlotCompatibleWithDependentQuestion(dependentQuestion,
                                dependentNames, dependentElements)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final Pattern SLOT_BINDING_SUFFIX_PATTERN = Pattern.compile(
            "(?:为|是|等于|=|:|：|\\bis\\b|\\bequals\\b|\\bin\\b)\\s*$");

    private static boolean isSlotCompatibleWithDependentQuestion(String dependentQuestion,
            Set<String> matchingDependentNames, List<SchemaElement> dependentElements) {
        if (matchingDependentNames.stream().anyMatch(dependentQuestion::contains)) {
            return true;
        }
        if (!dependentQuestion.contains("{{slot}}")) {
            return false;
        }
        Set<String> incompatibleFieldNames = new HashSet<>();
        for (SchemaElement element : dependentElements) {
            Set<String> names = dependencyNames(element);
            if (Collections.disjoint(names, matchingDependentNames)) {
                incompatibleFieldNames.addAll(names);
            }
        }
        if (incompatibleFieldNames.isEmpty()) {
            return true;
        }
        int fromIndex = 0;
        while (true) {
            int slotPos = dependentQuestion.indexOf("{{slot}}", fromIndex);
            if (slotPos < 0) {
                break;
            }
            String prefix = dependentQuestion.substring(0, slotPos)
                    .replaceAll("[\\s'\"`‘’“”()（）]+$", "");
            java.util.regex.Matcher matcher = SLOT_BINDING_SUFFIX_PATTERN.matcher(prefix);
            if (matcher.find()) {
                String beforeBinding = prefix.substring(0, matcher.start())
                        .replaceAll("[\\s'\"`‘’“”()（）]+$", "");
                for (String otherName : incompatibleFieldNames) {
                    if (StringUtils.isNotBlank(otherName) && beforeBinding.endsWith(otherName)) {
                        return false;
                    }
                }
            }
            fromIndex = slotPos + "{{slot}}".length();
        }
        return true;
    }

    private static List<SchemaElement> dependencyElements(DataSetSchema schema) {
        List<SchemaElement> elements = new ArrayList<>();
        if (schema != null) {
            if (schema.getDimensions() != null) {
                elements.addAll(schema.getDimensions());
            }
            if (schema.getMetrics() != null) {
                elements.addAll(schema.getMetrics());
            }
        }
        elements.removeIf(Objects::isNull);
        return elements;
    }

    private static Set<String> dependencyNames(SchemaElement element) {
        Set<String> names = new HashSet<>();
        if (StringUtils.isNotBlank(element.getName())) {
            names.add(element.getName().toLowerCase(Locale.ROOT));
        }
        if (StringUtils.isNotBlank(element.getBizName())) {
            names.add(element.getBizName().toLowerCase(Locale.ROOT));
        }
        if (element.getAlias() != null) {
            element.getAlias().stream().filter(StringUtils::isNotBlank)
                    .map(name -> name.toLowerCase(Locale.ROOT)).forEach(names::add);
        }
        return names;
    }

    static String validateChildFilters(QueryFilters filters, DataSetSchema schema) {
        if (filters == null || CollectionUtils.isEmpty(filters.getFilters())) {
            return null;
        }
        List<SchemaElement> elements = new ArrayList<>();
        if (schema != null) {
            if (schema.getMetrics() != null) {
                elements.addAll(schema.getMetrics());
            }
            if (schema.getDimensions() != null) {
                elements.addAll(schema.getDimensions());
            }
        }
        for (QueryFilter filter : filters.getFilters()) {
            if (filter == null || StringUtils.isBlank(filter.getName())
                    || filter.getOperator() == FilterOperatorEnum.SQL_PART
                    || filter.getOperator() == FilterOperatorEnum.EXISTS) {
                return "无法确定筛选条件是否适用于该数据集";
            }
            boolean matched = elements.stream().filter(Objects::nonNull).anyMatch(element ->
                    (filter.getElementID() == null
                            || filter.getElementID().equals(element.getId()))
                    && (StringUtils.equalsIgnoreCase(filter.getName(), element.getName())
                            || StringUtils.equalsIgnoreCase(filter.getName(), element.getBizName())
                            || (element.getAlias() != null && element.getAlias().stream()
                                    .anyMatch(alias -> StringUtils.equalsIgnoreCase(
                                            filter.getName(), alias)))));
            if (!matched) {
                return "筛选条件无法应用于该数据集: " + filter.getName();
            }
        }
        return null;
    }

    static boolean decomposePartialSingleCandidate(NL2SQLParser parser, ParseContext parseContext,
            QueryNLReq queryNLReq, DataSetCandidateInfo singleCandidate,
            ChatLayerService chatLayerService) {
        IntentDecision.IntentAnalysisResult intentResult = parseContext.getIntentResult();
        if (intentResult == null || singleCandidate == null) {
            return false;
        }
        Map<Integer, IntentDecision.RequirementCoverage> coverageById = new HashMap<>();
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            coverageById.put(coverage.getRequirementId(), coverage);
        }
        List<SubQuestion> subQuestions = new ArrayList<>();
        int nextId = 1;
        boolean hasExecutable = false;
        for (IntentDecision.Requirement requirement : intentResult.getRequirements()) {
            String reqQuestion = resolveRequirementQueryText(requirement);
            if (StringUtils.isBlank(reqQuestion)
                    || reqQuestion.length() > NL2SQLParser.MAX_DECOMPOSE_QUESTION_LENGTH) {
                return false;
            }
            IntentDecision.RequirementCoverage coverage = coverageById.get(requirement.getId());
            SubQuestion subQuestion = new SubQuestion();
            subQuestion.setId(nextId++);
            subQuestion.setRewrittenQuestion(reqQuestion);
            subQuestion.setPendingSubQuestions(new ArrayList<>());
            subQuestion.setQueryFilters(queryNLReq.getQueryFilters());
            if (coverage != null
                    && coverage.getState() == IntentDecision.CoverageState.SUPPORTED
                    && coverage.getSupportedDataSetIds() != null
                    && coverage.getSupportedDataSetIds().contains(singleCandidate.getDataSetId())) {
                subQuestion.setDataSetId(singleCandidate.getDataSetId());
                String filterError = parser.validateChildFilters(
                        queryNLReq.getQueryFilters(), singleCandidate.getDataSetSchema());
                if (filterError != null) {
                    subQuestion.setCannotAnswerReason(filterError);
                } else {
                    hasExecutable = true;
                }
            } else {
                subQuestion.setDataSetId(null);
                subQuestion.setCannotAnswerReason(parser.buildUnsupportedReason(requirement, coverage));
            }
            subQuestions.add(subQuestion);
        }
        if (subQuestions.size() < 2 || subQuestions.size() > NL2SQLParser.MAX_DECOMPOSE_SUBQUESTIONS) {
            return false;
        }
        if (!hasExecutable && (queryNLReq.getQueryFilters() == null
                || CollectionUtils.isEmpty(queryNLReq.getQueryFilters().getFilters()))) {
            return false;
        }
        boolean parsed = parser.prepareOrParseSubQuestions(
                parseContext, queryNLReq, subQuestions, chatLayerService);
        if (parsed) {
            parseContext.getResponse().setDecompositionUncertain(intentResult.isUncertain());
            parseContext.setDecompositionWarning(
                    "部分需求超出当前数据范围，已拆解并仅查询可覆盖部分，未覆盖需求见下方说明。");
        }
        return parsed;
    }

    /** 将意图分析确认不支持（UNSUPPORTED）的需求追加为显式不可回答子问题。 */
    static boolean appendUnsupportedSubQuestions(NL2SQLParser parser, List<SubQuestion> subQuestions,
            IntentDecision.IntentAnalysisResult intentResult) {
        if (subQuestions == null || intentResult == null
                || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return false;
        }
        Map<Integer, IntentDecision.Requirement> reqById = new HashMap<>();
        for (IntentDecision.Requirement req : intentResult.getRequirements()) {
            reqById.put(req.getId(), req);
        }
        boolean appended = false;
        int nextId = subQuestions.size() + 1;
        long unsupportedCount = intentResult.getCoverages().stream()
                .filter(coverage -> coverage.getState() == IntentDecision.CoverageState.UNSUPPORTED)
                .count();
        if (subQuestions.size() + unsupportedCount > NL2SQLParser.MAX_DECOMPOSE_SUBQUESTIONS) {
            throw new IllegalStateException("Too many subquestions to preserve unsupported requirements");
        }
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            if (coverage.getState() != IntentDecision.CoverageState.UNSUPPORTED) {
                continue;
            }
            IntentDecision.Requirement req = reqById.get(coverage.getRequirementId());
            String reqQuestion = req != null ? resolveRequirementQueryText(req)
                    : StringUtils.defaultIfBlank(coverage.getDescription(),
                            StringUtils.defaultString(coverage.getSource()));
            if (StringUtils.isBlank(reqQuestion)) {
                throw new IllegalStateException("Unsupported requirement has no description");
            }
            SubQuestion unsupported = new SubQuestion();
            unsupported.setId(nextId++);
            unsupported.setDataSetId(null);
            unsupported.setRewrittenQuestion(reqQuestion);
            unsupported.setPendingSubQuestions(new ArrayList<>());
            unsupported.setCannotAnswerReason(parser.buildUnsupportedReason(req, coverage));
            subQuestions.add(unsupported);
            appended = true;
        }
        return appended;
    }

    static void evaluateMultiRequirementCoverage(NL2SQLParser parser, ParseContext parseContext, QueryNLReq queryNLReq,
            Set<Long> allowedDataSetIds, IntentDecision.IntentAnalysisResult result,
            ChatLayerService chatLayerService) {
        List<IntentDecision.Requirement> requirements = result.getRequirements();
        List<List<DataSetCandidateInfo>> perReqCandidates = new ArrayList<>(requirements.size());
        List<Boolean> perReqRecallFailed = new ArrayList<>(requirements.size());
        Map<Long, DataSetCandidateInfo> mergedCandidatesById = new LinkedHashMap<>();
        SchemaMapInfo mergedMapInfo = new SchemaMapInfo();
        boolean anyRecallFailed = false;
        boolean allNoMatch = true;
        boolean skipEmbedding = queryNLReq.isAgentEnabled();

        Executor executor = resolvePlannerExecutor();
        int maxConcurrency = resolveSubQuestionMaxConcurrency();
        List<Supplier<MapResp>> tasks = new ArrayList<>(requirements.size());
        for (IntentDecision.Requirement requirement : requirements) {
            String reqQueryText = resolveRequirementQueryText(requirement);
            QueryNLReq reqQuery = parser.copyQueryRequest(queryNLReq);
            reqQuery.setQueryText(reqQueryText);
            reqQuery.setSkipEmbeddingMapper(skipEmbedding);
            tasks.add(() -> chatLayerService.map(reqQuery));
        }

        List<MapResp> mapResponses = runWithConcurrency(tasks, executor, maxConcurrency);

        for (int i = 0; i < requirements.size(); i++) {
            MapResp reqMapResp = mapResponses.get(i);
            List<DataSetCandidateInfo> rawCandidates =
                    reqMapResp == null || reqMapResp.getDataSetCandidates() == null
                            ? Collections.emptyList()
                            : reqMapResp.getDataSetCandidates();
            boolean reqRecallFailed = reqMapResp == null || reqMapResp.isDataSetRecallFailed();
            boolean reqNoMatch = !reqRecallFailed
                    && (reqMapResp.isNoMatchingDataSet() || rawCandidates.isEmpty());
            List<DataSetCandidateInfo> filtered = rawCandidates.stream()
                    .filter(candidate -> candidate != null && candidate.getDataSetId() != null
                            && (CollectionUtils.isEmpty(allowedDataSetIds)
                                    || allowedDataSetIds.contains(candidate.getDataSetId()))
                            && candidate.getDataSetSchema() != null
                            && candidate.getDataSetSchema().getDataSet() != null)
                    .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                            .thenComparing(DataSetCandidateInfo::getDataSetId))
                    .collect(Collectors.toList());
            if (!rawCandidates.isEmpty() && filtered.isEmpty()) {
                // 召回结果全部位于授权范围外：不得据此判为 OUT_OF_SCOPE，按不确定处理
                reqRecallFailed = true;
                reqNoMatch = false;
            }
            perReqCandidates.add(filtered);
            perReqRecallFailed.add(reqRecallFailed);
            anyRecallFailed |= reqRecallFailed;
            allNoMatch &= reqNoMatch;

            for (DataSetCandidateInfo candidate : filtered) {
                mergeCandidateSnapshot(mergedCandidatesById, candidate);
                if (reqMapResp != null && reqMapResp.getMapInfo() != null) {
                    List<SchemaElementMatch> mapped = reqMapResp.getMapInfo()
                            .getMatchedElements(candidate.getDataSetId());
                    if (CollectionUtils.isNotEmpty(mapped)) {
                        mergeMatchedElements(mergedMapInfo, candidate.getDataSetId(), mapped);
                    }
                }
            }
        }

        List<DataSetCandidateInfo> mergedCandidates = mergedCandidatesById.values().stream()
                .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                        .thenComparing(DataSetCandidateInfo::getDataSetId))
                .collect(Collectors.toList());
        MapResp mergedMapResp = new MapResp(
                queryNLReq.getQueryText(), mergedMapInfo, mergedCandidates);
        mergedMapResp.setDataSetRecallFailed(mergedCandidates.isEmpty() && anyRecallFailed);
        mergedMapResp.setNoMatchingDataSet(
                mergedCandidates.isEmpty() && !anyRecallFailed && allNoMatch);
        mergedMapResp.setLightweightRouting(skipEmbedding);
        parseContext.cacheIntentMap(mergedMapResp, queryNLReq.getQueryText(), allowedDataSetIds);
        result.setUncertain(result.isUncertain() || anyRecallFailed);

        boolean multiDataSetScope = mergedCandidates.size() > 1;
        List<IntentDecision.RequirementCoverage> coverages = new ArrayList<>(requirements.size());
        for (int i = 0; i < requirements.size(); i++) {
            coverages.add(judgeSingleRequirementCoverage(
                    requirements.get(i), perReqCandidates.get(i),
                    perReqRecallFailed.get(i), multiDataSetScope));
        }
        result.setCoverages(coverages);
    }

    public static int resolveSubQuestionMaxConcurrency() {
        try {
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            if (parserConfig != null) {
                String value = parserConfig.getParameterValue(
                        ParserConfig.SUBQUESTION_MAX_CONCURRENCY);
                if (StringUtils.isNotBlank(value)) {
                    int parsed = Integer.parseInt(value.trim());
                    if (parsed > 0) {
                        return parsed;
                    }
                    LOGGER.warn("Invalid {} value: {}, fallback to default {}",
                            ParserConfig.SUBQUESTION_MAX_CONCURRENCY.getName(), value,
                            DEFAULT_SUBQUESTION_MAX_CONCURRENCY);
                }
            }
        } catch (NumberFormatException e) {
            LOGGER.warn("Failed to parse {}, fallback to default {}",
                    ParserConfig.SUBQUESTION_MAX_CONCURRENCY.getName(),
                    DEFAULT_SUBQUESTION_MAX_CONCURRENCY, e);
        } catch (Exception e) {
            LOGGER.debug("ParserConfig unavailable when resolving {}, fallback to default {}",
                    ParserConfig.SUBQUESTION_MAX_CONCURRENCY.getName(),
                    DEFAULT_SUBQUESTION_MAX_CONCURRENCY, e);
        }
        return DEFAULT_SUBQUESTION_MAX_CONCURRENCY;
    }

    @SuppressWarnings("unchecked")
    static <T> List<T> runWithConcurrency(List<Supplier<T>> tasks, Executor executor,
            int maxConcurrency) {
        if (CollectionUtils.isEmpty(tasks)) {
            return Collections.emptyList();
        }
        int effectiveConcurrency = Math.max(1, maxConcurrency);
        if (effectiveConcurrency == 1 || tasks.size() <= 1 || executor == null) {
            List<T> results = new ArrayList<>(tasks.size());
            for (Supplier<T> task : tasks) {
                results.add(task.get());
            }
            return results;
        }
        int workerCount = Math.min(effectiveConcurrency, tasks.size());
        Object[] resultArray = new Object[tasks.size()];
        AtomicInteger nextIndex = new AtomicInteger(0);
        AtomicReference<RuntimeException> firstFailure = new AtomicReference<>();
        List<CompletableFuture<Void>> workers = new ArrayList<>(workerCount);
        for (int w = 0; w < workerCount; w++) {
            workers.add(CompletableFuture.runAsync(withMdc(() -> {
                while (firstFailure.get() == null) {
                    int idx = nextIndex.getAndIncrement();
                    if (idx >= tasks.size()) {
                        break;
                    }
                    try {
                        resultArray[idx] = tasks.get(idx).get();
                    } catch (RuntimeException ex) {
                        firstFailure.compareAndSet(null, ex);
                        break;
                    }
                }
            }), executor));
        }
        CompletableFuture.allOf(workers.toArray(new CompletableFuture[0])).join();
        if (firstFailure.get() != null) {
            throw firstFailure.get();
        }
        List<T> results = new ArrayList<>(tasks.size());
        for (Object item : resultArray) {
            results.add((T) item);
        }
        return results;
    }

    static Runnable withMdc(Runnable runnable) {
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        Runnable scopedRunnable = PromptScopeContext.wrap(runnable);
        return () -> {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            if (callerMdc != null) {
                MDC.setContextMap(callerMdc);
            } else {
                MDC.clear();
            }
            try {
                scopedRunnable.run();
            } finally {
                if (previousMdc != null) {
                    MDC.setContextMap(previousMdc);
                } else {
                    MDC.clear();
                }
            }
        };
    }

    static Executor resolvePlannerExecutor() {
        try {
            Executor executor = ContextUtils.getBean("plannerExecutor", Executor.class);
            if (executor != null) {
                return PromptScopeContext.wrap(executor);
            }
        } catch (Exception e) {
            LOGGER.debug("plannerExecutor bean unavailable, falling back to direct execution");
        }
        return Runnable::run;
    }

    static <T> Supplier<T> withMdc(Supplier<T> supplier) {
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        Supplier<T> scopedSupplier = PromptScopeContext.wrap(supplier);
        return () -> {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            if (callerMdc != null) {
                MDC.setContextMap(callerMdc);
            } else {
                MDC.clear();
            }
            try {
                return scopedSupplier.get();
            } finally {
                if (previousMdc != null) {
                    MDC.setContextMap(previousMdc);
                } else {
                    MDC.clear();
                }
            }
        };
    }

    private static void mergeCandidateSnapshot(Map<Long, DataSetCandidateInfo> target,
            DataSetCandidateInfo incoming) {
        DataSetCandidateInfo existing = target.get(incoming.getDataSetId());
        if (existing == null) {
            DataSetCandidateInfo copy = new DataSetCandidateInfo();
            copy.setDataSetId(incoming.getDataSetId());
            copy.setDataSetName(incoming.getDataSetName());
            copy.setScore(incoming.getScore());
            copy.setFallback(incoming.isFallback());
            copy.setDataSetSchema(incoming.getDataSetSchema());
            if (CollectionUtils.isNotEmpty(incoming.getElementMatches())) {
                copy.setElementMatches(new ArrayList<>(incoming.getElementMatches()));
            }
            target.put(incoming.getDataSetId(), copy);
            return;
        }
        boolean incomingBetter = (existing.isFallback() && !incoming.isFallback())
                || (existing.isFallback() == incoming.isFallback()
                        && incoming.getScore() > existing.getScore());
        if (incomingBetter) {
            existing.setScore(incoming.getScore());
            existing.setFallback(incoming.isFallback());
            if (StringUtils.isNotBlank(incoming.getDataSetName())) {
                existing.setDataSetName(incoming.getDataSetName());
            }
            if (incoming.getDataSetSchema() != null) {
                existing.setDataSetSchema(incoming.getDataSetSchema());
            }
        }
        if (CollectionUtils.isNotEmpty(incoming.getElementMatches())) {
            List<SchemaElementMatch> merged = new ArrayList<>(existing.getElementMatches());
            appendUniqueMatches(merged, incoming.getElementMatches());
            existing.setElementMatches(merged);
        }
    }

    private static void mergeMatchedElements(SchemaMapInfo target, Long dataSetId,
            List<SchemaElementMatch> incoming) {
        List<SchemaElementMatch> current = target.getMatchedElements(dataSetId);
        List<SchemaElementMatch> merged = CollectionUtils.isEmpty(current)
                ? new ArrayList<>() : new ArrayList<>(current);
        appendUniqueMatches(merged, incoming);
        target.setMatchedElements(dataSetId, merged);
    }

    private static void appendUniqueMatches(List<SchemaElementMatch> target,
            List<SchemaElementMatch> incoming) {
        Set<String> seen = target.stream()
                .map(QueryPlanner::matchKey)
                .collect(Collectors.toSet());
        for (SchemaElementMatch match : incoming) {
            if (match != null && seen.add(matchKey(match))) {
                target.add(match);
            }
        }
    }

    private static String matchKey(SchemaElementMatch match) {
        if (match == null || match.getElement() == null) {
            return String.valueOf(match);
        }
        return match.getElement().getType() + ":" + match.getElement().getId()
                + ":" + StringUtils.defaultString(match.getWord());
    }

    private static boolean hasValidModelConfig(ChatModelConfig modelConfig) {
        return modelConfig != null
                && StringUtils.isNotBlank(modelConfig.getProvider())
                && StringUtils.isNotBlank(modelConfig.getBaseUrl())
                && StringUtils.isNotBlank(modelConfig.getModelName());
    }

    static ChatModelConfig boundedModelConfig(ChatModelConfig source, long maxTimeoutSeconds) {
        if (source == null || source.getTimeOut() == null || source.getTimeOut() <= 0) {
            return null;
        }
        ChatModelConfig bounded = new ChatModelConfig();
        BeanUtils.copyProperties(source, bounded);
        bounded.setTimeOut(Math.min(source.getTimeOut(), maxTimeoutSeconds));
        Integer retries = source.getMaxRetries();
        bounded.setMaxRetries(retries == null || retries <= 0
                ? NL2SQLParser.MAX_PLANNER_ATTEMPTS
                : Math.min(retries, NL2SQLParser.MAX_PLANNER_ATTEMPTS));
        return bounded;
    }

    static long resolveIntentAnalysisTimeoutSeconds() {
        try {
            ParserConfig parserConfig = ContextUtils.getBean(ParserConfig.class);
            if (parserConfig != null) {
                String value = parserConfig.getParameterValue(
                        ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS);
                if (StringUtils.isNotBlank(value)) {
                    long parsed = Long.parseLong(value.trim());
                    if (parsed > 0) {
                        return parsed;
                    }
                    LOGGER.warn("Invalid {} value: {}, fallback to default {}s",
                            ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS.getName(), value,
                            NL2SQLParser.MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS);
                }
            }
        } catch (NumberFormatException e) {
            LOGGER.warn("Failed to parse {}, fallback to default {}s",
                    ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS.getName(),
                    NL2SQLParser.MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS, e);
        } catch (Exception e) {
            LOGGER.debug("ParserConfig unavailable when resolving {}, fallback to default {}s",
                    ParserConfig.INTENT_ANALYSIS_TIMEOUT_SECONDS.getName(),
                    NL2SQLParser.MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS, e);
        }
        return NL2SQLParser.MAX_INTENT_ANALYSIS_TIMEOUT_SECONDS;
    }

    private static void attachSingleMatchedParse(ParseContext parseContext, MapResp mapResp,
            DataSetCandidateInfo singleCandidate) {
        List<SchemaElementMatch> matchedElements = mapResp.getMapInfo() != null
                ? mapResp.getMapInfo().getMatchedElements(singleCandidate.getDataSetId())
                : null;
        if (CollectionUtils.isEmpty(matchedElements)) {
            matchedElements = singleCandidate.getElementMatches();
        }
        if (CollectionUtils.isNotEmpty(matchedElements)) {
            SemanticParseInfo matchedParse = new SemanticParseInfo();
            matchedParse.setDataSet(singleCandidate.getDataSetSchema().getDataSet());
            matchedParse.setElementMatches(new ArrayList<>(matchedElements));
            matchedParse.setScore(singleCandidate.getScore());
            parseContext.setDecomposeMatchedParse(matchedParse);
        }
    }

    static boolean checkDecomposeNecessity(NL2SQLParser parser, ParseContext parseContext, ChatApp decomposeApp,
            ChatModelConfig modelConfig, String question, List<DataSetCandidateInfo> candidates) {
        String necessityPrompt = null;
        Map<String, ChatApp> appConfig = parseContext.getAgent().getChatAppConfig();
        if (appConfig != null) {
            ChatApp necessityApp = appConfig.get(NL2SQLParser.APP_KEY_DECOMPOSE_NECESSITY);
            if (necessityApp != null && necessityApp.isEnable()
                    && StringUtils.isNotBlank(necessityApp.getPrompt())) {
                necessityPrompt = necessityApp.getPrompt();
            }
            if (necessityApp != null && necessityApp.isEnable()
                    && necessityApp.getChatModelId() != null) {
                modelConfig = necessityApp.getChatModelConfig();
                if (!hasValidModelConfig(modelConfig)) {
                    LOGGER.warn("QUERY_DECOMPOSE necessity model configuration is incomplete");
                    return true;
                }
            }
        }
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", question);
        variables.put("candidate_datasets", parser.buildCandidateSummary(candidates));
        Prompt prompt = PromptRegistry.getInstance()
                .render(NL2SQLParser.APP_KEY_DECOMPOSE_NECESSITY, null, necessityPrompt, variables)
                .toLangChainPrompt();
        if (prompt.text().length() > NL2SQLParser.MAX_DECOMPOSE_NECESSITY_PROMPT_LENGTH) {
            LOGGER.warn("QUERY_DECOMPOSE necessity prompt too long ({}), proceed to plan",
                    prompt.text().length());
            return true;
        }
        ChatModelConfig boundedModelConfig = boundedModelConfig(
                modelConfig, resolveIntentAnalysisTimeoutSeconds());
        if (boundedModelConfig == null) {
            LOGGER.warn("QUERY_DECOMPOSE necessity model timeout is missing, proceed to plan");
            return true;
        }
        ChatLanguageModel model = ModelProvider.getChatModel(boundedModelConfig);
        long startTime = System.currentTimeMillis();
        Response<AiMessage> response = model.generate(prompt.toUserMessage());
        String output = response == null || response.content() == null
                ? null : response.content().text();
        KeyPipelineLogUtils.logTimedCall(PLANNER_LOG,
                isPlannerEnabled(parseContext.getAgent())
                        ? "QUERY_PLANNER:NECESSITY" : "QUERY_DECOMPOSE_NECESSITY",
                question, prompt.text(), output, startTime);
        Boolean need = parseNecessityDecision(output);
        if (Boolean.FALSE.equals(need)) {
            if (candidates != null && candidates.size() > 1 && hasMultipleQuestions(question)) {
                LOGGER.info("QUERY_DECOMPOSE necessity decision ignored: multiple question segments");
                return true;
            }
            LOGGER.info("QUERY_DECOMPOSE skipped by necessity decision: {}", output);
            return false;
        }
        if (need == null) {
            LOGGER.warn("QUERY_DECOMPOSE necessity output unparsable, proceed to plan: {}", output);
        }
        return true;
    }

    static boolean shouldShortCircuitNecessity(String question,
            IntentDecision.IntentAnalysisResult intentResult) {
        if (StringUtils.isNotBlank(question) && hasMultipleQuestions(question)) {
            return true;
        }
        if (intentResult == null || intentResult.isUncertain()
                || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return false;
        }
        List<Set<Long>> supportedSets = intentResult.getCoverages().stream()
                .filter(coverage -> coverage != null
                        && coverage.getState() == IntentDecision.CoverageState.SUPPORTED
                        && CollectionUtils.isNotEmpty(coverage.getSupportedDataSetIds()))
                .map(coverage -> new HashSet<>(coverage.getSupportedDataSetIds()))
                .collect(Collectors.toList());
        if (supportedSets.size() < 2) {
            return false;
        }
        Set<Long> intersection = new HashSet<>(supportedSets.get(0));
        for (int i = 1; i < supportedSets.size(); i++) {
            intersection.retainAll(supportedSets.get(i));
            if (intersection.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMultipleQuestions(String question) {
        int segments = 0;
        String withoutUrls = URL_PATTERN.matcher(question).replaceAll(" ");
        for (String segment : withoutUrls.split("[?？]+")) {
            if (segment.codePoints().anyMatch(Character::isLetterOrDigit) && ++segments > 1) {
                return true;
            }
        }
        return false;
    }

    static boolean executeDecomposition(NL2SQLParser parser, ParseContext parseContext) {
        String skipReason = parser.decomposeSkipReason(parseContext);
        if (skipReason != null) {
            LOGGER.info("QUERY_DECOMPOSE skipped: {}", skipReason);
            return false;
        }
        if (parseContext.isPlanUncertain() || parseContext.isNoMatchingDataSet()
                || (parseContext.getIntentResult() != null
                && parseContext.getIntentResult().isBlocked())) {
            return false;
        }
        parseContext.setDecompositionWarning(
                "多数据集拆解未完成，已使用原有解析；请确认结果是否覆盖完整问题。");

        ChatApp decomposeApp = resolveStepApp(parseContext.getAgent(), NL2SQLParser.APP_KEY_QUERY_DECOMPOSE);
        ChatModelConfig modelConfig = decomposeApp.getChatModelConfig();
        if (decomposeApp.getChatModelId() == null || !hasValidModelConfig(modelConfig)) {
            LOGGER.warn("QUERY_DECOMPOSE skipped: enabled app has incomplete model configuration");
            return false;
        }

        QueryNLReq queryNLReq = QueryReqConverter.buildDecomposeQueryNLReq(parseContext);
        Set<Long> allowedDataSetIds = queryNLReq.getDataSetIds();
        if (!isPlannerEnabled(parseContext.getAgent())
                && !CollectionUtils.isEmpty(allowedDataSetIds) && allowedDataSetIds.size() < 2) {
            parseContext.setDecompositionWarning(null);
            LOGGER.info("QUERY_DECOMPOSE skipped: agent has fewer than two allowed datasets");
            return false;
        }

        try {
            if (!parseContext.isSkipRewriteMultiTurn()) {
                try {
                    parser.rewriteMultiTurn(parseContext, queryNLReq);
                    if (StringUtils.isNotBlank(queryNLReq.getQueryText())
                            && !StringUtils.equals(queryNLReq.getQueryText(),
                                    parseContext.getRequest().getQueryText())) {
                        parseContext.setRewrittenQueryText(queryNLReq.getQueryText());
                    }
                } finally {
                    parseContext.setSkipRewriteMultiTurn(true);
                }
            }
            if (StringUtils.isBlank(queryNLReq.getQueryText())
                    || queryNLReq.getQueryText().length() > NL2SQLParser.MAX_DECOMPOSE_QUESTION_LENGTH) {
                LOGGER.warn("QUERY_DECOMPOSE skipped: question is empty or exceeds the input limit");
                return false;
            }

            ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
            MapResp mapResp;
            if (parseContext.matchesIntentMapCache(queryNLReq.getQueryText(), allowedDataSetIds)) {
                mapResp = parseContext.getIntentMapResp();
                LOGGER.info("QUERY_DECOMPOSE reusing INTENT_ANALYSIS mapping result");
            } else {
                mapResp = chatLayerService.map(queryNLReq);
            }
            List<DataSetCandidateInfo> rawCandidates = mapResp.getDataSetCandidates() == null
                    ? Collections.emptyList() : mapResp.getDataSetCandidates();
            boolean genuinelyNoMatch = !mapResp.isDataSetRecallFailed()
                    && (mapResp.isNoMatchingDataSet() || rawCandidates.isEmpty());
            if (genuinelyNoMatch) {
                LOGGER.info("QUERY_DECOMPOSE skipped: genuine no-matching-dataset "
                                + "(noMatchingDataSet={}, rawCandidatesEmpty={})",
                        mapResp.isNoMatchingDataSet(), rawCandidates.isEmpty());
                if (parser.shouldRejectNoMatchingDataset(parseContext.getAgent())) {
                    return parser.applyOutOfScopeRejection(parseContext);
                }
                LOGGER.warn("QUERY_DECOMPOSE found no matching dataset but rejection is "
                        + "disabled; skipping redundant legacy dataset routing");
                parseContext.setNoMatchingDataSet(true);
                return false;
            }
            List<DataSetCandidateInfo> candidates = rawCandidates.stream()
                    .filter(candidate -> candidate != null && candidate.getDataSetId() != null
                            && (CollectionUtils.isEmpty(allowedDataSetIds)
                            || allowedDataSetIds.contains(candidate.getDataSetId()))
                            && candidate.getDataSetSchema() != null
                            && candidate.getDataSetSchema().getDataSet() != null)
                    .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                            .thenComparing(DataSetCandidateInfo::getDataSetId))
                    .collect(Collectors.toList());
            LOGGER.info("QUERY_DECOMPOSE mapping result: dataSetIds={}, allowedDataSetIds={}",
                    candidates.stream().map(DataSetCandidateInfo::getDataSetId)
                            .collect(Collectors.toList()),
                    allowedDataSetIds);
            boolean partialUnsupportedIntent = parser.hasPartialUnsupportedIntent(parseContext);
            boolean singleNeedsPlan = false;
            if (candidates.size() < 2) {
                if (candidates.size() == 1 && !candidates.get(0).isFallback()
                        && partialUnsupportedIntent) {
                    LOGGER.info("QUERY_DECOMPOSE proceeding with single-dataset partial intent "
                            + "decomposition (dataSetId={})", candidates.get(0).getDataSetId());
                    if (parser.decomposePartialSingleCandidate(parseContext, queryNLReq,
                            candidates.get(0), chatLayerService)) {
                        return true;
                    }
                    attachSingleMatchedParse(parseContext, mapResp, candidates.get(0));
                    LOGGER.warn("QUERY_DECOMPOSE single-dataset partial intent decomposition "
                            + "did not complete; falling back with warning");
                    return false;
                }
                if (partialUnsupportedIntent) {
                    LOGGER.info("QUERY_DECOMPOSE skipped: partial intent has no usable single "
                            + "non-fallback candidate (candidateCount={})", candidates.size());
                    return false;
                }
                LOGGER.info("QUERY_DECOMPOSE skipped: candidate count {} is outside supported range",
                        candidates.size());
                if (!candidates.isEmpty() && !candidates.get(0).isFallback()) {
                    attachSingleMatchedParse(parseContext, mapResp, candidates.get(0));
                    singleNeedsPlan = parser.checkDecomposeNecessity(parseContext, decomposeApp,
                            modelConfig, queryNLReq.getQueryText(), candidates);
                    if (!singleNeedsPlan) {
                        parseContext.setSingleStep(true);
                        parseContext.setDecompositionWarning(null);
                    }
                }
                if (!isPlannerEnabled(parseContext.getAgent()) || !singleNeedsPlan
                        || candidates.size() != 1) {
                    return false;
                }
            }
            if (candidates.size() > NL2SQLParser.MAX_DECOMPOSE_DATASETS) {
                LOGGER.info("QUERY_DECOMPOSE skipped: candidate count {} is outside supported range",
                        candidates.size());
                return false;
            }

            // 第一步：判断必要性。仅在确实跨数据集 / 多步推理时才放行进入拆解计划，避免简单问题白走一轮 LLM。
            boolean necessityShortCircuited = !singleNeedsPlan && !partialUnsupportedIntent
                    && shouldShortCircuitNecessity(queryNLReq.getQueryText(),
                            parseContext.getIntentResult());
            if (necessityShortCircuited) {
                LOGGER.info("QUERY_DECOMPOSE necessity short-circuited: multiple questions or "
                        + "disjoint requirement datasets");
            } else if (!singleNeedsPlan && !partialUnsupportedIntent
                    && !parser.checkDecomposeNecessity(parseContext, decomposeApp, modelConfig,
                            queryNLReq.getQueryText(), candidates)) {
                // 必要性判定明确“无需拆解”，属干净回退，清除“拆解未完成”提示以免误导用户
                parseContext.setSingleStep(true);
                parseContext.setDecompositionWarning(null);
                return false;
            }
            // 第二步：计划。生成拆解 Prompt 并让 LLM 产出子问题方案。
            String candidateSummary = parser.buildCandidateSummary(candidates);
            String requirementCoverageSummary = parser.buildRequirementCoverageSummary(
                    parseContext.getIntentResult());
            String unsupportedRequirementSummary = parser.buildUnsupportedRequirementSummary(
                    parseContext.getIntentResult());
            Prompt prompt = parser.buildDecomposePrompt(decomposeApp.getPrompt(),
                    queryNLReq.getQueryText(), candidateSummary,
                    requirementCoverageSummary, unsupportedRequirementSummary);
            if (prompt.text().length() > NL2SQLParser.MAX_DECOMPOSE_PROMPT_LENGTH) {
                LOGGER.warn("QUERY_DECOMPOSE skipped: prompt exceeds the input limit");
                return false;
            }
            ChatModelConfig boundedModelConfig = boundedModelConfig(
                    modelConfig, NL2SQLParser.MAX_DECOMPOSE_TIMEOUT_SECONDS);
            if (boundedModelConfig == null) {
                LOGGER.warn("QUERY_DECOMPOSE skipped: model timeout is missing or invalid");
                return false;
            }
            ChatLanguageModel model = ModelProvider.getChatModel(boundedModelConfig);
            long startTime = System.currentTimeMillis();
            Response<AiMessage> response = model.generate(prompt.toUserMessage());
            String output = response == null || response.content() == null
                    ? null : response.content().text();
            KeyPipelineLogUtils.logTimedCall(PLANNER_LOG,
                    isPlannerEnabled(parseContext.getAgent())
                            ? "QUERY_PLANNER:DECOMPOSE" : "QUERY_DECOMPOSE",
                    queryNLReq.getQueryText(), prompt.text(), output, startTime);
            if (output == null || output.length() > NL2SQLParser.MAX_DECOMPOSE_PROMPT_LENGTH) {
                LOGGER.warn("QUERY_DECOMPOSE rejected model output because it is empty or oversized");
                return false;
            }
            List<SubQuestion> subQuestions = JSON.parseArray(output, SubQuestion.class);
            parser.normalizeSubQuestions(subQuestions);
            LOGGER.info("QUERY_DECOMPOSE model result count={}",
                    subQuestions == null ? 0 : subQuestions.size());
            String validationError = parser.validateSubQuestions(subQuestions, candidates);
            if (validationError != null) {
                LOGGER.warn("QUERY_DECOMPOSE rejected model output: {}", validationError);
                return false;
            }
            for (SubQuestion subQuestion : subQuestions) {
                subQuestion.setPendingSubQuestions(new ArrayList<>());
                subQuestion.setQueryFilters(queryNLReq.getQueryFilters());
                DataSetSchema schema = candidates.stream()
                        .filter(candidate -> candidate.getDataSetId().equals(subQuestion.getDataSetId()))
                        .map(DataSetCandidateInfo::getDataSetSchema).findFirst().orElse(null);
                String filterError = parser.validateChildFilters(queryNLReq.getQueryFilters(), schema);
                if (filterError != null) {
                    subQuestion.setCannotAnswerReason(filterError);
                }
            }
            linkDependentSubQuestions(subQuestions);
            boolean appendedUnsupported = partialUnsupportedIntent
                    && parser.appendUnsupportedSubQuestions(subQuestions, parseContext.getIntentResult());

            if (!appendedUnsupported && candidates.size() == 1 && subQuestions.size() == 1
                    && subQuestions.get(0).getDependsOn() == null
                    && StringUtils.isBlank(subQuestions.get(0).getCannotAnswerReason())) {
                LOGGER.info("QUERY_DECOMPOSE collapsed single-dataset single-subquestion back to "
                        + "SINGLE_STEP (dataSetId={})", candidates.get(0).getDataSetId());
                parseContext.setSingleStep(true);
                parseContext.getResponse().setDecompositionUncertain(false);
                parseContext.setDecompositionWarning(null);
                return false;
            }

            boolean parsed = parser.prepareOrParseSubQuestions(parseContext, queryNLReq,
                    subQuestions, chatLayerService);
            if (parsed) {
                if (appendedUnsupported) {
                    boolean uncertain = parseContext.getIntentResult() != null
                            && parseContext.getIntentResult().isUncertain();
                    parseContext.getResponse().setDecompositionUncertain(uncertain);
                    parseContext.setDecompositionWarning(
                            "部分需求超出当前数据范围，已拆解并仅查询可覆盖部分，未覆盖需求见下方说明。");
                } else {
                    boolean uncertain = subQuestions.size() == 1;
                    parseContext.getResponse().setDecompositionUncertain(uncertain);
                    parseContext.setDecompositionWarning(uncertain
                            ? "仅识别出一个子问题，无法确认是否覆盖完整问题，请核对结果。"
                            : null);
                }
            }
            return parsed;
        } catch (Exception e) {
            LOGGER.warn("QUERY_DECOMPOSE failed; falling back to the existing parser path", e);
            return false;
        }
    }

    static boolean executeIntentAnalysis(NL2SQLParser parser, ParseContext parseContext) {
        String skipReason = parser.intentSkipReason(parseContext);
        if (skipReason != null) {
            LOGGER.info("INTENT_ANALYSIS skipped: {}", skipReason);
            return false;
        }
        ChatApp intentApp = resolveStepApp(parseContext.getAgent(), NL2SQLParser.APP_KEY_INTENT_ANALYSIS);
        ChatModelConfig modelConfig = intentApp.getChatModelConfig();
        if (intentApp.getChatModelId() == null || !hasValidModelConfig(modelConfig)) {
            LOGGER.warn("INTENT_ANALYSIS skipped: enabled app has incomplete model configuration");
            parser.markIntentUncertain(parseContext);
            return false;
        }
        QueryNLReq queryNLReq = QueryReqConverter.buildDecomposeQueryNLReq(parseContext);
        Set<Long> allowedDataSetIds = queryNLReq.getDataSetIds();
        String question = StringUtils.defaultIfBlank(
                parseContext.resolveEffectiveQueryText(), "");

        try {
            if (StringUtils.isBlank(question)
                    || question.length() > NL2SQLParser.MAX_INTENT_ANALYSIS_PROMPT_LENGTH) {
                LOGGER.warn("INTENT_ANALYSIS skipped: question is empty or exceeds the input limit");
                parser.markIntentUncertain(parseContext);
                return false;
            }

            String instruction = intentApp.getPrompt();
            ChatModelConfig boundedModelConfig = boundedModelConfig(
                    modelConfig, resolveIntentAnalysisTimeoutSeconds());
            if (boundedModelConfig == null) {
                LOGGER.warn("INTENT_ANALYSIS skipped: model timeout is missing or invalid");
                parser.markIntentUncertain(parseContext);
                return false;
            }
            ChatLanguageModel model = ModelProvider.getChatModel(boundedModelConfig);
            String intentLogTag = isPlannerEnabled(parseContext.getAgent())
                    ? "QUERY_PLANNER:INTENT" : "INTENT_ANALYSIS";
            IntentDecision.IntentAnalysisResult result = parser.analyzeIntent(model, instruction,
                    question, intentLogTag);
            if (result.getIntent() != IntentDecision.IntentType.NON_DATA_QUERY
                    && !parseContext.isSkipRewriteMultiTurn()) {
                String rewritten = parser.rewriteMultiTurnIfNeeded(parseContext, queryNLReq);
                // 已尝试的改写不能在普通解析或拆解回退时再次执行。
                parseContext.setSkipRewriteMultiTurn(true);
                if (StringUtils.isNotBlank(rewritten)
                        && !StringUtils.equals(rewritten, question)) {
                    parseContext.setRewrittenQueryText(rewritten);
                    queryNLReq.setQueryText(rewritten);
                    parseContext.clearIntentMapCache();
                    question = rewritten;
                    result = parser.analyzeIntent(model, instruction, question, intentLogTag);
                }
            } else {
                String skipMsg = result.getIntent() == IntentDecision.IntentType.NON_DATA_QUERY
                        ? "意图为 NON_DATA_QUERY，跳过多轮改写"
                        : "本轮已处理或标记跳过多轮改写";
                PipelineTrace.span("PLANNING", "MultiTurnRewrite", "RULE", () -> {
                    PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
                    PipelineTrace.summary(skipMsg);
                });
            }
            if (result.getIntent() == IntentDecision.IntentType.DATA_QUERY
                    && CollectionUtils.isNotEmpty(result.getRequirements())) {
                List<IntentDecision.Requirement> requirements = result.getRequirements();
                if (requirements.size() > NL2SQLParser.MAX_DECOMPOSE_SUBQUESTIONS) {
                    result.setUncertain(true);
                } else {
                    ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
                    if (requirements.size() > 1) {
                        parser.evaluateMultiRequirementCoverage(parseContext, queryNLReq,
                                allowedDataSetIds, result, chatLayerService);
                    } else {
                        MapResp mapResp = parseContext.matchesIntentMapCache(
                                question, allowedDataSetIds)
                                ? parseContext.getIntentMapResp() : null;
                        if (mapResp == null) {
                            mapResp = chatLayerService.map(queryNLReq);
                        }
                        parseContext.cacheIntentMap(mapResp, queryNLReq.getQueryText(),
                                allowedDataSetIds);
                        List<DataSetCandidateInfo> candidates =
                                filterCoverageCandidates(mapResp.getDataSetCandidates(),
                                        allowedDataSetIds, mapResp.isDataSetRecallFailed(), result);
                        result.setCoverages(judgeCoverage(requirements,
                                candidates, mapResp.isDataSetRecallFailed(), allowedDataSetIds));
                    }
                    result.setUncertain(result.isUncertain()
                            || result.getCoverages().stream()
                                    .anyMatch(coverage -> coverage.getState()
                                            == IntentDecision.CoverageState.UNCERTAIN));
                }
            }
            parseContext.setIntentResult(result);
            IntentDecision.BizStatus bizStatus = toBizStatus(result);
            boolean intercept = parser.isIntentInterceptForAgent(parseContext.getAgent(), intentApp);
            boolean routeToPlainText = bizStatus == IntentDecision.BizStatus.NON_DATA_QUERY
                    && intercept && isSmallTalkEnabled(parseContext.getAgent());
            parseContext.setPlanUncertain(result.isUncertain()
                    || bizStatus == IntentDecision.BizStatus.NEED_CLARIFICATION);
            parseContext.getResponse().setBizStatus(
                    routeToPlainText || (result.isBlocked() && !intercept)
                            ? IntentDecision.BizStatus.NONE : bizStatus);
            parseContext.getResponse().setAgentIntro(parser.buildAgentIntro(parseContext.getAgent()));
            if (bizStatus == IntentDecision.BizStatus.OUT_OF_SCOPE) {
                parseContext.getResponse()
                        .setDataScopeIntro(parser.buildDataScopeIntro(parseContext.getAgent()));
            }
            parseContext.getResponse()
                    .setRequirementCoverages(result.getCoverages());
            if (routeToPlainText) {
                parseContext.setRouteToPlainText(true);
                parseContext.setPlainTextRouteReason(result.getReason());
            }
            if (result.isUncertain()
                    || bizStatus == IntentDecision.BizStatus.PARTIAL
                    || bizStatus == IntentDecision.BizStatus.NEED_CLARIFICATION) {
                parseContext.setDecompositionWarning(
                        "意图与需求分析提示：部分需求可能未被现有数据集覆盖，请核对结果是否完整。");
            }
            LOGGER.info("INTENT_ANALYSIS result: intent={}, bizStatus={}, uncertain={}, "
                    + "requirements={}, coverages={}, blocked={}, routeToPlainText={}",
                    result.getIntent(), bizStatus, result.isUncertain(),
                    result.getRequirements().size(), result.getCoverages().size(),
                    result.isBlocked(), routeToPlainText);
            if (!result.isBlocked()) {
                return false;
            }
            if (!intercept) {
                if (bizStatus == IntentDecision.BizStatus.NON_DATA_QUERY
                        && isSmallTalkEnabled(parseContext.getAgent())) {
                    LOGGER.warn("SMALL_TALK is enabled for agent={}, but intent interception is "
                            + "disabled; enable QUERY_PLANNER/INTENT_ANALYSIS intercept to route "
                            + "capability and non-data queries to SMALL_TALK",
                            parseContext.getAgent() == null ? null : parseContext.getAgent().getId());
                }
                parseContext.setSuppressBusinessRejection(true);
                MapResp intentMapResp = parseContext.getIntentMapResp();
                boolean genuinelyNoMatch = intentMapResp != null
                        && !intentMapResp.isDataSetRecallFailed()
                        && (intentMapResp.isNoMatchingDataSet()
                                || CollectionUtils.isEmpty(intentMapResp.getDataSetCandidates()));
                if (bizStatus == IntentDecision.BizStatus.OUT_OF_SCOPE && genuinelyNoMatch) {
                    parseContext.setNoMatchingDataSet(true);
                }
                LOGGER.warn("INTENT_ANALYSIS would block (bizStatus={}) but interception is "
                        + "disabled (s2.parser.intent-analysis.intercept=false); continuing "
                        + "with the existing parser path", bizStatus);
                return false;
            }
            return true;
        } catch (Exception e) {
            LOGGER.warn("INTENT_ANALYSIS failed; leaving the existing parser path unchanged", e);
            parser.markIntentUncertain(parseContext);
            return false;
        }
    }


    /** 解析歧义澄清追问场景配置：仅在显式开启 QUERY_CLARIFICATION 时生效，模型留空时继承 QUERY_PLANNER。 */
    static ChatApp resolveClarificationApp(Agent agent) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return null;
        }
        Map<String, ChatApp> config = agent.getChatAppConfig();
        ChatApp clarApp = config.get(NL2SQLParser.APP_KEY_QUERY_CLARIFICATION);
        if (clarApp == null || !clarApp.isEnable()) {
            return null;
        }
        ChatApp effective = new ChatApp();
        BeanUtils.copyProperties(clarApp, effective);
        if (StringUtils.isBlank(effective.getPrompt())) {
            effective.setPrompt(null);
        }
        if (effective.getChatModelId() == null && isPlannerEnabled(agent)) {
            ChatApp planner = config.get(NL2SQLParser.APP_KEY_QUERY_PLANNER);
            if (planner != null) {
                effective.setChatModelId(planner.getChatModelId());
                effective.setChatModelConfig(planner.getChatModelConfig());
            }
        }
        return effective;
    }

    /** 澄清后自由回复改写所用的模型（按澄清 → 主规划 → 多轮改写 → 意图分析依次回退）。 */
    static ChatModelConfig resolveClarificationRewriteModel(Agent agent) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return null;
        }
        ChatApp clarApp = resolveClarificationApp(agent);
        if (clarApp != null && clarApp.getChatModelId() != null
                && hasValidModelConfig(clarApp.getChatModelConfig())) {
            return clarApp.getChatModelConfig();
        }
        Map<String, ChatApp> config = agent.getChatAppConfig();
        for (String key : Arrays.asList(NL2SQLParser.APP_KEY_QUERY_PLANNER,
                NL2SQLParser.APP_KEY_MULTI_TURN, NL2SQLParser.APP_KEY_INTENT_ANALYSIS)) {
            ChatApp app = config.get(key);
            if (app != null && app.isEnable() && app.getChatModelId() != null
                    && hasValidModelConfig(app.getChatModelConfig())) {
                return app.getChatModelConfig();
            }
        }
        return null;
    }

    /** 解析澄清检测模型 JSON 输出，严格校验结构，非法或缺少可执行选项时返回 null（安全放行）。 */
    static IntentDecision.ClarificationInfo parseClarificationOutput(
            String output, String originalQuestion) {
        if (StringUtils.isBlank(output)) {
            return null;
        }
        try {
            String text = output.trim();
            if (text.startsWith("```")) {
                int firstNewline = text.indexOf('\n');
                if (firstNewline > 0 && text.lastIndexOf("```") > firstNewline) {
                    text = text.substring(firstNewline + 1, text.lastIndexOf("```")).trim();
                } else {
                    text = text.replace("```json", "").replace("```", "").trim();
                }
            }
            JSONObject json = JSON.parseObject(text);
            if (json == null || !Boolean.TRUE.equals(json.getBoolean("needs_clarification"))) {
                return null;
            }
            String clarificationQuestion = StringUtils.trimToNull(
                    json.getString("clarification_question"));
            if (clarificationQuestion == null) {
                return null;
            }
            JSONArray rawOptions = json.getJSONArray("options");
            if (rawOptions == null || rawOptions.size() < 2) {
                return null;
            }
            List<IntentDecision.ClarificationOption> options = new ArrayList<>();
            Set<String> seenKeys = new HashSet<>();
            for (int i = 0; i < rawOptions.size()
                    && options.size() < NL2SQLParser.MAX_CLARIFICATION_OPTIONS; i++) {
                JSONObject item = rawOptions.getJSONObject(i);
                if (item == null) {
                    continue;
                }
                String label = StringUtils.trimToNull(item.getString("label"));
                String value = StringUtils.trimToNull(item.getString("value"));
                if (label == null || value == null) {
                    continue;
                }
                String dedupKey = label.toLowerCase(Locale.ROOT) + "::"
                        + value.toLowerCase(Locale.ROOT);
                if (!seenKeys.add(dedupKey)) {
                    continue;
                }
                IntentDecision.ClarificationOption option =
                        new IntentDecision.ClarificationOption();
                option.setLabel(label);
                option.setValue(value);
                option.setDescription(StringUtils.trimToNull(item.getString("description")));
                options.add(option);
            }
            if (options.size() < 2) {
                return null;
            }
            String rawType = StringUtils.trimToEmpty(json.getString("ambiguity_type"))
                    .toUpperCase(Locale.ROOT);
            String ambiguityType = ALLOWED_AMBIGUITY_TYPES.contains(rawType) ? rawType : "OTHER";
            IntentDecision.ClarificationInfo info = new IntentDecision.ClarificationInfo();
            info.setAmbiguityType(ambiguityType);
            info.setQuestion(clarificationQuestion);
            info.setOptions(options);
            info.setReason(StringUtils.trimToNull(json.getString("reason")));
            info.setOriginalQuestion(StringUtils.trimToNull(originalQuestion));
            return info;
        } catch (Exception e) {
            LOGGER.warn("QUERY_CLARIFICATION output is not valid JSON: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Step 0.5：澄清追问的下一轮回复合并（CLEAR Rewrite 闭环）。
     * 若紧邻上一轮是系统主动发起的歧义追问，则：
     * 1. 记录连续澄清轮数和澄清历史，防止下一轮陷入重复追问；
     * 2. 若用户直接点击了完整选项 value，无需再次改写；
     * 3. 若用户仅回复了选项 label，直接映射为对应完整 value；
     * 4. 若用户自由输入短回复（如“按实付金额，自然月”），结合原问题与追问选项改写为完整自包含问句。
     */
    static void prepareClarificationFollowUp(NL2SQLParser parser, ParseContext parseContext) {
        if (parseContext == null || parseContext.getRequest() == null
                || !parseContext.isAgentEnabled() || !parseContext.enableLLM()
                || parseContext.getRequest().isDecompositionChild()
                || parseContext.getRequest().getSelectedParse() != null) {
            return;
        }
        Integer chatId = parseContext.getRequest().getChatId();
        String currentText = StringUtils.trimToNull(parseContext.getRequest().getQueryText());
        if (chatId == null || currentText == null) {
            return;
        }
        List<QueryResp> recent = parser.getRecentChatQueries(
                chatId, parseContext.getRequest().getQueryId(),
                NL2SQLParser.MAX_CONSECUTIVE_CLARIFICATIONS + 1);
        if (CollectionUtils.isEmpty(recent)) {
            return;
        }
        QueryResp last = recent.get(0);
        if (!isActiveClarificationQuery(last)) {
            return;
        }
        int consecutive = 0;
        for (QueryResp item : recent) {
            if (isActiveClarificationQuery(item)) {
                consecutive++;
            } else {
                break;
            }
        }
        parseContext.setConsecutiveClarificationCount(consecutive);
        IntentDecision.ClarificationInfo lastClarification =
                last.getQueryResult().getClarification();
        String originalQuestion = StringUtils.defaultIfBlank(
                lastClarification.getOriginalQuestion(), last.getQueryText());
        parseContext.setClarificationHistory(buildClarificationHistorySummary(
                originalQuestion, lastClarification, currentText));
        // 上一轮是澄清卡片（无历史 SQL），避免旧多轮改写误拿更早的历史 SQL 污染本次澄清回复
        parseContext.setSkipRewriteMultiTurn(true);

        List<IntentDecision.ClarificationOption> options = lastClarification.getOptions();
        if (CollectionUtils.isNotEmpty(options)) {
            for (IntentDecision.ClarificationOption option : options) {
                if (option != null && StringUtils.isNotBlank(option.getValue())
                        && currentText.equalsIgnoreCase(option.getValue().trim())) {
                    return;
                }
            }
            for (IntentDecision.ClarificationOption option : options) {
                if (option != null && StringUtils.isNotBlank(option.getLabel())
                        && StringUtils.isNotBlank(option.getValue())
                        && currentText.equalsIgnoreCase(option.getLabel().trim())) {
                    parseContext.setRewrittenQueryText(option.getValue().trim());
                    LOGGER.info("Clarification label matched directly: '{}' -> '{}'",
                            currentText, option.getValue().trim());
                    return;
                }
            }
        }

        String merged = rewriteClarificationReply(
                parseContext.getAgent(), originalQuestion, lastClarification, currentText);
        if (StringUtils.isNotBlank(merged) && !StringUtils.equals(merged, currentText)) {
            parseContext.setRewrittenQueryText(merged);
            LOGGER.info("Clarification follow-up rewritten: original='{}', reply='{}' -> '{}'",
                    originalQuestion, currentText, merged);
        }
    }

    private static boolean isActiveClarificationQuery(QueryResp queryResp) {
        if (queryResp == null || queryResp.getQueryResult() == null) {
            return false;
        }
        QueryResult result = queryResp.getQueryResult();
        return result.getBizStatus() == IntentDecision.BizStatus.NEED_CLARIFICATION
                && result.getClarification() != null
                && StringUtils.isNotBlank(result.getClarification().getQuestion());
    }

    private static String buildClarificationHistorySummary(String originalQuestion,
            IntentDecision.ClarificationInfo clarification, String userReply) {
        StringBuilder sb = new StringBuilder();
        sb.append("原问题：").append(StringUtils.defaultString(originalQuestion));
        sb.append("；系统追问：").append(StringUtils.defaultString(clarification.getQuestion()));
        if (CollectionUtils.isNotEmpty(clarification.getOptions())) {
            String labels = clarification.getOptions().stream()
                    .filter(Objects::nonNull)
                    .map(IntentDecision.ClarificationOption::getLabel)
                    .filter(StringUtils::isNotBlank)
                    .collect(Collectors.joining(" / "));
            if (StringUtils.isNotBlank(labels)) {
                sb.append("（候选项：").append(labels).append("）");
            }
        }
        sb.append("；用户回复：").append(userReply);
        return sb.toString();
    }

    private static String rewriteClarificationReply(Agent agent, String originalQuestion,
            IntentDecision.ClarificationInfo clarification, String userReply) {
        if (StringUtils.isBlank(originalQuestion) || StringUtils.isBlank(userReply)) {
            return null;
        }
        ChatModelConfig modelConfig = resolveClarificationRewriteModel(agent);
        if (modelConfig != null) {
            ChatModelConfig bounded = boundedModelConfig(
                    modelConfig, NL2SQLParser.MAX_CLARIFICATION_TIMEOUT_SECONDS);
            if (bounded != null) {
                try {
                    StringBuilder optionLines = new StringBuilder();
                    if (CollectionUtils.isNotEmpty(clarification.getOptions())) {
                        for (int i = 0; i < clarification.getOptions().size(); i++) {
                            IntentDecision.ClarificationOption opt =
                                    clarification.getOptions().get(i);
                            if (opt == null) {
                                continue;
                            }
                            optionLines.append(i + 1).append(". ")
                                    .append(StringUtils.defaultString(opt.getLabel()));
                            if (StringUtils.isNotBlank(opt.getDescription())) {
                                optionLines.append("（").append(opt.getDescription()).append("）");
                            }
                            if (StringUtils.isNotBlank(opt.getValue())) {
                                optionLines.append(" => ").append(opt.getValue());
                            }
                            optionLines.append("\n");
                        }
                    }
                    String promptText = "#Task: Combine the original data query question with "
                            + "the user's clarification reply into ONE complete, self-contained, "
                            + "unambiguous data query question.\n"
                            + "#Rules:\n"
                            + "1. Preserve all entities, filters, dimensions, and time ranges "
                            + "from the original question, applying the user's chosen caliber.\n"
                            + "2. If the user completely switched to a brand-new unrelated "
                            + "question instead of answering the clarification, return ONLY the "
                            + "user's new question as-is.\n"
                            + "3. Output ONLY the final single-line question text with no quotes "
                            + "or explanations.\n"
                            + "Original Question: " + originalQuestion + "\n"
                            + "Clarification Asked: "
                            + StringUtils.defaultString(clarification.getQuestion()) + "\n"
                            + "Options Provided:\n" + optionLines
                            + "User Reply: " + userReply + "\n"
                            + "Rewritten Question:";
                    ChatLanguageModel model = ModelProvider.getChatModel(bounded);
                    long startTime = System.currentTimeMillis();
                    Response<AiMessage> response = model.generate(
                            Prompt.from(promptText).toUserMessage());
                    String rewritten = response == null || response.content() == null
                            ? null : StringUtils.trimToNull(response.content().text());
                    KeyPipelineLogUtils.logTimedCall(PLANNER_LOG,
                            "QUERY_PLANNER:CLARIFICATION_REWRITE",
                            userReply, promptText, rewritten, startTime);
                    if (rewritten != null
                            && rewritten.length() <= NL2SQLParser.MAX_DECOMPOSE_QUESTION_LENGTH) {
                        return rewritten;
                    }
                } catch (Exception e) {
                    LOGGER.warn("Clarification follow-up rewrite failed; using fallback merge", e);
                }
            }
        }
        // 模型不可用或失败时，对短回复做确定性兜底合并，避免丢失原问题上下文
        if (userReply.length() <= 40) {
            return originalQuestion + "（" + userReply + "）";
        }
        return null;
    }

    /**
     * Step 2.5：基于已召回 Schema 的语义歧义检测与澄清追问。
     * 仅在显式开启 QUERY_CLARIFICATION 且存在真实非兜底候选数据集时运行；
     * 检测到高风险语义歧义且 LLM 输出至少 2 个有效候选项时返回 true 并短路后续 SQL 解析。
     */
    static boolean executeClarification(NL2SQLParser parser, ParseContext parseContext) {
        if (parseContext == null || parseContext.getRequest() == null
                || !parseContext.isAgentEnabled() || !parseContext.enableLLM()
                || parseContext.getRequest().isDecompositionChild()
                || parseContext.getRequest().getDataSetId() != null
                || parseContext.getRequest().getSelectedParse() != null) {
            return false;
        }
        if (parseContext.isPlanUncertain() || parseContext.isNoMatchingDataSet()
                || (parseContext.getIntentResult() != null
                        && parseContext.getIntentResult().isBlocked())) {
            return false;
        }
        if (parseContext.getConsecutiveClarificationCount()
                >= NL2SQLParser.MAX_CONSECUTIVE_CLARIFICATIONS) {
            LOGGER.info("QUERY_CLARIFICATION skipped: consecutive clarification cap ({}) reached",
                    parseContext.getConsecutiveClarificationCount());
            return false;
        }
        ChatApp clarApp = resolveClarificationApp(parseContext.getAgent());
        if (clarApp == null) {
            return false;
        }
        ChatModelConfig modelConfig = clarApp.getChatModelConfig();
        if (clarApp.getChatModelId() == null || !hasValidModelConfig(modelConfig)) {
            LOGGER.warn("QUERY_CLARIFICATION skipped: enabled app has incomplete model config");
            return false;
        }
        QueryNLReq queryNLReq = QueryReqConverter.buildDecomposeQueryNLReq(parseContext);
        String question = StringUtils.trimToNull(queryNLReq.getQueryText());
        if (question == null || question.length() > NL2SQLParser.MAX_DECOMPOSE_QUESTION_LENGTH) {
            return false;
        }
        Set<Long> allowedDataSetIds = queryNLReq.getDataSetIds();
        try {
            MapResp mapResp;
            if (parseContext.matchesIntentMapCache(question, allowedDataSetIds)) {
                mapResp = parseContext.getIntentMapResp();
            } else {
                ChatLayerService chatLayerService = ContextUtils.getBean(ChatLayerService.class);
                mapResp = chatLayerService.map(queryNLReq);
                if (mapResp != null) {
                    parseContext.cacheIntentMap(mapResp, question, allowedDataSetIds);
                }
            }
            if (mapResp == null || mapResp.isDataSetRecallFailed()
                    || CollectionUtils.isEmpty(mapResp.getDataSetCandidates())) {
                return false;
            }
            List<DataSetCandidateInfo> candidates = mapResp.getDataSetCandidates().stream()
                    .filter(candidate -> candidate != null && candidate.getDataSetId() != null
                            && !candidate.isFallback()
                            && (CollectionUtils.isEmpty(allowedDataSetIds)
                                    || allowedDataSetIds.contains(candidate.getDataSetId()))
                            && candidate.getDataSetSchema() != null
                            && candidate.getDataSetSchema().getDataSet() != null)
                    .sorted(Comparator.comparingDouble(DataSetCandidateInfo::getScore).reversed()
                            .thenComparing(DataSetCandidateInfo::getDataSetId))
                    .limit(NL2SQLParser.MAX_DECOMPOSE_DATASETS)
                    .collect(Collectors.toList());
            if (candidates.isEmpty()) {
                return false;
            }
            Map<String, Object> variables = new HashMap<>();
            variables.put("question", question);
            variables.put("candidate_datasets", parser.buildCandidateSummary(candidates));
            variables.put("clarification_history",
                    StringUtils.defaultIfBlank(parseContext.getClarificationHistory(), "无"));
            Prompt prompt = PromptRegistry.getInstance()
                    .render(NL2SQLParser.APP_KEY_QUERY_CLARIFICATION, null,
                            clarApp.getPrompt(), variables)
                    .toLangChainPrompt();
            if (prompt.text().length() > NL2SQLParser.MAX_CLARIFICATION_PROMPT_LENGTH) {
                LOGGER.warn("QUERY_CLARIFICATION skipped: prompt exceeds length limit ({})",
                        prompt.text().length());
                return false;
            }
            ChatModelConfig bounded = boundedModelConfig(
                    modelConfig, NL2SQLParser.MAX_CLARIFICATION_TIMEOUT_SECONDS);
            if (bounded == null) {
                LOGGER.warn("QUERY_CLARIFICATION skipped: model timeout is missing or invalid");
                return false;
            }
            ChatLanguageModel model = ModelProvider.getChatModel(bounded);
            long startTime = System.currentTimeMillis();
            Response<AiMessage> response = model.generate(prompt.toUserMessage());
            String output = response == null || response.content() == null
                    ? null : response.content().text();
            KeyPipelineLogUtils.logTimedCall(PLANNER_LOG,
                    isPlannerEnabled(parseContext.getAgent())
                            ? "QUERY_PLANNER:CLARIFICATION" : "QUERY_CLARIFICATION",
                    question, prompt.text(), output, startTime);
            IntentDecision.ClarificationInfo info = parseClarificationOutput(output, question);
            if (info == null) {
                return false;
            }
            if (isFalseMultiRequirementDatasetConflict(parseContext, info)) {
                LOGGER.info("QUERY_CLARIFICATION suppressed false DATASET_CONFLICT for "
                                + "multi-requirement query (requirements={}, reason={}); "
                                + "proceeding to decomposition",
                        parseContext.getIntentResult().getRequirements().size(), info.getReason());
                return false;
            }
            parseContext.setClarificationInfo(info);
            parseContext.setDecompositionWarning(null);
            parseContext.getResponse().setBizStatus(IntentDecision.BizStatus.NEED_CLARIFICATION);
            parseContext.getResponse().setClarification(info);
            parseContext.getResponse().setState(ParseResp.ParseState.COMPLETED);
            LOGGER.info("QUERY_CLARIFICATION intercepted: type={}, options={}, reason={}",
                    info.getAmbiguityType(), info.getOptions().size(), info.getReason());
            return true;
        } catch (Exception e) {
            LOGGER.warn("QUERY_CLARIFICATION failed; continuing with normal SQL parsing", e);
            return false;
        }
    }

    /**
     * 当多独立诉求中每条已支持的原子需求各自仅命中唯一数据集（无单需求跨多数据集竞争）时，
     * 属于正常多数据集并行拆解场景，抑制模型将其误判为 DATASET_CONFLICT 的“多选一”追问。
     */
    static boolean isFalseMultiRequirementDatasetConflict(
            ParseContext parseContext, IntentDecision.ClarificationInfo info) {
        if (parseContext == null || info == null
                || !"DATASET_CONFLICT".equalsIgnoreCase(info.getAmbiguityType())) {
            return false;
        }
        IntentDecision.IntentAnalysisResult intentResult = parseContext.getIntentResult();
        if (intentResult == null || CollectionUtils.isEmpty(intentResult.getRequirements())
                || intentResult.getRequirements().size() <= 1
                || CollectionUtils.isEmpty(intentResult.getCoverages())) {
            return false;
        }
        boolean hasSupported = false;
        for (IntentDecision.RequirementCoverage coverage : intentResult.getCoverages()) {
            if (coverage == null
                    || coverage.getState() != IntentDecision.CoverageState.SUPPORTED) {
                continue;
            }
            hasSupported = true;
            if (CollectionUtils.isEmpty(coverage.getSupportedDataSetIds())
                    || coverage.getSupportedDataSetIds().size() > 1) {
                return false;
            }
        }
        return hasSupported;
    }

    QueryPlanner(Predicate<ParseContext> intentAnalysis, Predicate<ParseContext> decomposition) {
        this(c -> { }, intentAnalysis, c -> false, decomposition);
    }

    QueryPlanner(Consumer<ParseContext> followUpPreparer,
            Predicate<ParseContext> intentAnalysis,
            Predicate<ParseContext> clarification,
            Predicate<ParseContext> decomposition) {
        this.followUpPreparer = followUpPreparer == null ? c -> { } : followUpPreparer;
        this.intentAnalysis = intentAnalysis;
        this.clarification = clarification == null ? c -> false : clarification;
        this.decomposition = decomposition;
    }

    QueryPlan plan(ParseContext context) {
        return PipelineTrace.span("PLANNING", "QueryPlanner", "RULE", () -> doPlan(context));
    }

    private QueryPlan doPlan(ParseContext context) {
        QueryPlan plan = new QueryPlan();
        if (context.isPlanned()) {
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            return plan;
        }
        context.setPlanned(true);
        if (!context.isAgentEnabled() || !context.enableLLM()
                || context.getRequest().isDecompositionChild()
                || context.getRequest().getDataSetId() != null
                || context.getRequest().getSelectedParse() != null) {
            plan.setType(QueryPlan.PlanType.SKIPPED);
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.summary("不满足规划条件，已跳过");
            return plan;
        }
        if (context.getAgent() != null) {
            Map<String, ChatApp> config = context.getAgent().getChatAppConfig();
            boolean enabled = config != null && java.util.stream.Stream.of(
                    QueryNLReq.APP_KEY_QUERY_PLANNER, QueryNLReq.APP_KEY_INTENT_ANALYSIS,
                    QueryNLReq.APP_KEY_QUERY_CLARIFICATION, QueryNLReq.APP_KEY_QUERY_DECOMPOSE)
                    .map(config::get)
                    .anyMatch(app -> app != null && app.isEnable());
            if (!enabled) {
                plan.setType(QueryPlan.PlanType.SKIPPED);
                PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
                PipelineTrace.summary("助理未开启规划/意图/澄清/拆解能力");
                return plan;
            }
        }
        context.setCollectSubQuestions(true);
        try {
            PipelineTrace.span("PLANNING", "ClarificationFollowUp", "RULE",
                    () -> followUpPreparer.accept(context));
            if (PipelineTrace.span("PLANNING", "IntentAnalysis", "RULE",
                    () -> intentAnalysis.test(context))) {
                plan.setIntercepted(true);
                plan.setBlocked(true);
                plan.setType(context.getResponse().getBizStatus()
                        == IntentDecision.BizStatus.NON_DATA_QUERY
                        || context.isRouteToPlainText()
                        ? QueryPlan.PlanType.NON_DATA_QUERY : QueryPlan.PlanType.OUT_OF_SCOPE);
                PipelineTrace.status(TraceNode.TraceStatus.INTERCEPTED);
            } else if (PipelineTrace.span("PLANNING", "QueryClarification", "RULE",
                    () -> clarification.test(context))) {
                plan.setIntercepted(true);
                plan.setBlocked(true);
                plan.setType(QueryPlan.PlanType.CLARIFICATION);
                plan.setClarification(context.getClarificationInfo());
                PipelineTrace.status(TraceNode.TraceStatus.INTERCEPTED);
            } else if (PipelineTrace.span("PLANNING", "QueryDecomposition", "RULE",
                    () -> decomposition.test(context))) {
                if (context.getPlannedSubQuestions() != null) {
                    plan.setType(QueryPlan.PlanType.MULTI_STEP);
                    plan.setSubQuestions(context.getPlannedSubQuestions());
                    plan.setQueryRequest(context.getPlannedQueryRequest());
                } else {
                    plan.setIntercepted(true);
                    plan.setBlocked(true);
                    plan.setType(QueryPlan.PlanType.OUT_OF_SCOPE);
                    PipelineTrace.status(TraceNode.TraceStatus.INTERCEPTED);
                }
            } else {
                plan.setType(context.isSingleStep()
                        ? QueryPlan.PlanType.SINGLE_STEP : QueryPlan.PlanType.FALLBACK);
            }
            plan.setEffectiveQueryText(context.resolveEffectiveQueryText());
            plan.setMatchedSingleParse(context.getDecomposeMatchedParse());
            plan.setNoMatchingDataSet(context.isNoMatchingDataSet());
            plan.setUncertain(context.isPlanUncertain());
            plan.setWarning(context.getDecompositionWarning());
            if (context.getIntentResult() != null) {
                plan.setRequirements(context.getIntentResult().getRequirements());
                plan.setRequirementCoverages(context.getIntentResult().getCoverages());
                plan.setBlocked(plan.isBlocked() || context.getIntentResult().isBlocked());
            }
            IntentDecision.BizStatus detected = context.getResponse().getBizStatus();
            if (context.getIntentResult() != null && context.getIntentResult().isBlocked()) {
                detected = context.getIntentResult().getIntent() == IntentDecision.IntentType.NON_DATA_QUERY
                        ? IntentDecision.BizStatus.NON_DATA_QUERY : IntentDecision.BizStatus.OUT_OF_SCOPE;
            }
            plan.setDetectedBizStatus(detected);
            plan.setAgentIntro(context.getResponse().getAgentIntro());
            plan.setDataScopeIntro(context.getResponse().getDataScopeIntro());
            if (plan.getClarification() == null) {
                plan.setClarification(context.getResponse().getClarification());
            }
            PipelineTrace.attr("planType", plan.getType());
            PipelineTrace.attr("detectedBizStatus", detected);
            PipelineTrace.attr("intercepted", plan.isIntercepted());
            PipelineTrace.attr("subQuestionCount", plan.getSubQuestions().size());
            if (StringUtils.isNotBlank(plan.getEffectiveQueryText())) {
                PipelineTrace.attr("effectiveQueryText", plan.getEffectiveQueryText());
            }
            if (CollectionUtils.isNotEmpty(plan.getRequirementCoverages())) {
                PipelineTrace.artifact("逐需求数据集覆盖判定", "json", plan.getRequirementCoverages());
            }
            if (CollectionUtils.isNotEmpty(plan.getSubQuestions())) {
                PipelineTrace.artifact("拆解子问题计划", "json", plan.getSubQuestions());
            }
            PipelineTrace.summary(String.format("type=%s, bizStatus=%s, intercepted=%s, subQuestions=%d",
                    plan.getType(), detected, plan.isIntercepted(), plan.getSubQuestions().size()));
            return plan;
        } finally {
            context.setCollectSubQuestions(false);
        }
    }
}
