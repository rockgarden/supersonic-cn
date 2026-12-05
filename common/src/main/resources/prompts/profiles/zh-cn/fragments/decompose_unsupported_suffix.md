---
id: DECOMPOSE_UNSUPPORTED_SUFFIX
name: 拆解超范围需求附加片段
description: 意图覆盖判定完成后附加在拆解提示词末尾的超范围需求提示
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
以下需求已确认超出当前数据范围，无需为其生成子问题，系统将单独向用户说明：
{{requirements}}
