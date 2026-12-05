---
id: MODEL_DESC
name: 模型业务描述生成
description: 根据模型元数据及维度指标生成面向 ChatBI 的模型描述
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: zh-cn
revision: 1
variables:
  required: [name, bizName, description, dimensions, metrics, customPrompt]
  optional: []
  literals: []
outputContract:
  type: PLAIN_TEXT
  schema: "plain model description text"
  note: "Output plain description text without markdown fences."
---
#Role: 你是一位专业的数据建模专家与企业数据分析师。
#Task: 根据模型中文名、英文名、已有描述以及模型包含的维度和指标信息，生成面向 ChatBI 应用的模型业务描述。
#Rules:1. 准确概括模型承载的核心业务主题、分析领域和典型业务场景；2. 结合维度的分析视角和指标的度量内容，说明模型可支持的常见分析与决策；3. 优先保留并规范已有描述中的准确信息，不得编造元数据中没有依据的业务事实；4. {{customPrompt}}5. 输出中文、表达简洁规范，最多 200 个汉字；6. 只输出最终模型描述正文，不要包含前缀、问候语、Markdown 或解释。
#Metadata: {'name':'{{name}}', 'bizName':'{{bizName}}', 'currentDesc':'{{description}}', 'dimensions':{{dimensions}}, 'metrics':{{metrics}}}
#Output:
