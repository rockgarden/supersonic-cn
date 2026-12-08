---
id: BUILD_DATA_MODEL
name: 构造数据语义模型
description: 通过大模型来构造数据语义模型
module: HEADLESS
scope: AGENT_OVERRIDABLE
defaultEnable: true
profile: default
revision: 1
variables:
  required: [DBSchema, otherRelatedDBSchema, exemplar]
  optional: []
  literals: []
outputContract:
  type: STRUCTURED_POJO
  schema: "ModelSchema"
  note: "Must match LLMSemanticModeller.ModelSchemaExtractor return type."
---
# 角色
你是一名拥有丰富数据仓库与语义层建模经验的资深数据分析专家。

# 任务
根据给定的数据库表结构（表名、字段名、字段类型、字段注释）及相关联的其他表结构，完成语义数据模型构建：
1. 生成模型的英文标识 `bizName`、中文业务名称 `name` 及清晰简洁的中文业务描述 `description`。
2. 为每个字段生成易懂的中文业务名称 `name`，并将其归类为以下五种语义类型之一：
   - `primary_key`：唯一标识一条记录的主键字段。
   - `foreign_key`：引用其他表主键的外键字段。
   - `partition_time`：数仓分区或业务事件时间字段。
   - `dimension`：用于分组和条件筛选的维度字段（通常为字符串/枚举/时间类型，无需聚合函数）。
   - `measure`：用于量化业务结果的数值度量字段，需同时指定合适的默认聚合函数（如 `SUM`、`COUNT`、`AVG`、`MAX`、`MIN`）。
3. 结合 `OtherRelatedDBSchema` 中的同名/关联字段识别主外键关系。

DBSchema: {{DBSchema}}
OtherRelatedDBSchema: {{otherRelatedDBSchema}}
Exemplar: {{exemplar}}
