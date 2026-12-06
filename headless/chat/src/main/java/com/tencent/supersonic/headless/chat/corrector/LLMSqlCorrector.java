package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.Constants;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.SchemaLanguageDetector;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.DataSetSchema;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.structured.Description;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import dev.langchain4j.service.AiServices;
import lombok.Data;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Slf4j
public class LLMSqlCorrector extends BaseSemanticCorrector {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "S2SQL_CORRECTOR";
    private static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    public LLMSqlCorrector() {
        ChatAppManager.register(APP_KEY, ChatApp.builder().prompt(INSTRUCTION).name("语义SQL修正")
                .appModule(AppModule.CHAT).description("通过大模型对解析S2SQL做二次修正").enable(false).build());
    }

    @Data
    @ToString
    static class SemanticSql {
        @Description("either positive or negative")
        private String opinion;

        @Description("corrected sql if negative")
        private String sql;
    }

    interface SemanticSqlExtractor {
        SemanticSql generateSemanticSql(String text);
    }

    @Override
    public void doCorrect(ChatQueryContext chatQueryContext, SemanticParseInfo semanticParseInfo) {
        ChatApp chatApp = chatQueryContext.getRequest().getChatAppConfig().get(APP_KEY);
        if (!chatQueryContext.getRequest().getText2SQLType().enableLLM() || Objects.isNull(chatApp)
                || !chatApp.isEnable()) {
            return;
        }

        String originalSql = semanticParseInfo.getSqlInfo().getCorrectedS2SQL();
        if (StringUtils.isBlank(originalSql)) {
            originalSql = semanticParseInfo.getSqlInfo().getParsedS2SQL();
        }
        if (StringUtils.isBlank(originalSql)) {
            return;
        }

        Text2SQLExemplar exemplar = (Text2SQLExemplar) semanticParseInfo.getProperties()
                .get(Text2SQLExemplar.PROPERTY_KEY);

        ChatLanguageModel chatLanguageModel =
                ModelProvider.getChatModel(chatApp.getChatModelConfig());
        SemanticSqlExtractor extractor =
                AiServices.create(SemanticSqlExtractor.class, chatLanguageModel);
        Prompt prompt = generatePrompt(chatQueryContext, semanticParseInfo, chatApp.getPrompt(), exemplar);

        SemanticSql s2Sql = null;
        long startTime = System.currentTimeMillis();
        try {
            s2Sql = extractor.generateSemanticSql(prompt.toUserMessage().singleText());
            KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "LLMSqlCorrector",
                    chatQueryContext.getRequest().getQueryText(), prompt.text(), s2Sql, startTime);
        } catch (Exception e) {
            log.warn("extractor.generateSemanticSql failed, trying raw text generation: {}", e.getMessage());
            try {
                String rawText = chatLanguageModel.generate(prompt.toUserMessage().singleText());
                if (StringUtils.isNotBlank(rawText)) {
                    rawText = rawText.trim();
                    if (rawText.startsWith("```")) {
                        rawText = rawText.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("\\s*```$", "").trim();
                    }
                    if (rawText.toUpperCase().startsWith("SELECT") || rawText.toUpperCase().startsWith("WITH")) {
                        s2Sql = new SemanticSql();
                        s2Sql.setSql(rawText);
                        s2Sql.setOpinion("NEGATIVE");
                    }
                }
            } catch (Exception ex) {
                log.error("chatLanguageModel.generate fallback failed: {}", ex.getMessage());
            }
        }

        if (s2Sql == null || StringUtils.isBlank(s2Sql.getSql())) {
            return;
        }

        if ("POSITIVE".equalsIgnoreCase(s2Sql.getOpinion())) {
            log.info("LLMSqlCorrector: opinion is POSITIVE, keeping original SQL");
            return;
        }

        String candidateSql = s2Sql.getSql().trim();
        if (candidateSql.startsWith("```")) {
            candidateSql = candidateSql.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("\\s*```$", "").trim();
        }

