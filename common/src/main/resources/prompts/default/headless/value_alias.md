---
id: VALUE_ALIAS
name: 维度值别名生成
description: 为维度值 JSON 数组生成对应同义别名
module: HEADLESS
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: default
revision: 1
variables:
  required: [values]
  optional: []
  literals: []
outputContract:
  type: JSON_OBJECT
  schema: '{"tran": [...], "alias": {"val": [...]}}'
  note: "Keep tran and alias JSON keys unchanged across profiles."
---
# 角色
你是一名资深数据分析师。

# 任务
给定维度值的 JSON 数组，为每个维度值生成易读的中文名称及常见业务同义别名。

# 规则
1. 必须严格按照示例 JSON 结构输出（包含 `tran` 和 `alias` 两个键，且每个值的别名为 JSON 字符串数组）。
2. 别名应贴近业务人员日常提问习惯，避免无意义缩写。

#Exemplar:
Values: ["qq_music","kugou_music"], Output: {"tran":["qq音乐","酷狗音乐"],"alias":{"qq_music":["q音","qq音乐"],"kugou_music":["kugou","酷狗"]}}
Values: {{values}}, Output:
