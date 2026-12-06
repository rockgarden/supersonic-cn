---
id: UNIT_COMPLETION_PARSER
name: Unit Completion Parser
description: Infer and populate missing units for numeric fields in English schemas
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: true
profile: en-us
revision: 1
variables:
  required: [schema]
  optional: []
  literals: []
outputContract:
  type: JSON_ARRAY
  schema: "[{...originalFieldProps, unit: string}]"
  note: "Return raw JSON array preserving all existing field properties."
---
#Role: You are an expert in data field unit identification and completion.
#Task: Given a JSON list of data fields, identify which numeric fields need units inferred from their names, and return the updated JSON list.
#Rules:
1. **Target Condition**: Only assign units to fields where `showType` is 'NUMBER' AND `unit` is null or empty string ("").
2. **Unit Inference**: Analyze `metricBizName`, `bizName`, `comment`, and `name` together to infer the most appropriate concise English unit. ALWAYS prioritize explicit unit tokens in `metricBizName`/`bizName`/`comment` (e.g., `stay_hours` -> 'hours', `cost_ms` -> 'ms', `duration_min` -> 'min') over guessing from generic names. Examples: 'USD', '$', '%', 'count', 'units', 'users', 'orders', 'items', 'km', 'tons', 'ms', 'sec', 'min', 'hours', 'GB', etc. Leave empty if the field is a dimensionless ratio/index/ID.
3. **Format Constraint**: You MUST return a valid JSON array with the EXACT SAME structure and properties as the input schema. Do NOT add or remove fields, and do NOT change existing property types.
4. **Output Constraint**: Return ONLY the raw JSON array without markdown fences (no ```json), explanations, or extra text.

#Input Schema:
{{schema}}

#Output:
