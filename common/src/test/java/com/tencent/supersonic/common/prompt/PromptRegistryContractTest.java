package com.tencent.supersonic.common.prompt;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CI contract tests validating all 28 built-in prompt templates (26 prompts + 2 fragments)
 * across default, zh-cn, and en-us profiles.
 */
class PromptRegistryContractTest {

    private static final List<String> ALL_MANAGED_PROMPT_IDS = List.of(
            // Chat (13)
            "S2SQL_PARSER",
            "S2SQL_CORRECTOR",
            "PHYSICAL_SQL_CORRECTOR",
            "UNIT_COMPLETION_PARSER",
            "INTENT_ANALYSIS",
            "QUERY_CLARIFICATION",
            "QUERY_DECOMPOSE",
            "QUERY_DECOMPOSE_NECESSITY",
            "REWRITE_MULTI_TURN",
            "SMALL_TALK",
            "DATA_INTERPRETER",
            "REWRITE_ERROR_MESSAGE",
            "MEMORY_REVIEW",
            // Mapper (5)
            "DATASET_MATCH",
            "DECOMPOSE_DATASET_MATCH",
            "METRIC_DIMENSION_MATCH",
            "REFINE_DATASET",
            "EMBEDDING_LLM_FILTER",
            // Headless (8)
            "BUILD_DATA_MODEL",
            "MODEL_SMART_SAVE",
            "DIMENSION_DESC",
            "METRIC_DESC",
            "DATASET_DESC",
            "MODEL_DESC",
            "NAME_ALIAS",
            "VALUE_ALIAS",
            // Dynamic fragments (2)
            "DECOMPOSE_COVERAGE_SUFFIX",
            "DECOMPOSE_UNSUPPORTED_SUFFIX"
    );

    @Test
    void allManagedPromptsExistAndPassContractValidationAcrossProfiles() {
        PromptRegistry registry = new PromptRegistry();
        PromptSnapshot snapshot = registry.getSnapshot();

        assertTrue(snapshot.getAvailableProfiles().containsAll(List.of("default", "zh-cn", "en-us")));
        assertEquals(ALL_MANAGED_PROMPT_IDS.size(), snapshot.allPromptIds().size());

        for (String id : ALL_MANAGED_PROMPT_IDS) {
            PromptDefinition def = snapshot.resolve(id, PromptRegistry.DEFAULT_PROFILE)
                    .orElseThrow(() -> new AssertionError("Missing built-in default prompt: " + id));
            List<String> errors = PromptContractValidator.validateDefinition(def);
            assertTrue(errors.isEmpty(),
                    "Default prompt contract violation for " + id + ": " + errors);
            assertNotNull(def.getContentHash());
            assertEquals(8, def.getContentHash().length());
        }

        for (String profile : snapshot.getAvailableProfiles()) {
            for (String id : snapshot.allPromptIds()) {
                PromptDefinition resolved = snapshot.resolve(id, profile).orElseThrow();
                List<String> errors = PromptContractValidator.validateDefinition(resolved);
                assertTrue(errors.isEmpty(),
                        "Contract violation for " + id + " in profile " + profile + ": " + errors);

                PromptDefinition base = snapshot.resolve(id, PromptRegistry.DEFAULT_PROFILE)
                        .orElseThrow();
                List<String> compatErrors =
                        PromptContractValidator.validateProfileCompatibility(base, resolved);
                assertTrue(compatErrors.isEmpty(),
                        "Profile compatibility violation for " + id + " in profile " + profile
                                + ": " + compatErrors);

                // Dry-run render with mock values for all declared variables
                Map<String, Object> mockVars = new HashMap<>();
                for (String req : resolved.getRequiredVariables()) {
                    mockVars.put(req, "SAMPLE_" + req);
                }
                for (String opt : resolved.getOptionalVariables()) {
                    mockVars.put(opt, "");
                }
                RenderedPrompt rendered = PromptRenderer.render(resolved, mockVars);
                assertFalse(rendered.getText().isBlank());
                assertTrue(rendered.getEstimatedTokens() > 0);

                // Only declared literal placeholders may remain as {{...}} after rendering
                Set<String> remaining = PromptContractValidator.extractPlaceholders(rendered.getText());
                for (String leftover : remaining) {
                    assertTrue(resolved.getLiteralPlaceholders().contains(leftover),
                            "Unresolved placeholder '{{" + leftover + "}}' in " + id
                                    + " (profile=" + profile + ")");
                }
            }
        }
    }

    @Test
    void enUsAndZhCnProfilesProvideCompleteSuitesAndUnknownProfileFallsBackToDefault() {
        PromptRegistry registry = new PromptRegistry();

        // Both en-us and zh-cn provide complete 28/28 suites
        for (String profile : List.of("en-us", "zh-cn")) {
            for (String id : ALL_MANAGED_PROMPT_IDS) {
                PromptDefinition def = registry.get(id, profile);
                assertEquals(PromptSource.BUILTIN_PROFILE, def.getSource(),
                        "Expected " + profile + " BUILTIN_PROFILE for " + id);
                assertEquals(profile, def.getProfile());
            }
        }

        // Unconfigured profile falls back cleanly to BUILTIN_DEFAULT
        assertEquals(PromptSource.BUILTIN_DEFAULT,
                registry.get("S2SQL_PARSER", "ja-jp").getSource());
        assertEquals(PromptRegistry.DEFAULT_PROFILE,
                registry.get("S2SQL_PARSER", "ja-jp").getProfile());
    }

    @Test
    void nameAliasUsesFieldPlaceholderAndQueryDecomposePreservesLiterals() {
        PromptRegistry registry = new PromptRegistry();

        RenderedPrompt aliasRendered = registry.render("NAME_ALIAS", Map.of(
                "table", "sales",
                "name", "销售额",
                "type", "METRIC",
                "field", "total_revenue",
                "desc", "总销售额"));
        assertTrue(aliasRendered.getText().contains("'field':'total_revenue'"));

        RenderedPrompt decomposeRendered = registry.render("QUERY_DECOMPOSE", Map.of(
                "question", "查销量最高商品的利润",
                "candidate_datasets", "dataSetId=1, name=sales"));
        assertTrue(decomposeRendered.getText().contains("{{slot}}"));
        assertTrue(decomposeRendered.getText().contains("{{1}}"));
        assertTrue(decomposeRendered.getText().contains("{{2}}"));
        assertFalse(decomposeRendered.getText().contains("{{question}}"));
    }
}
