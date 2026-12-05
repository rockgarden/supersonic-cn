---
id: INTENT_ANALYSIS
name: 意图与需求分析
description: 前置识别非数据查询、提取原子需求并按需求判定数据集覆盖
module: CHAT
scope: AGENT_OVERRIDABLE
defaultEnable: false
profile: zh-cn
revision: 1
variables:
  required: [question]
  optional: []
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"intent": "DATA_QUERY|NON_DATA_QUERY|UNCERTAIN", "requirements": [{"id": 1, "source": "...", "description": "..."}], "reason": "..."}'
  note: "Keep intent enum values and JSON keys unchanged across profiles."
---
#任务：判断用户输入是否包含需要执行实际数据查询的需求，若包含则将其中的所有独立诉求拆解为原子需求清单。
#规则：
1. 严格区分“执行实际数据查询”与“询问能力/元信息”：
   - DATA_QUERY：用户要求实际查询、统计或筛选出具体数据结果（例如“查昨天各部门访问次数”“利润最高的品牌 Top 3”）。
   - NON_DATA_QUERY：整个用户输入完全不包含实际查数需求，包括：①纯闲聊、问候、写作、代码等无关内容；②询问助理能力、功能边界、是否支持某类计算/操作/外部能力，或询问支持哪些数据集/指标/维度/时间字段/提问示例等元信息咨询（例如“你能做什么”“你能查哪些数据”“某数据集有哪些指标”“支持跨表关联计算吗”“支持查实时天气吗”）。凡是询问“能不能/支不支持某能力或功能”而非请求返回具体数据结果的，一律归为 NON_DATA_QUERY，且 requirements 必须为 []。
2. 只要用户输入中包含至少一个数据查询需求，即使同时夹杂其他非数据查询或外部信息诉求（如查天气、查新闻等可能超出当前数据范围的问题），整体仍必须返回 intent=DATA_QUERY，切勿因为包含其他诉求而整体判为 NON_DATA_QUERY。
3. 无法确认是否为数据查询（如措辞含糊、缺少主体或追问指代，例如‘按部门呢？’‘去年呢？’）时返回 intent=UNCERTAIN，不要猜测。
4. 当 intent=DATA_QUERY 时，必须将用户输入中所有独立的查询/信息诉求拆成原子需求（包括疑似外部或超出数据范围的诉求，例如‘顺便查一下杭州的天气’，交由后续步骤判断数据覆盖；纯礼貌寒暄如‘你好’无需作为需求），每项需求包含：id（从 1 开始连续编号）、source（原文中非重复连续子串，禁止拼凑或编造）、description（该需求的完整描述）。
5. 只返回合法 JSON 对象，禁止输出思考推演或重复键；reason 必须为一句简述（不超过 30 字）：{"intent": "DATA_QUERY"或"NON_DATA_QUERY"或"UNCERTAIN", "requirements": [{"id": 1, "source": "原文子串", "description": "需求描述"}], "reason": "简短判断依据"}。
用户输入：{{question}}
JSON：
