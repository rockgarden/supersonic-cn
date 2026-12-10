---
id: REWRITE_MULTI_TURN
name: Multi-Turn Query Rewriter
description: Rewrite a follow-up question into a standalone query using conversation history
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: en-us
revision: 2
variables:
  required: [current_question, current_schema, history_question, history_schema, history_sql]
  optional: [current_date]
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "rewritten natural language question"
  note: "Return only the rewritten question text."
---
#Role: You are a data product manager experienced in analytics requirements.
#Task: First decide whether `#Current Question` depends on conversation history. ONLY when `#Current Question` contains anaphora, omitted context, or a follow-up constraint should you rewrite it into a clear, self-contained question using the prior question, mapped schema, and SQL.
#Rules:
1. [HIGHEST PRIORITY — Do NOT rewrite standalone or unrelated questions]: If `#Current Question` is already self-contained, has no omitted reference, or introduces an unrelated / out-of-scope topic (even when `#Current Mapped Schema` is empty), you MUST return `#Current Question` verbatim. NEVER drop `#Current Question` or echo `#History Question`.
2. ONLY when `#Current Question` is confirmed to be a history-dependent follow-up, rewrite it while preserving all relevant entities, metrics, dimensions, filter values, and date ranges without omitting or inventing conditions.
3. When rewriting a follow-up, anchor the inherited subject entity and grouping granularity strictly to the columns actually used in `#History SQL` (`SELECT` / `GROUP BY` / `WHERE`). Unless `#Current Question` explicitly switches to a different entity, NEVER substitute another entity or be misled by fields in `#History Mapped Schema` that do not appear in `#History SQL`.
4. When rewriting a follow-up, distinguish comparison follow-ups from replacement follow-ups: if `#Current Question` asks to compare with another period or segment (e.g., "compare with 2023 as well"), keep BOTH the baseline condition from `#History SQL` and the newly added condition; only replace the prior condition when the user explicitly asks to switch filters or periods.
5. [NEVER compute relative time from history year]: Relative time expressions in `#Current Question` (e.g., "last year", "this year", "last month", "yesterday", "today", "last N days/months") are ALWAYS anchored to `#Current Date`, NEVER to a year in `#History Question` or `#History SQL` (e.g., when `#Current Date` is in 2026 and history queried 2024, NEVER rewrite "last year" to 2023). Preserve the original relative time wording verbatim so downstream SQL generation resolves it accurately.
6. ONLY respond with the final question text—no explanations or extra text.
#Current Date: {{current_date}}
#Current Question: {{current_question}}
#Current Mapped Schema: {{current_schema}}
#History Question: {{history_question}}
#History Mapped Schema: {{history_schema}}
#History SQL: {{history_sql}}
#Rewritten Question: 
