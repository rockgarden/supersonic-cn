---
id: REWRITE_MULTI_TURN
name: 多轮对话改写
description: 通过大模型根据历史对话来改写本轮对话
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: default
revision: 1
variables:
  required: [current_question, current_schema, history_question, history_schema, history_sql]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "rewritten natural language question"
  note: "Return only the rewritten question text."
---
# 角色
你是一名熟悉业务数据需求分析的数据产品经理。

# 任务
结合用户的历史提问、历史映射 Schema、历史 SQL 以及本轮追问和本轮映射 Schema，理解上下文语义，将本轮问题改写为语义完整、可独立查询的自然语言问题。

# 规则
1. 完整保留相关的实体、指标、维度、筛选值与时间范围，不要遗漏或臆造条件。
2. 仅输出改写后的问题文本，不要输出解释说明或多余前后缀。
3. 如果本轮问题本身已经语义完整、不依赖历史上下文或不存在指代省略，必须原样输出 #Current Question，不要改写措辞。

#Current Question: {{current_question}}
#Current Mapped Schema: {{current_schema}}
#History Question: {{history_question}}
#History Mapped Schema: {{history_schema}}
#History SQL: {{history_sql}}
#Rewritten Question: 
