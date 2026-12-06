package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.PromptTraceContext;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.common.prompt.SchemaLanguageDetector;
import com.tencent.supersonic.common.trace.PipelineTrace;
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
import org.apache.commons.lang3.tuple.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_FORMAT_JSON_TYPE;

@Service
@Slf4j
public class OnePassSCSqlGenStrategy extends SqlGenStrategy {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "S2SQL_PARSER";

    @Autowired
    private ParserConfig parserConfig;

    public static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    public OnePassSCSqlGenStrategy() {
        ChatAppManager.register(APP_KEY, ChatApp.builder().prompt(INSTRUCTION).name("语义SQL解析")
                .appModule(AppModule.CHAT).description("通过大模型做语义解析生成S2SQL").enable(true).build());
    }

    @Data
    static class SemanticSql {
        @Description("thought or remarks to tell users about the sql, make it short.")
        private String thought;

        @Description("sql to generate")
        private String sql;
    }

    interface SemanticSqlExtractor {
        SemanticSql generateSemanticSql(String text);
    }

    @Override
    public LLMResp generate(LLMReq llmReq) {
        LLMResp llmResp = new LLMResp();
        llmResp.setQuery(llmReq.getQueryText());
        // 1.recall exemplars
        log.debug("OnePassSCSqlGenStrategy llmReq:\n{}", llmReq);
        List<List<Text2SQLExemplar>> exemplarsList = promptHelper.getFewShotExemplars(llmReq);

        // 2.generate sql generation prompt for each self-consistency inference
        ChatApp chatApp = llmReq.getChatAppConfig().get(APP_KEY);
        ChatModelConfig chatModelConfig = new ChatModelConfig();
        if (chatApp.getChatModelConfig() != null) {
            BeanUtils.copyProperties(chatApp.getChatModelConfig(), chatModelConfig);
        }
        if (chatApp.getTemperature() != null) {
            chatModelConfig.setTemperature(chatApp.getTemperature());
        }
        if (!StringUtils.isBlank(parserConfig.getParameterValue(PARSER_FORMAT_JSON_TYPE))) {
            chatModelConfig.setJsonFormat(true);
            chatModelConfig
                    .setJsonFormatType(parserConfig.getParameterValue(PARSER_FORMAT_JSON_TYPE));
        }
        ChatLanguageModel chatLanguageModel = getChatLanguageModel(chatModelConfig);
        SemanticSqlExtractor extractor =
                AiServices.create(SemanticSqlExtractor.class, chatLanguageModel);

        List<Pair<RenderedPrompt, List<Text2SQLExemplar>>> promptTasks = new ArrayList<>();
        List<Text2SQLExemplar> originalExemplars = llmReq.getDynamicExemplars();
        try {
            for (List<Text2SQLExemplar> exemplars : exemplarsList) {
                List<Text2SQLExemplar> safeExemplars =
                        exemplars != null ? exemplars : Collections.emptyList();
                llmReq.setDynamicExemplars(safeExemplars);
                RenderedPrompt renderedPrompt = generatePrompt(llmReq, llmResp, chatApp);
                promptTasks.add(Pair.of(renderedPrompt, safeExemplars));
            }
        } finally {
            llmReq.setDynamicExemplars(originalExemplars);
        }

        // 3.perform multiple self-consistency inferences parallelly
        List<String> outputs = new CopyOnWriteArrayList<>();
        Map<String, List<Text2SQLExemplar>> output2Exemplars = new ConcurrentHashMap<>();
        List<Runnable> workers = new ArrayList<>(promptTasks.size());
        for (Pair<RenderedPrompt, List<Text2SQLExemplar>> task : promptTasks) {
            workers.add(PromptScopeContext.wrap(() -> {
                RenderedPrompt renderedPrompt = task.getLeft();
                Prompt prompt = renderedPrompt.toLangChainPrompt();
                long callStart = System.currentTimeMillis();
                SemanticSql s2Sql = extractor.generateSemanticSql(prompt.toUserMessage().singleText());
                KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "OnePassSCSqlGenStrategy",
                        llmReq.getQueryText(), renderedPrompt, s2Sql, callStart);
                if (s2Sql == null || StringUtils.isBlank(s2Sql.getSql())) {
                    log.warn("SQL generation returned an empty SQL response");
                    return;
                }
                String sql = s2Sql.getSql().trim();
                outputs.add(sql);
                output2Exemplars.putIfAbsent(sql, task.getRight());
            }));
        }
        workers.parallelStream().forEach(Runnable::run);

