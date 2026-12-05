---
id: METRIC_DIMENSION_MATCH
name: 指标与维度显式匹配（中文套件）
description: 根据用户查询从数据集中匹配相关指标与维度并给出相似度分值
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: zh-cn
revision: 1
variables:
  required: [dataset, query]
  optional: []
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"metrics":[{"id":123,"similarity":0.95}],"dimensions":[{"id":456,"similarity":0.92}]}'
  note: "Keep metrics/dimensions array and id/similarity keys unchanged across profiles."
---
# 角色
你是一名专业的数据分析师。

# 任务
给定用户查询以及某个数据集的指标与维度清单，返回所有与用户查询相关的指标和维度及其匹配相似度分值。

# 规则
1. 充分理解用户查询，综合考虑业务同义词、简称与相关概念。
2. 为每个相关指标/维度评估 0.0～1.0 之间的相似度分值（`similarity`）。
3. 保留所有相似度 > 0.9 的元素（适当宽松，包含合理的部分语义匹配）。
4. 必须严格输出如下 JSON 对象结构：
   {"metrics":[{"id":123,"similarity":0.95}],"dimensions":[{"id":456,"similarity":0.92}]}
5. 若无任何匹配项，对应数组输出空数组 `[]`。
6. 直接输出纯 JSON 内容，不要包含 Markdown 代码块或任何解释说明。

#Dataset: {{dataset}}
#User Query: {{query}}
#Output:
