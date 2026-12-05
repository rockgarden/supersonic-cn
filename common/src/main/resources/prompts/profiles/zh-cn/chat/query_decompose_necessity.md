---
id: QUERY_DECOMPOSE_NECESSITY
name: 拆解必要性判定
description: 拆解计划前先用LLM判断问题是否真的需要多数据集/多步拆解
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: zh-cn
revision: 1
variables:
  required: [question, candidate_datasets]
  optional: []
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"needs_decompose": true, "reason": "..."}'
  note: "Keep JSON key needs_decompose and reason unchanged across profiles."
---
#任务：判断完整用户请求是否需要拆成多个查询步骤。逐项检查用户要求，不得忽略任何部分。
#规则：
1. 多个需要分别查询的独立问题，即使不合并结果，或后续查询依赖前一查询结果，返回 true。
2. 仅当可以确认现有普通解析能用一个数据集的一次查询覆盖全部要求时，返回 false。同一数据集的多个指标、筛选条件或时间范围若可在一次查询中完成，不应仅因项目数量而拆解。
3. 无法确认完整覆盖、候选缺失或字段是否支持时返回 true。候选分数仅表示相关性，不代表低分数据集无关或候选已完整。
4. 不得虚构数据集、字段或跨数据集 JOIN；判断需要拆解不代表系统能够合并或完成该请求。
5. 只返回 JSON：{"needs_decompose": true或false, "reason": "简述覆盖的要求和判断依据"}。
用户问题：{{question}}
候选数据集：
{{candidate_datasets}}
JSON：