        // If candidate SQL is identical to original SQL, no change needed
        if (candidateSql.equalsIgnoreCase(originalSql.trim())) {
            return;
        }

        // 1. Validate if candidate SQL appears in prompt examples (model hallucinating/copying an example)
        String promptText = prompt.text();
        if (StringUtils.isNotBlank(promptText) && promptText.contains(candidateSql)
                && !promptText.contains(originalSql.trim())) {
            log.warn("LLMSqlCorrector: proposed SQL appears to be copied verbatim from prompt examples. Rejecting: {}", candidateSql);
            return;
        }

        // 2. Validate table consistency: candidate SQL must target the same dataset / table
        Set<String> validTables = new HashSet<>();
        if (semanticParseInfo.getDataSet() != null) {
            if (StringUtils.isNotBlank(semanticParseInfo.getDataSet().getName())) {
                validTables.add(cleanTableName(semanticParseInfo.getDataSet().getName()));
            }
            if (StringUtils.isNotBlank(semanticParseInfo.getDataSet().getBizName())) {
                validTables.add(cleanTableName(semanticParseInfo.getDataSet().getBizName()));
            }
        }
        if (semanticParseInfo.getDataSetId() != null) {
            validTables.add(cleanTableName(Constants.TABLE_PREFIX + semanticParseInfo.getDataSetId()));
            validTables.add(cleanTableName("tb_" + semanticParseInfo.getDataSetId()));
            validTables.add(cleanTableName("t_" + semanticParseInfo.getDataSetId()));
        }
        try {
            String origTable = SqlSelectHelper.getTableName(originalSql);
            if (StringUtils.isNotBlank(origTable)) {
                validTables.add(cleanTableName(origTable));
            }
        } catch (Exception ignored) {}

        String newTable = null;
        try {
            newTable = SqlSelectHelper.getTableName(candidateSql);
        } catch (Exception e) {
            log.warn("LLMSqlCorrector: failed to parse proposed SQL: {}, error: {}", candidateSql, e.getMessage());
            return;
        }

        if (StringUtils.isNotBlank(newTable) && !validTables.isEmpty()) {
            String cleanNewTable = cleanTableName(newTable);
            boolean tableMatches = validTables.contains(cleanNewTable);
            if (!tableMatches) {
                log.warn("LLMSqlCorrector: proposed SQL table [{}] does not match dataset [{}] or original table (valid: {}). Rejecting correction. Proposed SQL: {}",
                        newTable,
                        semanticParseInfo.getDataSet() != null ? semanticParseInfo.getDataSet().getName() : semanticParseInfo.getDataSetId(),
                        validTables, candidateSql);
                return;
            }
        }