        // 4.format response.
        if (outputs.isEmpty()) {
            throw new IllegalStateException("SQL generation returned no valid SQL");
        }
        Pair<String, Map<String, Double>> sqlMapPair = ResponseHelper.selfConsistencyVote(outputs);
        PipelineTrace.attr("selfConsistencyRuns", promptTasks.size());
        PipelineTrace.attr("validRuns", outputs.size());
        PipelineTrace.attr("temperature", chatModelConfig.getTemperature());
        PipelineTrace.attr("modelName", chatModelConfig.getModelName());
        PipelineTrace.attr("voteWeights", formatWeightsForLog(sqlMapPair.getRight()));
        PipelineTrace.sql("LLM 生成 S2SQL (胜出)", sqlMapPair.getLeft());
        log.info("OnePassSCSqlGenStrategy self-consistency summary: query={}, runs={}, valid={}, "
                + "temperature={}, winner=[{}], weights={}",
                llmReq.getQueryText(), promptTasks.size(), outputs.size(),
                chatModelConfig.getTemperature(), normalizeSqlForLog(sqlMapPair.getLeft()),
                formatWeightsForLog(sqlMapPair.getRight()));
        llmResp.setSqlOutput(sqlMapPair.getLeft());
        List<Text2SQLExemplar> usedExemplars = output2Exemplars.get(sqlMapPair.getLeft());
        llmResp.setSqlRespMap(ResponseHelper.buildSqlRespMap(usedExemplars, sqlMapPair.getRight()));

