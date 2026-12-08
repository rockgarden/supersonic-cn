package com.tencent.supersonic.headless.chat.parser.llm;

import com.alibaba.fastjson2.JSON;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.trace.TraceNode;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.structured.Description;
import dev.langchain4j.service.AiServices;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Service
@Slf4j
public class UnitCompletionSqlGenStrategy extends SqlGenStrategy {

    public static final String UNIT_COMPLETION_APP_KEY = "UNIT_COMPLETION_PARSER";
    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");
    private static final String NO_UNIT_SENTINEL = "__NO_UNIT__";
    private static final Pattern CJK_PATTERN = Pattern.compile("[\\u4e00-\\u9fff]");

    private final Cache<String, String> unitCache = CacheBuilder.newBuilder()
            .maximumSize(2000)
            .expireAfterWrite(6, TimeUnit.HOURS)
            .build();

    @Autowired
    private ParserConfig parserConfig;

    public static final String UNIT_COMPLETION_INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(UNIT_COMPLETION_APP_KEY);

    public UnitCompletionSqlGenStrategy() {
        ChatAppManager.register(UNIT_COMPLETION_APP_KEY, ChatApp.builder()
                .prompt(UNIT_COMPLETION_INSTRUCTION)
                .name("单位补全解析器")
                .appModule(AppModule.CHAT)
                .description("使用大模型智能补全数据字段的单位信息")
                .enable(true)
                .build());
    }

   /* @Data
    static class UnitCompletionResult {
        @Description("包含补全单位的更新后的字段列表")
        private List<Map<String, Object>> updatedFields;
    }

    interface UnitCompletionExtractor {
        UnitCompletionResult completeUnits(String schemaText);
    }*/
    @Data
    static class UnitCompletionResult {
        @Description("包含补全单位的更新后的字段列表")
        private List<Map<String, Object>> updatedFields;
    }

    // 添加一个简单的包装类来避免泛型问题
    @Data
    static class SimpleUnitCompletionResult {
        private String jsonResult;
    }

    interface UnitCompletionExtractor {
        String completeUnits(String schemaText); // 改为返回String
    }

    public List<Map<String, Object>> completeFieldUnits(List<Map<String, Object>> fields) {
        ChatApp fallbackApp = ChatAppManager.getApp(UNIT_COMPLETION_APP_KEY).orElse(null);
        return completeFieldUnitsInternal(fields, fallbackApp, false);
    }

    public List<Map<String, Object>> completeFieldUnits(List<Map<String, Object>> fields,
            ChatApp agentChatApp) {
        return completeFieldUnitsInternal(fields, agentChatApp, true);
    }

    private List<Map<String, Object>> completeFieldUnitsInternal(List<Map<String, Object>> fields,
            ChatApp chatApp, boolean strictAgentConfig) {
        if (fields == null || fields.isEmpty()) {
            return fields;
        }

        // 先过滤出真正缺失单位的 NUMBER 列，优先命中本地缓存与 0ms 确定性规则，避免纯维度列或重复查询调用 LLM
        List<Integer> uncachedIndexes = new ArrayList<>();
        List<Map<String, Object>> uncachedFields = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            Map<String, Object> field = fields.get(i);
            if (!needsUnitCompletion(field)) {
                continue;
            }
            String cacheKey = buildUnitCacheKey(field);
            String cachedUnit = unitCache.getIfPresent(cacheKey);
            if (cachedUnit != null) {
                if (!NO_UNIT_SENTINEL.equals(cachedUnit)) {
                    field.put("unit", cachedUnit);
                }
                continue;
            }
            String deterministicUnit = inferDeterministicUnit(field);
            if (StringUtils.isNotBlank(deterministicUnit)) {
                field.put("unit", deterministicUnit);
                unitCache.put(cacheKey, deterministicUnit);
                continue;
            }
            uncachedIndexes.add(i);
            uncachedFields.add(field);
        }
        if (uncachedFields.isEmpty()) {
            return fields;
        }

