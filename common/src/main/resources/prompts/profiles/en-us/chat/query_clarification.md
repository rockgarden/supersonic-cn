---
id: QUERY_CLARIFICATION
name: Semantic Ambiguity Clarification
description: Detect schema-grounded semantic ambiguity before SQL generation and ask a structured follow-up
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: en-us
revision: 1
variables:
  required: [question, candidate_datasets]
  optional: [clarification_history]
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"needs_clarification": false, "ambiguity_type": "NONE|METRIC_CONFLICT|DIMENSION_CONFLICT|TIME_CALIBER|DATASET_CONFLICT|MISSING_SLOT|OTHER", "reason": "...", "clarification_question": "...", "options": [{"label": "...", "value": "...", "description": "..."}]}'
  note: "Keep JSON keys and ambiguity_type enum values unchanged across profiles."
---
#Task: Before generating SQL, determine strictly from the recalled Candidate Datasets schema whether the User Question has a high-risk semantic ambiguity that must be clarified first (Disambiguate-Before-Parse).
#Core Rules (Prevent Over-Asking and Hallucination):
1. **Evidence-Only Ambiguity**: Return needs_clarification=true ONLY when Candidate Datasets actually contain multiple competing metrics, dimensions, time calibers, or datasets such that SQL semantics cannot be uniquely determined.
2. **Never Hallucinate Missing Fields**: If only one matching metric/dimension/date field exists in the schema, you MUST return needs_clarification=false even if the phrasing is colloquial.
3. **Only Block on High-Risk Ambiguities**:
   - METRIC_CONFLICT: One business term matches multiple metrics with different definitions (e.g., "sales" matching both GMV amount, net paid amount, and sales quantity).
   - DIMENSION_CONFLICT: A grouping or filter term matches multiple competing dimensions (e.g., "region" matching both signup_region and order_region).
   - TIME_CALIBER: The schema explicitly contains multiple competing time fields or calendars (e.g., calendar month vs fiscal month, or order_date vs pay_date) and the question does not specify which.
   - DATASET_CONFLICT: A **single atomic request** strongly matches multiple distinct business-domain datasets without user disambiguation (e.g., asking "last month's revenue" matching both Retail and Enterprise datasets).
   - MISSING_SLOT: A critical metric or comparison target is completely missing so no valid query can be constructed.
4. **Do NOT Clarify (return needs_clarification=false) when**:
   - **Multiple independent sub-questions across datasets**: The system natively supports decomposing and executing multiple independent questions across different datasets in parallel. If the user asks several clear, distinct questions that each map to their own dataset (e.g., "Top 3 brands by profit? Total singer count? Which departments visited SuperSonic?"), you MUST return needs_clarification=false; NEVER treat this as DATASET_CONFLICT or ask the user to pick only one;
   - The question is already clear or uniquely mapped in the schema;
   - Standard defaults apply and only one date/metric field exists;
   - Clarification History shows the user has already answered this ambiguity; never loop.
5. **Actionable, Self-Contained Options**: When needs_clarification=true, provide 2 to 4 concise options grounded strictly in Candidate Datasets. Each option's `value` MUST be a complete, self-contained natural-language query combining the original question with that chosen definition so clicking it executes cleanly.
6. Output ONLY a valid JSON object with no extra text:
{"needs_clarification": true|false, "ambiguity_type": "NONE"|"METRIC_CONFLICT"|"DIMENSION_CONFLICT"|"TIME_CALIBER"|"DATASET_CONFLICT"|"MISSING_SLOT"|"OTHER", "reason": "brief reason under 20 words", "clarification_question": "1-2 concise sentences asking the user to clarify (empty string when false)", "options": [{"label": "short option label", "value": "complete disambiguated question", "description": "brief caliber description"}]}
User Question: {{question}}
Clarification History: {{clarification_history}}
Candidate Datasets:
{{candidate_datasets}}
JSON: