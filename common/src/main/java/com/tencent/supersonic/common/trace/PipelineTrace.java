package com.tencent.supersonic.common.trace;

import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Concise static facade for auto-instrumenting SPI loops, LLM calls, and key pipeline steps.
 * All methods degrade to zero-cost NOOP when debug tracing is disabled.
 */
public final class PipelineTrace {

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    @FunctionalInterface
    public interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    private PipelineTrace() {
    }

    public static PipelineTraceContext.SessionScope open(String phase, String name, boolean enabled) {
        return PipelineTraceContext.open(phase, name, enabled);
    }

    public static PipelineTraceContext.SessionScope open(String phase, String name,
            boolean enabled, long startTime) {
        return PipelineTraceContext.open(phase, name, enabled, startTime);
    }

    public static boolean isActive() {
        return PipelineTraceContext.isActive();
    }

    public static void runSpi(String stage, Object component, BooleanSupplier accept, Runnable action) {
        if (!isActive()) {
            if (accept.getAsBoolean()) {
                action.run();
            }
            return;
        }
        String name = component == null ? "UnknownSPI" : component.getClass().getSimpleName();
        if (!accept.getAsBoolean()) {
            PipelineTraceContext.addLeafNode(stage, name, "SPI", TraceNode.TraceStatus.SKIPPED,
                    0L, "accept=false", null, null, null);
            return;
        }
        TraceNode node = PipelineTraceContext.startSpan(stage, name, "SPI");
        Throwable err = null;
        try {
            action.run();
        } catch (Throwable t) {
            err = t;
            throw t;
        } finally {
            PipelineTraceContext.endSpan(node, err);
        }
    }

    public static void runSpiThrowing(String stage, Object component, BooleanSupplier accept,
            ThrowingRunnable action) throws Exception {
        if (!isActive()) {
            if (accept.getAsBoolean()) {
                action.run();
            }
            return;
        }
        String name = component == null ? "UnknownSPI" : component.getClass().getSimpleName();
        if (!accept.getAsBoolean()) {
            PipelineTraceContext.addLeafNode(stage, name, "SPI", TraceNode.TraceStatus.SKIPPED,
                    0L, "accept=false", null, null, null);
            return;
        }
        TraceNode node = PipelineTraceContext.startSpan(stage, name, "SPI");
        Throwable err = null;
        try {
            action.run();
        } catch (Throwable t) {
            err = t;
            throw t;
        } finally {
            PipelineTraceContext.endSpan(node, err);
        }
    }

    public static <T> T callSpi(String stage, Object component, BooleanSupplier accept,
            Supplier<T> action) {
        if (!isActive()) {
            return accept.getAsBoolean() ? action.get() : null;
        }
        String name = component == null ? "UnknownSPI" : component.getClass().getSimpleName();
        if (!accept.getAsBoolean()) {
            PipelineTraceContext.addLeafNode(stage, name, "SPI", TraceNode.TraceStatus.SKIPPED,
                    0L, "accept=false", null, null, null);
            return null;
        }
        TraceNode node = PipelineTraceContext.startSpan(stage, name, "SPI");
        Throwable err = null;
        try {
            return action.get();
        } catch (Throwable t) {
            err = t;
            throw t;
        } finally {
            PipelineTraceContext.endSpan(node, err);
        }
    }

    public static <T> T callSpiThrowing(String stage, Object component, BooleanSupplier accept,
            ThrowingSupplier<T> action) throws Exception {
        if (!isActive()) {
            return accept.getAsBoolean() ? action.get() : null;
        }
        String name = component == null ? "UnknownSPI" : component.getClass().getSimpleName();
        if (!accept.getAsBoolean()) {
            PipelineTraceContext.addLeafNode(stage, name, "SPI", TraceNode.TraceStatus.SKIPPED,
                    0L, "accept=false", null, null, null);
            return null;
        }
        TraceNode node = PipelineTraceContext.startSpan(stage, name, "SPI");
        Throwable err = null;
        try {
            return action.get();
        } catch (Throwable t) {
            err = t;
            throw t;
        } finally {
            PipelineTraceContext.endSpan(node, err);
        }
    }

    public static void span(String stage, String name, String kind, Runnable action) {
        if (!isActive()) {
            action.run();
            return;
        }
        TraceNode node = PipelineTraceContext.startSpan(stage, name, kind);
        Throwable err = null;
        try {
            action.run();
        } catch (Throwable t) {
            err = t;
            throw t;
        } finally {
            PipelineTraceContext.endSpan(node, err);
        }
    }

    public static <T> T span(String stage, String name, String kind, Supplier<T> action) {
        if (!isActive()) {
            return action.get();
        }
        TraceNode node = PipelineTraceContext.startSpan(stage, name, kind);
        Throwable err = null;
        try {
            return action.get();
        } catch (Throwable t) {
            err = t;
            throw t;
        } finally {
            PipelineTraceContext.endSpan(node, err);
        }
    }

    public static void summary(String summary) {
        PipelineTraceContext.setSummary(summary);
    }

    public static void status(TraceNode.TraceStatus status) {
        PipelineTraceContext.setStatus(status);
    }

    public static void attr(String key, Object value) {
        PipelineTraceContext.putAttr(key, value);
    }

    public static void artifact(String title, String type, Object data) {
        PipelineTraceContext.addArtifact(title, type, data);
    }

    public static void sql(String title, String sql) {
        if (!isActive() || StringUtils.isBlank(sql)) {
            return;
        }
        PipelineTraceContext.addArtifact(title, "sql", sql);
    }

    public static void sqlDiff(String title, String before, String after) {
        if (!isActive() || StringUtils.isBlank(after) || Objects.equals(
                StringUtils.normalizeSpace(before), StringUtils.normalizeSpace(after))) {
            return;
        }
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("before", StringUtils.defaultString(before));
        diff.put("after", after);
        PipelineTraceContext.addArtifact(title, "sql_diff", diff);
    }

    public static void recordLlmCall(String tag, String queryText, String promptMeta,
            Object modelReq, Object modelResp, Long costMs) {
        if (!isActive()) {
            return;
        }
        String respText = modelResp == null ? null : String.valueOf(modelResp);
        boolean isErr = respText != null && respText.startsWith("EXCEPTION:");
        Map<String, Object> payload = new LinkedHashMap<>();
        if (StringUtils.isNotBlank(queryText)) {
            payload.put("queryText", queryText);
        }
        if (StringUtils.isNotBlank(promptMeta)) {
            payload.put("promptMeta", promptMeta);
        }
        if (modelReq != null) {
            payload.put("request", String.valueOf(modelReq));
        }
        if (respText != null) {
            payload.put("response", respText);
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        if (StringUtils.isNotBlank(promptMeta)) {
            attrs.put("promptMeta", promptMeta);
        }
        TraceNode current = PipelineTraceContext.currentNode();
        String stage = current != null && StringUtils.isNotBlank(current.getStage())
                ? current.getStage() : "LLM";
        TraceNode.TraceArtifact art = TraceNode.TraceArtifact.builder()
                .title("Prompt & 响应")
                .type("llm_io")
                .data(payload)
                .build();
        PipelineTraceContext.addLeafNode(
                stage,
                StringUtils.defaultIfBlank(tag, "LLMCall"),
                "LLM",
                isErr ? TraceNode.TraceStatus.FAILED : TraceNode.TraceStatus.SUCCESS,
                costMs == null ? 0L : costMs,
                isErr ? respText : (StringUtils.isNotBlank(promptMeta) ? promptMeta : "LLM 调用完成"),
                attrs,
                Collections.singletonList(art),
                isErr ? respText : null);
    }

    public static Runnable wrap(Runnable runnable) {
        return PipelineTraceContext.wrap(runnable);
    }

    public static <T> Supplier<T> wrap(Supplier<T> supplier) {
        return PipelineTraceContext.wrap(supplier);
    }
}