        return llmResp;
    }

    private String normalizeSqlForLog(String sql) {
        return sql == null ? "" : sql.replaceAll("\\s+", " ").trim();
    }

    private Map<String, Double> formatWeightsForLog(Map<String, Double> weights) {
        Map<String, Double> formatted = new LinkedHashMap<>();
        if (weights != null) {
            weights.forEach((sql, weight) -> formatted.put(normalizeSqlForLog(sql),
                    Math.round(weight * 1000.0) / 1000.0));
        }
        return formatted;
    }

    private RenderedPrompt generatePrompt(LLMReq llmReq, LLMResp llmResp, ChatApp chatApp) {
        StringBuilder exemplars = new StringBuilder();
        for (Text2SQLExemplar exemplar : llmReq.getDynamicExemplars()) {
            String exemplarStr = String.format("\nQuestion:%s,Schema:%s,SideInfo:%s,SQL:%s",
                    exemplar.getQuestion(), exemplar.getDbSchema(), exemplar.getSideInfo(),
                    exemplar.getSql());
            exemplars.append(exemplarStr);
        }
        String dataSemantics = promptHelper.buildSchemaStr(llmReq);
        String sideInformation = promptHelper.buildSideInformation(llmReq);
        llmResp.setSchema(dataSemantics);
        llmResp.setSideInfo(sideInformation);

        Map<String, Object> variable = new HashMap<>();
        variable.put("exemplar", exemplars);
        variable.put("question", llmReq.getQueryText());
        variable.put("schema", dataSemantics);
        variable.put("information", sideInformation);

        // use custom prompt template if provided; otherwise resolve from PromptRegistry.
        String promptTemplate = chatApp.getPrompt();
        if (StringUtils.isNotBlank(promptTemplate)) {
            String zhRuleToAdd = "\n【字段命名严格规范】：SQL中的表名、指标和维度列名必须严格使用Schema中 '<' 紧跟的原始标准名称（例如 '<公路隧道里程 ALIAS ...>' 中必须且只能使用 '公路隧道里程'），严禁将中文字段名或表名翻译、改写为英文，严禁使用 ALIAS 中的别名、同义词或自造缩写作为 SQL 列名，非英文表名和列名请使用反引号包裹（如 `数据日期`）。";
            String enRuleToAdd = "9.ALWAYS keep the exact original table and column names from `Schema` (including Chinese characters) and wrap non-ASCII identifiers in backticks. NEVER translate column or table names into English.";
            boolean hasNamingRule = promptTemplate.contains("【字段命名严格规范】")
                    || promptTemplate.contains("NEVER translate")
                    || promptTemplate.contains("NEVER use the ALIAS string");
            if (!hasNamingRule) {
                promptTemplate = injectRuleBeforeInput(promptTemplate, zhRuleToAdd, enRuleToAdd);
            }
            String zhFilterRuleToAdd = "\n【过滤条件严格规范】：若问题中的主体词就是当前数据表（Table / TableDescription）本身的名称或统计主题，说明整张表已对应该主体，严禁将其作为维度列的 `=` 或 `LIKE` 过滤条件；严禁为未在 `Values` 中出现的维度值凭空编造过滤条件。";
            String enFilterRuleToAdd = "DO NOT fabricate `WHERE` or `LIKE` filter conditions using the dataset/table name or subject described in `Table`/`TableDescription` (the table already represents that subject), and DO NOT invent unverified dimension filter values not present in `Values`.";
            boolean hasFilterRule = promptTemplate.contains("【过滤条件严格规范】")
                    || promptTemplate.contains("DO NOT fabricate");
            if (!hasFilterRule) {
                promptTemplate =
                        injectRuleBeforeInput(promptTemplate, zhFilterRuleToAdd, enFilterRuleToAdd);
            }
        }
        String datasetProfile = resolveDatasetProfile(llmReq);
        RenderedPrompt renderedPrompt = PromptRegistry.getInstance()
                .render(APP_KEY, datasetProfile, promptTemplate, variable);
        if (StringUtils.isNotBlank(llmReq.getRetryFeedback())) {
            String withFeedback = renderedPrompt.getText() + "\n" + llmReq.getRetryFeedback();
            renderedPrompt.setText(withFeedback);
            PromptTraceContext.record(renderedPrompt);
        }
        return renderedPrompt;
    }

    private String resolveDatasetProfile(LLMReq llmReq) {
        if (!PromptScopeContext.isAutoDetectBySchema() || llmReq == null
                || llmReq.getSchema() == null) {
            return null;
        }
        List<String> terms = new ArrayList<>();
        LLMReq.LLMSchema schema = llmReq.getSchema();
        if (StringUtils.isNotBlank(schema.getDataSetName())) {
            terms.add(schema.getDataSetName());
        }
        if (schema.getMetrics() != null) {
            schema.getMetrics().forEach(m -> {
                if (m != null && StringUtils.isNotBlank(m.getName())) {
                    terms.add(m.getName());
                }
            });
        }
        if (schema.getDimensions() != null) {
            schema.getDimensions().forEach(d -> {
                if (d != null && StringUtils.isNotBlank(d.getName())) {
                    terms.add(d.getName());
                }
            });
        }
        return SchemaLanguageDetector.detectProfile(terms);
    }

    private String injectRuleBeforeInput(String promptTemplate, String zhRuleToAdd,
            String enRuleToAdd) {
        if (promptTemplate.contains("# 输出")) {
            return promptTemplate.replace("# 输出", zhRuleToAdd + "\n\n# 输出");
        }
        if (promptTemplate.contains("# 示例")) {
            return promptTemplate.replace("# 示例", zhRuleToAdd + "\n\n# 示例");
        }
        if (promptTemplate.contains("# 输入")) {
            return promptTemplate.replace("# 输入", zhRuleToAdd + "\n\n# 输入");
        }
        if (promptTemplate.contains("#Exemplars:")) {
            return promptTemplate.replace("#Exemplars:", enRuleToAdd + "\n#Exemplars:");
        }
        if (promptTemplate.contains("#Query:")) {
            return promptTemplate.replace("#Query:", enRuleToAdd + "\n#Query:");
        }
        return promptTemplate + "\n" + zhRuleToAdd;
    }

    @Override
    public void afterPropertiesSet() {
        SqlGenStrategyFactory
                .addSqlGenerationForFactory(LLMReq.SqlGenType.ONE_PASS_SELF_CONSISTENCY, this);
    }
}