        if (chatApp == null) {
            log.debug("Unit completion skipped: app configuration not found");
            if (strictAgentConfig) {
                PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
                PipelineTrace.summary("未配置单位补全场景，跳过 LLM 补全");
            }
            return fields;
        }
        if (!chatApp.isEnable()) {
            log.debug("Unit completion skipped: app is disabled");
            if (strictAgentConfig) {
                PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
                PipelineTrace.summary("单位补全未启用，跳过 LLM 补全");
            }
            return fields;
        }

        ChatModelConfig sourceConfig = chatApp.getChatModelConfig();
        if (strictAgentConfig && !hasValidModelConfig(sourceConfig)) {
            log.warn("Unit completion skipped: enabled app has incomplete model configuration "
                    + "(refusing fallback to demo model)");
            PipelineTrace.status(TraceNode.TraceStatus.SKIPPED);
            PipelineTrace.summary("未配置有效模型，跳过 LLM 单位补全");
            return fields;
        }

        ChatModelConfig effectiveConfig = null;
        if (sourceConfig != null) {
            effectiveConfig = new ChatModelConfig();
            BeanUtils.copyProperties(sourceConfig, effectiveConfig);
            if (parserConfig != null
                    && !StringUtils.isBlank(parserConfig.getParameterValue(
                            ParserConfig.PARSER_FORMAT_JSON_TYPE))) {
                effectiveConfig.setJsonFormat(true);
                effectiveConfig.setJsonFormatType(parserConfig.getParameterValue(
                        ParserConfig.PARSER_FORMAT_JSON_TYPE));
            }
        }

        // 构建需要处理的字段JSON字符串（仅发送待补全的未命中缓存列）
        String schemaJson = buildSchemaJson(uncachedFields);

        ChatLanguageModel chatLanguageModel = getChatLanguageModel(effectiveConfig);

        // 使用简单的字符串提取器
        interface SimpleExtractor {
            String completeUnits(String schemaText);
        }

        SimpleExtractor extractor = AiServices.create(SimpleExtractor.class, chatLanguageModel);

        // 准备提示变量
        Map<String, Object> variables = new HashMap<>();
        variables.put("schema", schemaJson);

        // 生成提示
        String promptTemplate = chatApp.getPrompt();
        Prompt prompt = PromptRegistry.getInstance()
                .render(UNIT_COMPLETION_APP_KEY, null, promptTemplate, variables)
                .toLangChainPrompt();

        // 调用LLM进行单位补全
        try {
            long startTime = System.currentTimeMillis();
            String resultStr = extractor.completeUnits(prompt.toUserMessage().singleText());
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "UnitCompletion",
                    schemaJson, prompt.text(), resultStr, startTime);
            log.info("Unit completion result string: {}", resultStr);

