package com.tencent.supersonic.chat.server.processor.parse;

import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.api.pojo.IntentDecision;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import com.tencent.supersonic.common.prompt.PromptRegistry;
import com.tencent.supersonic.common.trace.PipelineTrace;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.server.utils.ModelConfigHelper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.input.Prompt;
import dev.langchain4j.model.input.PromptTemplate;
import dev.langchain4j.model.output.Response;
import com.tencent.supersonic.common.langchain4j.provider.ModelProvider;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * ErrorMsgRewriteProcessor rewrites error message to make it more readable to the users.
 **/
public class ErrorMsgRewriteProcessor implements ParseResultProcessor {

    private static final Logger keyPipelineLog = LoggerFactory.getLogger("keyPipeline");

    public static final String APP_KEY = "REWRITE_ERROR_MESSAGE";
    private static final String REWRITE_ERROR_MESSAGE_INSTRUCTION =
            PromptRegistry.getInstance().getTemplate(APP_KEY);

    public ErrorMsgRewriteProcessor() {
        ChatAppManager.register(APP_KEY,
                ChatApp.builder().prompt(REWRITE_ERROR_MESSAGE_INSTRUCTION).name("异常提示改写")
                        .appModule(AppModule.CHAT).description("通过大模型将异常信息改写为更友好和引导性的提示用语")
                        .enable(true).build());
    }

    @Override
    public boolean accept(ParseContext parseContext) {
        // 非数据查询 / 超出数据范围的拒答已携带各自的业务简介，无需再用 LLM 改写（
        // 否则会把中文"无匹配数据集"改写为误导性的英文引导语）。
        IntentDecision.BizStatus bizStatus = parseContext.getResponse().getBizStatus();
        if (bizStatus == IntentDecision.BizStatus.NON_DATA_QUERY
                || bizStatus == IntentDecision.BizStatus.OUT_OF_SCOPE
                || (bizStatus == IntentDecision.BizStatus.NEED_CLARIFICATION
                        && parseContext.getResponse().getClarification() != null)) {
            return false;
        }
        ChatApp chatApp = parseContext.getAgent().getChatAppConfig().get(APP_KEY);
        return StringUtils.isNotBlank(parseContext.getResponse().getErrorMsg())
                && Objects.nonNull(chatApp) && chatApp.isEnable();
    }

    @Override
    public void process(ParseContext parseContext) {
        String errMsg = parseContext.getResponse().getErrorMsg();
        PipelineTrace.artifact("原始系统异常 (改写前)", "text", errMsg);
        ChatApp chatApp = parseContext.getAgent().getChatAppConfig().get(APP_KEY);
        Map<String, Object> variables = new HashMap<>();
        variables.put("user_question", parseContext.getRequest().getQueryText());
        variables.put("system_message", errMsg);

        StringBuilder exampleStr = new StringBuilder();
        if (parseContext.getResponse().getUsedExemplars() != null) {
            parseContext.getResponse().getUsedExemplars().forEach(e -> exampleStr.append(String
                    .format("<Question:{%s},Schema:{%s}> ", e.getQuestion(), e.getDbSchema())));
        }
        if (parseContext.getAgent().getExamples() != null) {
            parseContext.getAgent().getExamples()
                    .forEach(e -> exampleStr.append(String.format("<Question:{%s}> ", e)));
        }
        variables.put("examples", exampleStr);

        Prompt prompt = PromptRegistry.getInstance()
                .render(APP_KEY, null, chatApp.getPrompt(), variables)
                .toLangChainPrompt();
        ChatLanguageModel chatLanguageModel =
                ModelProvider.getChatModel(ModelConfigHelper.getChatModelConfig(chatApp));
        long startTime = System.currentTimeMillis();
        Response<AiMessage> response = chatLanguageModel.generate(prompt.toUserMessage());
        String rewrittenMsg = response.content().text();
        parseContext.getResponse().setErrorMsg(rewrittenMsg);
        parseContext.getResponse().setState(ParseResp.ParseState.FAILED);
        KeyPipelineLogUtils.logTimedCall(keyPipelineLog, "ErrorMessageProcessor",
                parseContext.getRequest().getQueryText(), prompt.text(), rewrittenMsg, startTime);
        PipelineTrace.summary("已改写异常提示（原错误已保留在产物中）");
    }

}
