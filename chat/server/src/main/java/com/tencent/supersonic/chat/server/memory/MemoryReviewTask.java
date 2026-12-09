package com.tencent.supersonic.chat.server.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryReviewResult;
import com.tencent.supersonic.chat.api.pojo.enums.MemoryStatus;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryFilter;
import com.tencent.supersonic.chat.api.pojo.request.ChatMemoryUpdateReq;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.pojo.ChatMemory;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.MemoryService;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.SchemaLanguageDetector;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.server.utils.ModelConfigHelper;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import jakarta.annotation.PreDestroy;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Slf4j
public class MemoryReviewTask {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "MEMORY_REVIEW";
    private static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    private static final Pattern THINK_BLOCK_PATTERN =
            Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern CODE_FENCE_PATTERN =
            Pattern.compile("(?is)^```[a-zA-Z0-9_-]*\\s*(.*?)\\s*```$");
    private static final Pattern OPINION_COMMENT_PATTERN = Pattern.compile(
            "(?is)opinion\\s*[:=]\\s*[\\(\\[\"'`\\s]*(POSITIVE|NEGATIVE)[\\)\\]\"'`\\s]*"
                    + "(?:[,;，；\\r\\n]+\\s*comment\\s*[:=]\\s*(.*))?");
    private static final Pattern COMMENT_ONLY_PATTERN =
            Pattern.compile("(?is)comment\\s*[:=]\\s*(.*?)(?=[,;，；\\r\\n]+\\s*opinion\\s*[:=]|$)");
    private static final Pattern CURRENT_DATE_PATTERN =
            Pattern.compile("CurrentDate=\\[(\\d{4}-\\d{2}-\\d{2})\\]");
    private static final Pattern RELATIVE_DAYS_PATTERN =
            Pattern.compile("(?:近|最近|过去|last\\s+|past\\s+)(\\d{1,3})\\s*(?:天|日|days?)",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern SCHEMA_BOILERPLATE_PATTERN = Pattern.compile(
            "\\b(DatabaseType|DatabaseVersion|TableDescription|Table|PartitionTimeField|"
                    + "PrimaryKeyField|Metrics|Dimensions|Values|ALIAS|FORMAT|COMMENT|AGGREGATE|"
                    + "DATATYPE|DECIMAL|PERCENT|SUM|AVG|COUNT|MAX|MIN|mysql|postgres|postgresql|"
                    + "clickhouse|starrocks|doris|h2|varchar|bigint|int|integer|double|float|"
                    + "string|date|datetime|timestamp|yyyy|MM|dd|HH|mm|ss)\\b",
            Pattern.CASE_INSENSITIVE);

    static final int MAX_RETRY_ATTEMPTS = 3;
    static final long BASE_RETRY_BACKOFF_MS = 5 * 60 * 1000L;
    static final long DEFAULT_REVIEW_COOLDOWN_MS = 30 * 1000L;
    static final int DEFAULT_BATCH_LIMIT = 20;
    private static final int MAX_CANDIDATE_FETCH = 120;
    private static final int MAX_RETRY_CACHE_SIZE = 10_000;

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private AgentService agentService;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<Long, RetryState> retryStates = new ConcurrentHashMap<>();
    private final ExecutorService reviewExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "s2-memory-review");
        t.setDaemon(true);
        return t;
    });

    private long reviewCooldownMs = DEFAULT_REVIEW_COOLDOWN_MS;
    private int batchLimit = DEFAULT_BATCH_LIMIT;

    public MemoryReviewTask() {
        ChatAppManager.register(APP_KEY,
                ChatApp.builder().prompt(INSTRUCTION).name("记忆启用评估").appModule(AppModule.CHAT)
                        .description("通过大模型对记忆做正确性评估以决定是否启用").enable(false).build());
    }

    @Scheduled(fixedDelay = 60 * 1000)
    public void review() {
        if (!running.compareAndSet(false, true)) {
            log.debug("MemoryReviewTask is still running from a previous cycle, skipping tick");
            return;
        }
        try {
            reviewExecutor.execute(() -> {
                try {
                    runReviewCycle();
                } catch (Exception e) {
                    log.error("Unexpected exception in MemoryReviewTask cycle: {}", e.getMessage(),
                            e);
                } finally {
                    running.set(false);
                }
            });
        } catch (Exception e) {
            running.set(false);
            log.error("Failed to dispatch MemoryReviewTask cycle: {}", e.getMessage(), e);
        }
    }

    @PreDestroy
    public void shutdown() {
        reviewExecutor.shutdownNow();
    }

    void runReviewCycle() {
        List<Agent> agentList = agentService.getAgents();
        if (agentList == null || agentList.isEmpty()) {
            return;
        }
        Date cutoff = reviewCooldownMs > 0
                ? new Date(System.currentTimeMillis() - reviewCooldownMs)
                : null;
        int candidateLimit = Math.min(MAX_CANDIDATE_FETCH, batchLimit + retryStates.size());
        for (Agent agent : agentList) {
            if (Objects.isNull(agent) || !agent.enableMemoryReview()) {
                continue;
            }
            ChatApp chatApp = agent.getChatAppConfig().get(APP_KEY);
            ChatModelConfig modelConfig = resolveModelConfig(chatApp);
            if (Objects.isNull(modelConfig)) {
                log.warn("MemoryReviewTask skipped for agent {}: no valid chatModel configured for {}",
                        agent.getId(), APP_KEY);
                continue;
            }
            ChatLanguageModel chatLanguageModel;
            try {
                chatLanguageModel = getChatModel(modelConfig);
            } catch (Exception e) {
                log.error("Failed to initialize ChatLanguageModel for agent {}: {}",
                        agent.getId(), e.getMessage(), e);
                continue;
            }
            if (Objects.isNull(chatLanguageModel)) {
                log.warn("ChatLanguageModel not found for agent:{}", agent.getId());
                continue;
            }

            ChatMemoryFilter chatMemoryFilter = ChatMemoryFilter.builder()
                    .agentId(agent.getId())
                    .status(MemoryStatus.PENDING)
                    .unreviewedOnly(true)
                    .createdBefore(cutoff)
                    .orderCondition("id")
                    .sort("asc")
                    .limit(candidateLimit)
                    .build();
            List<ChatMemory> memories = memoryService.getMemories(chatMemoryFilter);
            if (memories == null || memories.isEmpty()) {
                continue;
            }

            int processed = 0;
            for (ChatMemory memory : memories) {
                if (processed >= batchLimit) {
                    break;
                }
                if (!isEligibleForReview(memory)) {
                    continue;
                }
                if (!canAttemptNow(memory.getId())) {
                    continue;
                }
                processed++;
                try {
                    processMemory(memory, agent, chatApp, chatLanguageModel);
                } catch (Exception e) {
                    recordFailure(memory.getId());
                    log.error("Exception occurred while processing memory with id {}: {}",
                            memory.getId(), e.getMessage(), e);
                }
            }
        }
    }

    private boolean isEligibleForReview(ChatMemory m) {
        if (Objects.isNull(m)) {
            return false;
        }
        // Only review PENDING memories that have not been reviewed by either LLM or human
        if (!MemoryStatus.PENDING.equals(m.getStatus())) {
            return false;
        }
        return Objects.isNull(m.getLlmReviewRet()) && Objects.isNull(m.getHumanReviewRet());
    }

    private void processMemory(ChatMemory m, Agent agent, ChatApp chatApp,
            ChatLanguageModel chatLanguageModel) {
        if (Objects.isNull(agent) || Objects.isNull(chatApp) || !chatApp.isEnable()) {
            return;
        }
        if (!isEligibleForReview(m)) {
            return;
        }

        String agentProfile = agent.getPromptProfile();
        boolean autoDetect = PromptScopeContext.AUTO_PROFILE.equalsIgnoreCase(
                agentProfile == null ? "" : agentProfile.trim());
        String resolvedProfile = autoDetect ? detectProfileForMemory(m) : agentProfile;

        Prompt prompt;
        try (PromptScopeContext.Scope ignored =
                PromptScopeContext.open(resolvedProfile, autoDetect)) {
            prompt = createPrompt(m, chatApp.getPrompt());
        }
        String promptStr = prompt.text();

        String response = chatLanguageModel.generate(prompt.toUserMessage()).content().text();
        KeyPipelineLogUtils.logModelCall(keyPipelineLog, "MemoryReviewTask", m.getQuestion(),
                promptStr, response);
        processResponse(response, m);
    }

    ChatModelConfig resolveModelConfig(ChatApp chatApp) {
        if (Objects.isNull(chatApp) || !chatApp.isEnable()) {
            return null;
        }
        ChatModelConfig config = chatApp.getChatModelConfig();
        if (Objects.isNull(config) && Objects.nonNull(chatApp.getChatModelId())) {
            config = ModelConfigHelper.getChatModelConfig(chatApp);
        }
        if (Objects.isNull(config) || StringUtils.isBlank(config.getProvider())
                || StringUtils.isBlank(config.getBaseUrl())) {
            return null;
        }
        return config;
    }

    protected ChatLanguageModel getChatModel(ChatModelConfig modelConfig) {
        return ModelProvider.getChatModel(modelConfig);
    }

    String detectProfileForMemory(ChatMemory m) {
        List<String> terms = new ArrayList<>();
        if (StringUtils.isNotBlank(m.getDbSchema())) {
            String cleaned = SCHEMA_BOILERPLATE_PATTERN.matcher(m.getDbSchema()).replaceAll(" ");
            if (StringUtils.isNotBlank(cleaned)) {
                terms.add(cleaned);
            }
        }
        if (StringUtils.isNotBlank(m.getQuestion())) {
            terms.add(m.getQuestion());
        }
        return SchemaLanguageDetector.detectProfile(terms);
    }

    Prompt createPrompt(ChatMemory m, String promptTemplate) {
        String effectiveSideInfo = enrichSideInfoWithDateAnchors(m.getSideInfo(), m.getQuestion());
        if (promptTemplate != null && promptTemplate.contains("%s")
                && !promptTemplate.contains("{{")) {
            String formatted = String.format(promptTemplate, m.getQuestion(), m.getDbSchema(),
                    effectiveSideInfo, m.getS2sql());
            return Prompt.from(formatted);
        }
        java.util.Map<String, Object> variables = new java.util.HashMap<>();
        variables.put("question", m.getQuestion() == null ? "" : m.getQuestion());
        variables.put("schema", m.getDbSchema() == null ? "" : m.getDbSchema());
        variables.put("side_info", effectiveSideInfo);
        variables.put("sql", m.getS2sql() == null ? "" : m.getS2sql());
        return PromptRegistry.getInstance()
                .render(APP_KEY, null, promptTemplate, variables)
                .toLangChainPrompt();
    }

    static String enrichSideInfoWithDateAnchors(String sideInfo, String question) {
        String base = sideInfo == null ? "" : sideInfo;
        if (StringUtils.isBlank(base)) {
            return base;
        }
        Matcher dateMatcher = CURRENT_DATE_PATTERN.matcher(base);
        if (!dateMatcher.find()) {
            return base;
        }
        LocalDate currentDate;
        try {
            currentDate = LocalDate.parse(dateMatcher.group(1));
        } catch (DateTimeParseException e) {
            return base;
        }

        List<String> anchors = new ArrayList<>();
        anchors.add("Yesterday=[" + currentDate.minusDays(1) + "]");
        anchors.add("Last7Days=[" + currentDate.minusDays(6) + "~" + currentDate + "]");
        anchors.add("Last15Days=[" + currentDate.minusDays(14) + "~" + currentDate + "]");
        anchors.add("Last30Days=[" + currentDate.minusDays(29) + "~" + currentDate + "]");

        if (StringUtils.isNotBlank(question)) {
            Matcher daysMatcher = RELATIVE_DAYS_PATTERN.matcher(question);
            while (daysMatcher.find()) {
                int days = Integer.parseInt(daysMatcher.group(1));
                if (days >= 1 && days <= 366 && days != 7 && days != 15 && days != 30) {
                    anchors.add("Last" + days + "Days=[" + currentDate.minusDays(days - 1L)
                            + "~" + currentDate + "]");
                }
            }
        }

        YearMonth thisMonth = YearMonth.from(currentDate);
        YearMonth lastMonth = thisMonth.minusMonths(1);
        anchors.add("ThisMonth=[" + thisMonth.atDay(1) + "~" + currentDate + "]");
        anchors.add("LastMonth=[" + lastMonth.atDay(1) + "~" + lastMonth.atEndOfMonth() + "]");
        anchors.add("ThisYear=[" + currentDate.withDayOfYear(1) + "~" + currentDate + "]");
        int lastYear = currentDate.getYear() - 1;
        anchors.add("LastYear=[" + LocalDate.of(lastYear, 1, 1) + "~"
                + LocalDate.of(lastYear, 12, 31) + "]");

        return base + ", DateRef={" + String.join(", ", anchors) + "}";
    }

    void processResponse(String response, ChatMemory m) {
        ReviewOutcome outcome = parseReviewResponse(response);
        if (Objects.isNull(outcome)) {
            recordFailure(m.getId());
            log.warn("MemoryReviewTask failed to parse LLM response for memory id={}: {}",
                    m.getId(), StringUtils.abbreviate(StringUtils.defaultString(response), 300));
            return;
        }
        m.setLlmReviewRet(outcome.getOpinion());
        m.setLlmReviewCmt(outcome.getComment());
        // directly enable memory if the LLM determines it positive
        if (MemoryReviewResult.POSITIVE.equals(m.getLlmReviewRet())) {
            m.setStatus(MemoryStatus.ENABLED);
        }
        ChatMemoryUpdateReq memoryUpdateReq = ChatMemoryUpdateReq.builder().id(m.getId())
                .status(m.getStatus()).llmReviewRet(m.getLlmReviewRet())
                .llmReviewCmt(m.getLlmReviewCmt()).build();
        memoryService.updateMemory(memoryUpdateReq, User.getDefaultUser());
        if (m.getId() != null) {
            retryStates.remove(m.getId());
        }
    }

    static ReviewOutcome parseReviewResponse(String response) {
        if (StringUtils.isBlank(response)) {
            return null;
        }
        String cleaned = THINK_BLOCK_PATTERN.matcher(response).replaceAll("").trim();
        Matcher fenceMatcher = CODE_FENCE_PATTERN.matcher(cleaned);
        if (fenceMatcher.matches()) {
            cleaned = fenceMatcher.group(1).trim();
        }
        cleaned = stripMatchingWrapper(cleaned, '`', '`');

        ReviewOutcome jsonOutcome = tryParseJson(cleaned);
        if (jsonOutcome != null) {
            return jsonOutcome;
        }

        Matcher matcher = OPINION_COMMENT_PATTERN.matcher(cleaned);
        if (matcher.find()) {
            MemoryReviewResult opinion =
                    MemoryReviewResult.getMemoryReviewResult(matcher.group(1));
            String comment = matcher.group(2);
            if (StringUtils.isBlank(comment)) {
                Matcher commentMatcher = COMMENT_ONLY_PATTERN.matcher(cleaned);
                if (commentMatcher.find()) {
                    comment = commentMatcher.group(1);
                }
            }
            return new ReviewOutcome(opinion, normalizeComment(comment));
        }
        return null;
    }

    private static ReviewOutcome tryParseJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        String candidate = text.substring(start, end + 1);
        try {
            JsonNode node = JsonUtil.readTree(candidate);
            if (node == null || !node.isObject() || !node.has("opinion")) {
                return null;
            }
            String opinionRaw = node.get("opinion").asText("");
            if (StringUtils.isBlank(opinionRaw)) {
                return null;
            }
            String normalizedOpinion = stripMatchingWrapper(opinionRaw.trim(), '(', ')');
            MemoryReviewResult opinion =
                    MemoryReviewResult.getMemoryReviewResult(normalizedOpinion);
            String comment = node.has("comment") && !node.get("comment").isNull()
                    ? node.get("comment").asText("")
                    : "";
            return new ReviewOutcome(opinion, normalizeComment(comment));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String normalizeComment(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        trimmed = stripMatchingWrapper(trimmed, '`', '`');
        trimmed = stripMatchingWrapper(trimmed, '(', ')');
        trimmed = stripMatchingWrapper(trimmed, '"', '"');
        trimmed = stripMatchingWrapper(trimmed, '\'', '\'');
        return trimmed.trim();
    }

    private static String stripMatchingWrapper(String text, char open, char close) {
        if (text == null || text.length() < 2) {
            return text;
        }
        if (text.charAt(0) == open && text.charAt(text.length() - 1) == close) {
            return text.substring(1, text.length() - 1).trim();
        }
        return text;
    }

    private boolean canAttemptNow(Long memoryId) {
        if (memoryId == null) {
            return true;
        }
        RetryState state = retryStates.get(memoryId);
        if (state == null) {
            return true;
        }
        if (state.attempts >= MAX_RETRY_ATTEMPTS) {
            return false;
        }
        return System.currentTimeMillis() >= state.nextAllowedTimeMs;
    }

    private void recordFailure(Long memoryId) {
        if (memoryId == null) {
            return;
        }
        if (retryStates.size() >= MAX_RETRY_CACHE_SIZE && !retryStates.containsKey(memoryId)) {
            retryStates.clear();
        }
        RetryState updated = retryStates.compute(memoryId, (id, prev) -> {
            int attempts = prev == null ? 1 : prev.attempts + 1;
            long backoff = BASE_RETRY_BACKOFF_MS * (1L << Math.min(attempts - 1, 4));
            return new RetryState(attempts, System.currentTimeMillis() + backoff);
        });
        if (updated.attempts >= MAX_RETRY_ATTEMPTS) {
            log.warn("MemoryReviewTask reached max retries ({}) for memory id={}, "
                    + "pausing automatic retries", MAX_RETRY_ATTEMPTS, memoryId);
        }
    }

    void setReviewCooldownMs(long reviewCooldownMs) {
        this.reviewCooldownMs = reviewCooldownMs;
    }

    void setBatchLimit(int batchLimit) {
        this.batchLimit = batchLimit;
    }

    @Getter
    @AllArgsConstructor
    static class ReviewOutcome {
        private final MemoryReviewResult opinion;
        private final String comment;
    }

    private static class RetryState {
        private final int attempts;
        private final long nextAllowedTimeMs;

        private RetryState(int attempts, long nextAllowedTimeMs) {
            this.attempts = attempts;
            this.nextAllowedTimeMs = nextAllowedTimeMs;
        }
    }
}
