package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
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

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 物理SQL修正器 - 使用LLM优化物理SQL性能
 */
@Slf4j
public class LLMPhysicalSqlCorrector extends BaseSemanticCorrector {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "PHYSICAL_SQL_CORRECTOR";
    private static final String INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    public LLMPhysicalSqlCorrector() {
        ChatAppManager.register(APP_KEY, ChatApp.builder().prompt(INSTRUCTION).name("物理SQL修正")
                .appModule(AppModule.CHAT).description("通过大模型对物理SQL做性能优化").enable(false).build());
    }

    @Data
    @ToString
    static class PhysicalSql {
        @Description("either positive or negative")
        private String opinion;

        @Description("optimized sql if negative")
        private String sql;
    }

    interface PhysicalSqlExtractor {
        PhysicalSql generatePhysicalSql(String text);
    }

    @Override
    public void doCorrect(ChatQueryContext chatQueryContext, SemanticParseInfo semanticParseInfo) {
        if (semanticParseInfo == null || semanticParseInfo.getSqlInfo() == null
                || StringUtils.isBlank(semanticParseInfo.getSqlInfo().getQuerySQL())) {
            return;
        }
        ChatApp chatApp = chatQueryContext.getRequest().getChatAppConfig().get(APP_KEY);
        if (!chatQueryContext.getRequest().getText2SQLType().enableLLM() || Objects.isNull(chatApp)
                || !chatApp.isEnable()) {
            return;
        }

        ChatLanguageModel chatLanguageModel =
                ModelProvider.getChatModel(chatApp.getChatModelConfig());
        PhysicalSqlExtractor extractor =
                AiServices.create(PhysicalSqlExtractor.class, chatLanguageModel);
        Prompt prompt = generatePrompt(chatQueryContext.getRequest().getQueryText(),
                semanticParseInfo, chatApp.getPrompt());
        long startTime = System.currentTimeMillis();
        PhysicalSql physicalSql =
                extractor.generatePhysicalSql(prompt.toUserMessage().singleText());
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "LLMPhysicalSqlCorrector",
                chatQueryContext.getRequest().getQueryText(), prompt.text(), physicalSql, startTime);
        if (physicalSql != null && "NEGATIVE".equalsIgnoreCase(physicalSql.getOpinion())
                && StringUtils.isNotBlank(physicalSql.getSql())) {
            semanticParseInfo.getSqlInfo().setCorrectedQuerySQL(physicalSql.getSql());
        }
    }

    private Prompt generatePrompt(String queryText, SemanticParseInfo semanticParseInfo,
            String promptTemplate) {
        Map<String, Object> variable = new HashMap<>();
        variable.put("question", queryText);
        variable.put("sql", semanticParseInfo.getSqlInfo().getQuerySQL());

        return PromptRegistry.getInstance()
                .render(APP_KEY, null, promptTemplate, variable)
                .toLangChainPrompt();
    }
}
