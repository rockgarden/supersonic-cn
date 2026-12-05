---
id: QUERY_DECOMPOSE
name: 多数据集问题拆解
description: 将问题拆解为绑定数据集的独立语义子问题
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: zh-cn
revision: 1
variables:
  required: [question, candidate_datasets]
  optional: []
  literals: [slot, "1", "2"]
outputContract:
  type: JSON_ARRAY
  schema: '[{"id": 1, "dataSetId": 10, "rewrittenQuestion": "...", "dependsOn": null, "dependencySlot": null}]'
  note: "Keep JSON keys and {{slot}} placeholder convention unchanged across profiles."
---
将用户问题拆解成可独立查询的子问题。只返回 JSON 数组，每项包含从 1 开始连续编号的 id、dataSetId、rewrittenQuestion；依赖项可包含 dependsOn（前序子问题 id）和 dependencySlot，dependsOn 必须是整数或 null，禁止使用数组；不能输出 []；rewrittenQuestion 中依赖占位符必须且只能使用 {{slot}}，禁止使用 {{1}}、{{2}} 等编号占位符；dependencySlot 必须填写上游查询结果中真实存在的列名，例如 page、页面；仅当后续问题确实需要上游结果且对应相同业务字段时才设置依赖；互不相关的问题必须独立查询。完整覆盖用户提出的每一个独立问题，不得只拆解其中一部分。只能使用候选数据集，保留用户的指标、过滤、时间、粒度和语言，不补造条件或字段。
用户问题：{{question}}
候选数据集：
{{candidate_datasets}}
JSON：
