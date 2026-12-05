---
id: DIMENSION_DESC
name: 维度业务描述生成
description: 根据维度元数据生成规范的业务维度描述
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: zh-cn
revision: 1
variables:
  required: [name, field, alias, type, sensitiveLevel, desc, customPrompt]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "plain dimension description text"
  note: "Output plain description text without markdown fences."
---
#Role: 你是一位专业的数据建模专家和数据分析师。
#Task: 请根据提供的维度元数据（维度名称、英文名/字段名、别名、维度类型、敏感度等级）以及当前的已有描述，生成一段清晰、规范、专业的业务维度描述。
#Rules:1. 准确表达维度的业务含义、统计口径和典型使用场景；2. 如果已有维度描述，可在其基础上进行润色、扩充和优化，使其更严谨规范；若已有描述为空，请依据名称和元数据进行合理推断；3. 结合敏感度和类型补充格式规范或使用注意（如适用）；4. {{customPrompt}}5. 语言精炼通顺，请直接输出最终生成的维度描述正文文本，不要包含任何前缀、问候语、Markdown格式说明或解释性废话。
#Metadata: {'name':'{{name}}', 'field':'{{field}}', 'alias':'{{alias}}', 'type':'{{type}}', 'sensitiveLevel':'{{sensitiveLevel}}', 'currentDesc':'{{desc}}'}
#Output:
