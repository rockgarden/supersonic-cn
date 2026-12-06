package com.tencent.supersonic.common.trace;

import com.tencent.supersonic.common.prompt.PromptScopeContext;
import com.tencent.supersonic.common.prompt.PromptSource;
import com.tencent.supersonic.common.prompt.PromptTraceContext;
import com.tencent.supersonic.common.prompt.RenderedPrompt;
import com.tencent.supersonic.common.util.KeyPipelineLogUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class PipelineTraceTest {

    private static final Logger TEST_LOG = LoggerFactory.getLogger(PipelineTraceTest.class);

    @AfterEach
    void tearDown() {
        PipelineTraceContext.clear();
        PromptScopeContext.clear();
        PromptTraceContext.clear();
    }

    @Test
    void disabledScopeIsNoop() {
        try (PipelineTraceContext.SessionScope scope = PipelineTrace.open("PARSE", "解析", false)) {
            assertFalse(scope.isActive());
            assertFalse(PipelineTrace.isActive());
            assertNull(scope.getRoot());
            PipelineTrace.runSpi("MAPPING", new Object(), () -> true, () -> {
                PipelineTrace.attr("k", "v");
            });
            assertNull(scope.finish());
        }
    }

    @Test
    void spiAndLlmAutoHookAndThreadPropagation() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (PipelineTraceContext.SessionScope scope = PipelineTrace.open("PARSE", "解析", true)) {
            assertTrue(PipelineTrace.isActive());

            PipelineTrace.runSpi("MAPPING", "SkippedDummy", () -> false, () -> fail("should not run"));
            PipelineTrace.runSpi("PARSING", this, () -> true, () -> {
                PipelineTrace.summary("解析完成");
                PipelineTrace.sqlDiff("S2SQL 修正", "SELECT a FROM t", "SELECT b FROM t");

                RenderedPrompt rendered = RenderedPrompt.builder()
                        .promptId("S2SQL_PARSER")
                        .profile("zh-cn")
                        .source(PromptSource.BUILTIN_PROFILE)
                        .contentHash("abcd1234")
                        .text("prompt with Bearer abcdefgh12345678")
                        .build();
                PromptTraceContext.record(rendered);
                KeyPipelineLogUtils.logTimedCall(TEST_LOG, "S2SQL_PARSER", "销售额",
                        rendered.getText(), "SELECT b FROM t", System.currentTimeMillis() - 15);

                CompletableFuture<Void> child = CompletableFuture.runAsync(
                        PromptScopeContext.wrap(() -> PipelineTrace.span("SUB", "ChildWorker",
                                "SUB_QUESTION", () -> PipelineTrace.attr("worker", true))),
                        pool);
                child.join();
            });

            TraceNode root = scope.finish();
            assertNotNull(root);
            assertEquals(2, root.getChildren().size());
            assertEquals(TraceNode.TraceStatus.SKIPPED, root.getChildren().get(0).getStatus());

            TraceNode parsing = root.getChildren().get(1);
            assertEquals("PipelineTraceTest", parsing.getName());
            assertEquals("解析完成", parsing.getSummary());
            assertEquals(1, parsing.getArtifacts().size());
            assertEquals("sql_diff", parsing.getArtifacts().get(0).getType());

            assertEquals(2, parsing.getChildren().size());
            TraceNode llmNode = parsing.getChildren().get(0);
            assertEquals("LLM", llmNode.getKind());
            assertEquals("S2SQL_PARSER", llmNode.getName());
            @SuppressWarnings("unchecked")
            Map<String, Object> llmPayload = (Map<String, Object>) llmNode.getArtifacts().get(0).getData();
            assertTrue(String.valueOf(llmPayload.get("request")).contains("Bearer ***"));

            TraceNode childNode = parsing.getChildren().get(1);
            assertEquals("ChildWorker", childNode.getName());
            assertEquals(Boolean.TRUE, childNode.getAttrs().get("worker"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sanitizesSensitiveKeysAndTruncatesLongStrings() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("apiKey", "sk-1234567890abcdef");
        raw.put("modelName", "gpt-4o");
        raw.put("longText", "a".repeat(2000));

        @SuppressWarnings("unchecked")
        Map<String, Object> sanitized = (Map<String, Object>) PipelineTraceContext.sanitize(raw, 600);
        assertEquals("***", sanitized.get("apiKey"));
        assertEquals("gpt-4o", sanitized.get("modelName"));
        String truncated = (String) sanitized.get("longText");
        assertTrue(truncated.contains("truncated"));
        assertTrue(truncated.length() < 700);
    }
}
