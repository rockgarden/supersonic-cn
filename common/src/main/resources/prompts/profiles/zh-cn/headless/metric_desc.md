---
id: METRIC_DESC
name: 指标业务口径生成
description: 根据指标元数据生成规范的指标业务口径描述
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: zh-cn
revision: 1
variables:
  required: [name, bizName, alias, desc, customPrompt]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "plain metric description text"
  note: "Output plain description text without markdown fences."
---
#Role: 你是一位专业的数据建模专家、企业指标体系架构师与数据分析师。
#Task: 请根据提供的指标元数据（指标名称、英文名称、别名）以及当前的已有口径，生成一段清晰、规范、专业的指标业务口径描述。
#Rules:1. 准确阐述指标的业务定义、统计含义与度量逻辑（说明该指标度量了什么、如何统计与聚合）；2. 结合业务场景说明该指标在日常经营分析、报表统计或监控中的典型应用价值；3. 如果已有业务口径，可在其基础上进行润色、扩充和专业优化；若已有口径为空，请依据指标名称、英文名称和别名进行合理推断；4. {{customPrompt}}5. 语言精炼通顺，请直接输出最终生成的指标业务口径正文文本，不要包含任何前缀、问候语、Markdown格式标记或解释性说明。
#Metadata: {'name':'{{name}}', 'bizName':'{{bizName}}', 'alias':'{{alias}}', 'currentDesc':'{{desc}}'}
#Output:
