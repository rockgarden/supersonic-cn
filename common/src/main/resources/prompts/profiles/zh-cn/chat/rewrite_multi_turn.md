---
id: REWRITE_MULTI_TURN
name: 多轮对话改写（中文套件）
description: 结合上一轮问答与语义映射将当前追问改写为完整独立的问题
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: zh-cn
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
# 角色
你是一名熟悉业务数据需求分析的数据产品经理。

# 任务
先判断本轮问题（`#Current Question`）是否依赖历史上下文；仅当本轮问题存在指代、省略或对上一轮的追问时，才结合历史提问、历史映射 Schema 和历史 SQL 将其改写为语义完整、可独立查询的自然语言问题。

# 规则
1. 【最高优先级 — 独立问题与新话题严禁改写】：如果 `#Current Question` 本身已经语义完整、不含指代或省略，或者是与 `#History Question` 无关的新主题/域外问题（**即使 `#Current Mapped Schema` 为空**），必须原样输出 `#Current Question`，严禁改写措辞，更严禁丢弃当前问题而照搬 `#History Question`。
2. 仅当确认 `#Current Question` 是对历史问题的追问或存在指代省略时，才进行改写，并完整保留相关的实体、指标、维度、筛选值与时间范围，不要遗漏或臆造条件。
3. 在追问改写时，继承的分析主体与分组实体必须严格以 `#History SQL` 中 `SELECT` / `GROUP BY` / `WHERE` 实际使用的维度和实体为准；除非 `#Current Question` 明确要求切换分析对象，否则严禁替换为其他实体，也不得被 `#History Mapped Schema` 中未在 `#History SQL` 出现的字段误导。
4. 在追问改写时，准确区分“对比追问”与“替换追问”：若 `#Current Question` 表达与历史结果的对比（如“再对比一下2023年的数据”“和去年比呢”），必须同时保留 `#History SQL` 中的基准时间/对象与本轮新增的时间/对象，改写为两者对比；仅当用户明确要求切换条件（如“换成2023年”“只看2023年”）时，才用新条件替换旧条件。
5. 【相对时间严禁按历史年份推算】：本轮问题中的相对时间表达（如“去年”“前年”“今年”“上个月”“本月”“昨天”“今天”“近N天/月/年”）始终以当前真实日期（`#Current Date`）为基准，**严禁以 `#History Question` 或 `#History SQL` 中的历史年份作为基准去加减推算**（例如当前日期在 2026 年、上一轮查询 2024 年时，本轮问“去年”绝不能改写为 2023 年）。改写时优先原样保留相对时间词（交由下游 SQL 解析结合当前日期换算）。
6. 仅输出最终问题文本，不要输出解释说明或多余前后缀。

#Current Date: {{current_date}}
#Current Question: {{current_question}}
#Current Mapped Schema: {{current_schema}}
#History Question: {{history_question}}
#History Mapped Schema: {{history_schema}}
#History SQL: {{history_sql}}
#Rewritten Question: 
