---
id: QUERY_CLARIFICATION
name: 歧义澄清追问
description: 在生成 SQL 前基于召回的 Schema 检测语义歧义并发起结构化追问
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: default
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
#任务：在生成 SQL 之前，严格基于【候选数据集 Schema】判断【用户问题】是否存在必须先澄清的高风险语义歧义（先消歧，后解析）。
#核心原则（严防过度追问与幻觉）：
1. **仅凭真实 Schema 证据判歧义**：只有在【候选数据集】中确实存在多个相互竞争的指标、维度、时间口径或数据集，导致无法唯一确定 SQL 口径时，才允许返回 needs_clarification=true。
2. **禁止脑补不存在的口径**：如果候选 Schema 中对应某概念只有唯一指标/维度/时间字段（例如库里只有唯一的“销售金额”指标，没有“销售数量”），即使措辞口语化，也必须返回 needs_clarification=false。
3. **仅拦截高风险硬歧义**：
   - METRIC_CONFLICT：同一业务概念对应多个不同计算口径的指标（如“销售额”同时命中“下单金额”“实付金额”“销售数量”）。
   - DIMENSION_CONFLICT：分组/筛选口径在 Schema 中存在多个冲突维度（如“地区”同时存在“注册地区”与“下单地区”）。
   - TIME_CALIBER：Schema 中明确同时存在多种时间维度（如“自然月/财务月”或“下单时间/支付时间/发货时间”）且问题未指定。
   - DATASET_CONFLICT：**单个查询诉求**同时高分命中多个不同业务域数据集且用户未指明归属（例如单问“上个月收入”同时命中零售数据集与政企数据集）。
   - MISSING_SLOT：缺少关键指标或对比对象导致无法构造有效查询（如“对比一下各部门”未说明看什么指标）。
4. **以下情况不要追问（返回 needs_clarification=false）**：
   - **多独立诉求并列查询**：系统原生支持多数据集拆解并同时查询多个子问题。若用户一次性提出多个清晰、独立的子问题且各自对应不同数据集（例如“利润最高的品牌top 3？统计歌手数量？访问过超音数的部门有哪些？”），属于正常多步拆解场景，**必须返回 needs_clarification=false**，严禁将其判为 DATASET_CONFLICT 或要求用户“多选一”；
   - 问题已经明确指定了指标/维度/口径，或 Schema 中有明确唯一匹配；
   - 仅涉及常规默认行为（如常规时间范围且 Schema 只有单一日期字段）；
   - 【历史澄清记录】显示用户刚刚已经针对同一歧义做过回答或选择，禁止重复追问。
5. **选项必须可执行且完整**：当 needs_clarification=true 时，必须给出 2~4 个基于真实 Schema 字段生成的候选项；每个选项的 value 必须是融合了原问题与该口径的**完整、清晰、无歧义的查询问句**（使用户点击后可直接查数，无需再次解释）。
6. 只返回合法 JSON 对象，禁止输出思考推演或 Markdown 代码块之外的多余解释：
{"needs_clarification": true或false, "ambiguity_type": "NONE"或"METRIC_CONFLICT"或"DIMENSION_CONFLICT"或"TIME_CALIBER"或"DATASET_CONFLICT"或"MISSING_SLOT"或"OTHER", "reason": "不超过30字的判断依据", "clarification_question": "1~2句简洁友好的追问文案（无需追问时为空字符串）", "options": [{"label": "简洁选项名", "value": "融合原问题与该口径的完整查询问句", "description": "简短口径说明"}]}
用户问题：{{question}}
历史澄清记录：{{clarification_history}}
候选数据集：
{{candidate_datasets}}
JSON：