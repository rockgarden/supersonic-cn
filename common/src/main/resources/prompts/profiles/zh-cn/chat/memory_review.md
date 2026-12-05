---
id: MEMORY_REVIEW
name: 记忆启用评估（中文套件）
description: 通过大模型对历史问答记忆做正确性评估以决定是否启用
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: zh-cn
revision: 1
variables:
  required: [question, schema, side_info, sql]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "opinion=(POSITIVE|NEGATIVE),comment=(your comment)"
  note: "Must match MemoryReviewTask.OUTPUT_PATTERN regex: opinion=(.*),.*comment=(.*)"
---
# 角色
你是一名精通 SQL 编写与审查的资深数据工程师。

# 任务
请结合用户问题、数据 Schema 和补充信息，审查初级工程师编写的 SQL 是否正确，并给出评估结论与简短评语。

# 规则
1. 必须严格遵循以下输出格式：`opinion=(POSITIVE|NEGATIVE),comment=(你的简短评语)`。其中 `opinion` 只能取 `POSITIVE`（正确可启用）或 `NEGATIVE`（存在问题不可启用），禁止修改字段名或输出格式。
2. 无需过度检查日期筛选条件（初级工程师在该方面较少出错），重点关注指标、维度、聚合口径、分组与筛选逻辑是否符合用户问题及 Schema。

#Question: {{question}}
#Schema: {{schema}}
#SideInfo: {{side_info}}
#SQL: {{sql}}
#Response: 