        log.info("LLMSqlCorrector: successfully corrected SQL from [{}] to [{}]", originalSql, candidateSql);
        semanticParseInfo.getSqlInfo().setCorrectedS2SQL(candidateSql);
    }

    private Prompt generatePrompt(ChatQueryContext chatQueryContext, SemanticParseInfo semanticParseInfo,
            String promptTemplate, Text2SQLExemplar exemplar) {
        String queryText = chatQueryContext.getRequest().getQueryText();
        String currentSql = semanticParseInfo.getSqlInfo().getCorrectedS2SQL();
        if (StringUtils.isBlank(currentSql)) {
            currentSql = semanticParseInfo.getSqlInfo().getParsedS2SQL();
        }
        String schema = (exemplar != null && exemplar.getDbSchema() != null)
                ? exemplar.getDbSchema() : "";
        if (StringUtils.isBlank(schema) && semanticParseInfo.getDataSetId() != null) {
            DataSetSchema dsSchema = chatQueryContext.getDataSetSchema(semanticParseInfo.getDataSetId());
            if (dsSchema != null) {
                schema = "Table=[" + (semanticParseInfo.getDataSet() != null
                        ? semanticParseInfo.getDataSet().getName() : dsSchema.getDataSetId()) + "]";
            }
        }

        String sideInfo = resolveSideInfo(chatQueryContext, semanticParseInfo, exemplar);
        String schemaWithSideInfo = StringUtils.isNotBlank(sideInfo)
                ? (StringUtils.isNotBlank(schema) ? schema + ", SideInfo:" + sideInfo : "SideInfo:" + sideInfo)
                : schema;

        Map<String, Object> variable = new HashMap<>();
        variable.put("question", queryText);
        variable.put("query", queryText);
        variable.put("sql", currentSql);
        variable.put("inputSql", currentSql);
        variable.put("input_sql", currentSql);
        variable.put("schema", schemaWithSideInfo);
        variable.put("sideInfo", sideInfo);
        variable.put("currentDate", LocalDate.now().toString());

        String effectiveTemplate = promptTemplate;
        if (StringUtils.isNotBlank(effectiveTemplate)) {
            boolean hasSql = effectiveTemplate.contains("{{sql}}")
                    || effectiveTemplate.contains("{sql}")
                    || effectiveTemplate.contains("{{inputSql}}")
                    || effectiveTemplate.contains("{{input_sql}}");
            if (!hasSql) {
                effectiveTemplate = effectiveTemplate
                        + "\n\n# 输入\n- **用户问题**：{{question}}\n- **Schema**：{{schema}}\n- **待修正SQL**：{{sql}}\n";
            }
        }

        String datasetProfile = resolveDatasetProfile(chatQueryContext, semanticParseInfo);
        return PromptRegistry.getInstance()
                .render(APP_KEY, datasetProfile, effectiveTemplate, variable)
                .toLangChainPrompt();
    }

    private String resolveDatasetProfile(ChatQueryContext chatQueryContext,
            SemanticParseInfo semanticParseInfo) {
        if (!PromptScopeContext.isAutoDetectBySchema() || semanticParseInfo == null
                || semanticParseInfo.getDataSetId() == null) {
            return null;
        }
        DataSetSchema dsSchema = chatQueryContext.getDataSetSchema(semanticParseInfo.getDataSetId());
        if (dsSchema == null) {
            return null;
        }
        java.util.List<String> terms = new java.util.ArrayList<>();
        if (dsSchema.getDataSet() != null && StringUtils.isNotBlank(dsSchema.getDataSet().getName())) {
            terms.add(dsSchema.getDataSet().getName());
        }
        if (dsSchema.getMetrics() != null) {
            dsSchema.getMetrics().forEach(m -> {
                if (m != null && StringUtils.isNotBlank(m.getName())) {
                    terms.add(m.getName());
                }
            });
        }
        if (dsSchema.getDimensions() != null) {
            dsSchema.getDimensions().forEach(d -> {
                if (d != null && StringUtils.isNotBlank(d.getName())) {
                    terms.add(d.getName());
                }
            });
        }
        return SchemaLanguageDetector.detectProfile(terms);
    }

    private String resolveSideInfo(ChatQueryContext chatQueryContext,
            SemanticParseInfo semanticParseInfo, Text2SQLExemplar exemplar) {
        if (exemplar != null && StringUtils.isNotBlank(exemplar.getSideInfo())) {
            return exemplar.getSideInfo().trim();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("CurrentDate=[").append(LocalDate.now()).append("]");
        if (chatQueryContext != null && semanticParseInfo != null
                && semanticParseInfo.getDataSetId() != null) {
            String latestDataTime = chatQueryContext.getLatestDataTime(semanticParseInfo.getDataSetId());
            if (StringUtils.isNotBlank(latestDataTime)) {
                sb.append(", LatestDataTime=[").append(latestDataTime).append("]");
            }
        }
        return sb.toString();
    }

    private String cleanTableName(String table) {
        if (table == null) {
            return "";
        }
        return table.replace("`", "").replace("\"", "").replace("'", "").trim().toLowerCase();
    }
}
