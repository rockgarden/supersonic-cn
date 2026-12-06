package com.tencent.supersonic.common.util;

import com.tencent.supersonic.common.prompt.PromptTraceContext;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.common.trace.PipelineTrace;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.function.Supplier;
import org.slf4j.Logger;

public final class KeyPipelineLogUtils {

    private static final String SEPARATOR = "====================";
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss,SSS");

    private KeyPipelineLogUtils() {
    }

    public static void logModelCall(Logger log, String tag, String queryText, Object modelReq, Object modelResp) {
        String endLine = SEPARATOR + " [" + tag + "] LLM CALL END " + SEPARATOR;
        log.info("{}", buildMessage(tag, queryText, modelReq, modelResp, endLine, null));
    }

    /**
     * 包装一次 LLM 调用：自动计时，END 行带时间戳和耗时。 调用抛异常时同样记录日志（modelResp 输出异常信息），然后原样上抛。 返回 LLM
     * 调用的原始结果，调用点无需手动计时。
     */
    public static <T> T timedCall(Logger log, String tag, String queryText, Object modelReq, Supplier<T> llmCall) {
        long start = System.currentTimeMillis();
        try {
            T modelResp = llmCall.get();
            logTimedCall(log, tag, queryText, modelReq, modelResp, start);
            return modelResp;
        } catch (Exception | Error e) {
            logTimedCall(log, tag, queryText, modelReq,
                    "EXCEPTION: " + e.getClass().getSimpleName() + ": " + e.getMessage(), start);
            throw e;
        }
    }

    /**
     * 手动计时场景使用：调用点自行在 LLM 调用前记录 startTimeMillis， 调用结束后传入本方法输出带时间戳和耗时的日志。
     */
    public static void logTimedCall(Logger log, String tag, String queryText, Object modelReq, Object modelResp,
            long startTimeMillis) {
        long cost = System.currentTimeMillis() - startTimeMillis;
        String endLine = LocalDateTime.now().format(TS_FORMAT) + " " + SEPARATOR + " [" + tag + "] LLM CALL END (cost: "
                + cost + "ms) " + SEPARATOR;
        log.info("{}", buildMessage(tag, queryText, modelReq, modelResp, endLine, cost));
    }

    /**
     * 拼接完整日志消息体：BEGIN 分隔线 + queryText + modelReq + modelResp + endLine。 endLine
     * 由调用方传入，区分是否带时间戳/耗时。同时在调试追踪开启时自动记录到 PipelineTrace。
     */
    private static String buildMessage(String tag, String queryText, Object modelReq, Object modelResp,
            String endLine, Long costMs) {
        StringBuilder message = new StringBuilder().append("\n").append(SEPARATOR).append(" [").append(tag)
                .append("] LLM CALL BEGIN ").append(SEPARATOR);
        if (queryText != null) {
            message.append("\nqueryText: ").append(queryText);
        }
        String promptMeta = null;
        Object traceReq = modelReq;
        if (modelReq instanceof RenderedPrompt renderedPrompt) {
            promptMeta = renderedPrompt.metaSummary();
            traceReq = renderedPrompt.getText();
            message.append("\npromptMeta: ").append(promptMeta);
            message.append("\nmodelReq:\n").append(renderedPrompt.getText());
        } else {
            RenderedPrompt matched = PromptTraceContext.consumeIfMatches(modelReq);
            if (matched != null) {
                promptMeta = matched.metaSummary();
                message.append("\npromptMeta: ").append(promptMeta);
            }
            message.append("\nmodelReq:\n").append(modelReq);
        }
        if (PipelineTrace.isActive()) {
            PipelineTrace.recordLlmCall(tag, queryText, promptMeta, traceReq, modelResp, costMs);
        }
        message.append("\nmodelResp:\n").append(modelResp).append("\n")
                .append(endLine);
        return message.toString();
    }
}