            if (resultStr != null && !resultStr.isEmpty()) {
                List<Map<String, Object>> completedSubset = parseJsonResult(resultStr, uncachedFields);
                if (completedSubset != null && completedSubset.size() == uncachedIndexes.size()) {
                    for (int idx = 0; idx < uncachedIndexes.size(); idx++) {
                        int targetIndex = uncachedIndexes.get(idx);
                        Map<String, Object> completed = completedSubset.get(idx);
                        Map<String, Object> original = fields.get(targetIndex);
                        Object unitObj = completed == null ? null : completed.get("unit");
                        String unitStr = unitObj == null ? null : String.valueOf(unitObj).trim();
                        if (StringUtils.isNotBlank(unitStr)) {
                            original.put("unit", unitStr);
                            unitCache.put(buildUnitCacheKey(original), unitStr);
                        } else {
                            unitCache.put(buildUnitCacheKey(original), NO_UNIT_SENTINEL);
                        }
                    }
                }
                return fields;
            } else {
                log.warn("No unit completion result returned");
                return fields;
            }
        } catch (Exception e) {
            log.error("Error during unit completion: ", e);
            return fields; // 发生错误时返回原始字段列表
        }
    }

    private static boolean hasValidModelConfig(ChatModelConfig modelConfig) {
        return modelConfig != null
                && StringUtils.isNotBlank(modelConfig.getProvider())
                && StringUtils.isNotBlank(modelConfig.getBaseUrl())
                && StringUtils.isNotBlank(modelConfig.getModelName());
    }

    static boolean needsUnitCompletion(Map<String, Object> field) {
        if (field == null) {
            return false;
        }
        Object showType = field.get("showType");
        Object unit = field.get("unit");
        return "NUMBER".equals(showType)
                && (unit == null || StringUtils.isBlank(String.valueOf(unit)));
    }

    static String buildUnitCacheKey(Map<String, Object> field) {
        String modelId = field.get("modelId") == null ? "" : String.valueOf(field.get("modelId"));
        String metricBizName = field.get("metricBizName") == null
                ? "" : String.valueOf(field.get("metricBizName"));
        String bizName = field.get("bizName") == null ? "" : String.valueOf(field.get("bizName"));
        String name = field.get("name") == null ? "" : String.valueOf(field.get("name"));
        return modelId + "|" + metricBizName + "|" + bizName + "|" + name;
    }

    /**
     * Deterministic 0ms unit inference from explicit unit tokens in metricBizName / bizName
     * (e.g., stay_hours -> 小时, cost_ms -> 毫秒, duration_sec -> 秒, win_rate_pct -> %).
     */
    static String inferDeterministicUnit(Map<String, Object> field) {
        if (field == null) {
            return null;
        }
        String name = field.get("name") == null ? "" : String.valueOf(field.get("name"));
        boolean chinese = CJK_PATTERN.matcher(name).find();
        String[] candidates = new String[] {
                field.get("metricBizName") == null ? "" : String.valueOf(field.get("metricBizName")),
                field.get("bizName") == null ? "" : String.valueOf(field.get("bizName"))
        };
        for (String raw : candidates) {
            if (StringUtils.isBlank(raw)) {
                continue;
            }
            String normalized = raw.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                    .toLowerCase(Locale.ROOT);
            String[] tokens = normalized.split("[^a-z0-9]+");
            if (tokens.length == 0) {
                continue;
            }
            String last = tokens[tokens.length - 1];
            switch (last) {
                case "hours":
                case "hour":
                case "hrs":
                    return chinese ? "小时" : "hours";
                case "minutes":
                case "minute":
                case "mins":
                    return chinese ? "分钟" : "min";
                case "seconds":
                case "second":
                case "secs":
                case "sec":
                    return chinese ? "秒" : "sec";
                case "millis":
                case "milliseconds":
                case "ms":
                    return chinese ? "毫秒" : "ms";
                case "days":
                    return chinese ? "天" : "days";
                case "pct":
                case "percent":
                case "percentage":
                    return "%";
                case "gb":
                    return "GB";
                case "mb":
                    return "MB";
                case "kb":
                    return "KB";
                default:
                    break;
            }
        }
        return null;
    }

    void clearCache() {
        unitCache.invalidateAll();
    }

    private List<Map<String, Object>> parseJsonResult(String resultStr, List<Map<String, Object>> originalFields) {
        try {
            List<Map<String, Object>> listMap = JSON.parseObject(resultStr,
                    new com.alibaba.fastjson2.TypeReference<List<Map<String, Object>>>() {}.getType());
            return listMap;
        } catch (Exception e) {
            log.error("Failed to parse unit completion result: ", e);
            return originalFields;
        }
    }

    String buildSchemaJson(List<Map<String, Object>> fields) {
        return JSON.toJSONString(fields);
    }

    @Override
    public LLMResp generate(LLMReq llmReq) {
        throw new UnsupportedOperationException("This strategy is designed for unit completion only, not full SQL generation.");
    }

    @Override
    public void afterPropertiesSet() {
        // 可以注册到工厂中，如果有特定的类型标识
        // SqlGenStrategyFactory.addSqlGenerationForFactory(LLMReq.SqlGenType.UNIT_COMPLETION, this);
    }
}