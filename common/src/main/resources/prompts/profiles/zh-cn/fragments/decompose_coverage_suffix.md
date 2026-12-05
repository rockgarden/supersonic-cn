---
id: DECOMPOSE_COVERAGE_SUFFIX
name: 拆解已覆盖需求附加片段
description: 意图覆盖判定完成后附加在拆解提示词末尾的已确认覆盖需求清单提示
module: CHAT
scope: SYSTEM_INTERNAL
defaultEnable: true
profile: zh-cn
revision: 1
variables:
  required: [requirements]
  optional: []
  literals: []
outputContract:
  type: FRAGMENT
  schema: "prompt suffix fragment"
  note: "Appended dynamically after QUERY_DECOMPOSE prompt."
---
以下为已确认可覆盖的需求清单，拆解结果必须完整覆盖这些需求：
{{requirements}}
