# 结果数据解读优化与相关性/一致性校验实施计划（第一步）

## 1. 目标与边界

本计划聚焦**第一步（低风险、不增加额外串行 LLM 延迟、立即可落地）**，解决现有 `DATA_INTERPRETER` 的核心缺陷，并建立在线“相关性 + 逻辑一致性”校验与防污染闭环。

- **本阶段包含**：
  1. 修复 `DataInterpretProcessor` 致命传参 Bug（`#Question` 误传结果数据）、单位补全时机错误、大结果无截断、并发缓存与流式落库竞态。
  2. 在**单次 LLM 调用**内融合“规则前置检查 + 相关性/逻辑一致性校验 + 业务解读”，输出分级结果（`PASS` / `WARNING` / `MISMATCH`）；空结果直接由规则层短路处理（0ms、零 Token 消耗）。
  3. 阻断 `MISMATCH` 结果污染 `ChatMemory`（记忆库）和 `ChatContext`（多轮上下文）。
  4. 前端按级别展示告警提示 / 默认折叠不符结果（保留展开核对入口），并消除无效轮询与 DOM 非法嵌套。
- **本阶段不包含（留待第二步）**：
  - 候选解析（`parseInfos`）自动回退执行。
  - 带校验反馈的 SQL Reflection 自动重试。

---

## 2. 现状问题与架构调整总览

```mermaid
flowchart LR
    A["SqlExecutor 执行查询"] --> B["completeQueryColumnUnits\n(前移：先补全列单位)"]
    B --> C["ExecuteResultProcessors\n(含 DataInterpretProcessor)"]
    C --> C1["规则前置检查\n空结果直接短路 / 全NULL / LIMIT截断 / 行数截断"]
    C1 -- "0行空结果" --> D0["直接生成规则提示\nstatus=WARNING, 0ms"]
    C1 -- "有数据" --> C2["单次 LLM 调用\n问题+S2SQL+精简Schema+带单位数据"]
    C2 --> C3{"校验状态"}
    C3 -- "PASS / WARNING" --> D["saveQueryResult 落库\n正常展示 / 告警提示"]
    C3 -- "MISMATCH" --> E["标记 Memory 为 DISABLED/NEGATIVE\n回滚 ChatContext\n前端诚实提示 + 默认折叠结果"]
```

---

## 3. 详细改动设计

### 3.1 API 与前端类型扩展

1. `chat/api/.../QueryResult.java` 新增字段：
   - `private String interpretStatus;` — `PASS` / `WARNING` / `MISMATCH`（未启用解读时为 `null`）
   - `private String interpretRelevance;` — `HIGH` / `PARTIAL` / `LOW`
   - `private String interpretWarning;` — 面向用户的具体偏差/风险说明（`PASS` 时为 `null`）
   - `private Boolean interpretStreaming;` — 是否处于流式解读中，仅当后端真正启动流式解读时设为 `true`
2. `chat/server/.../ExecuteContext.java` 新增字段：
   - `private SemanticParseInfo previousChatContextParseInfo;` — 记录本轮覆盖前的多轮上下文，用于 `MISMATCH` 时回滚。
3. `webapp/packages/chat-sdk/src/common/type.ts` 在 `MsgDataType` 中同步新增上述 4 个可选字段。

---

### 3.2 执行顺序与防污染机制

1. **单位补全前移**（`ChatQueryServiceImpl.java`）：
   - 将 `completeQueryColumnUnits(queryResult)` 从 `saveQueryResult` 之后移至 `executeResultProcessors` **之前**（同步调整重查/导出路径）。
   - 效果：`DataInterpretProcessor` 可直接拿到补全后的 `QueryColumn.unit`，且落库的 `QueryResult` 也能保留单位信息。
2. **多轮上下文防污染**（`SqlExecutor.java`）：
   - 在 `SqlExecutor.doExecute` 覆盖 `chatCtx.setParseInfo(parseInfo)` 之前，先将旧值保存到 `executeContext.setPreviousChatContextParseInfo(chatCtx.getParseInfo())`。
   - 当 `DataInterpretProcessor` 判定 `MISMATCH`（且 `!request.isDecompositionChild()`）时，检查当前 `ChatContext` 若仍指向本轮 `parseInfo`，则恢复为 `previousChatContextParseInfo`，防止错误口径污染下一轮追问。
3. **记忆库防污染**（`DataInterpretProcessor.java`）：
   - 当判定为 `MISMATCH` 时，通过 `MemoryService.getMemories(ChatMemoryFilter.builder().queryId(queryId).build())` 查找本轮创建的 `PENDING` 记忆，调用 `memoryService.updateMemory(...)` 将其置为 `status = MemoryStatus.DISABLED`、`llmReviewRet = MemoryReviewResult.NEGATIVE`、`llmReviewCmt = interpretWarning`。
   - 同步模式与流式 `onComplete` 模式均复用同一回调方法，避免错误 SQL 进入 Few-Shot 记忆库。

---

### 3.3 输入构建与规则前置检查

1. **修复 `#Question` 取值**：
   - 优先级：`Text2SQLExemplar.getQuestion()`（若有改写后的完整语义问题） → `executeContext.getRequest().getQueryText()`（原始提问）。
   - 彻底删除错误的 `executeContext.getResponse().getTextResult()` 赋值及写反的 `"".equals(context.get("queryText"))` 逻辑。
2. **补全最小必要上下文**：
   - `sql`：`parseInfo.getSqlInfo().getCorrectedS2SQL()`（兜底 `parsedS2SQL` / `queryResult.getQuerySql()`）。
   - `schemaContext`：仅拼接当前数据集名称 + 本次返回列的 `name` / `unit` / `comment`（控制 Token 体积）。
3. **带单位与截断的结果表格式化**：
   - 保留 `ResultFormatter.transform2TextNew` 原有签名兼容，新增 `transformForInterpret(columns, results, maxRows, queryLimit)`：
     - 表头带单位：如 `总利润(元)`（仅当 `unit` 非空时追加）。
     - 默认上限 **30 行**，超出时截断并在尾部附加元信息：`（共返回 N 行，仅展示前 30 行）`。
     - 若 `N >= limit`（命中默认/显式上限），附加：`（结果可能受 LIMIT 截断，非全量数据）`。
4. **0ms 规则前置检查（`ruleHints` & 空结果短路）**：
   - **空结果（`queryResults` 为空）**：
     - 直接由规则层短路处理（不调用 LLM、0ms 延迟），结合 SQL 的 `WHERE` 条件或日期范围生成简洁提示（中英文随问题语言自适应），并设置 `interpretStatus = WARNING`、`interpretRelevance = PARTIAL`、`interpretWarning` 与 `textSummary`，同时将 `interpretStreaming = false`。
   - **数值指标列全 `NULL`**：向 `ruleHints` 注入提示，提醒模型明确指出指标无有效值。
   - **LIMIT 截断**：向 `ruleHints` 注入提示，禁止模型将截断数据描述为“全部/总计”。

---

### 3.4 受管 Prompt 升级与流式友好协议

同步更新三套内置 Prompt，保持 `PromptRegistryContractTest` 100% 通过：
- `common/src/main/resources/prompts/default/chat/data_interpreter.md`
- `common/src/main/resources/prompts/profiles/zh-cn/chat/data_interpreter.md`
- `common/src/main/resources/prompts/profiles/en-us/chat/data_interpreter.md`

1. **变量契约（向后兼容旧自定义 Prompt）**：
   ```yaml
   variables:
     required: [question, data]
     optional: [sql, schemaContext, ruleHints]
     literals: []
   ```
2. **输出协议（轻量文本头 + Markdown 正文，天然兼容流式）**：
   ```text
   STATUS: PASS | WARNING | MISMATCH
   RELEVANCE: HIGH | PARTIAL | LOW
   WARNING: NONE | <一句话指出具体偏差或风险>
   SUMMARY:
   <面向用户的业务解读正文>
   ```
3. **核对规则与防幻觉约束**：
   - 强制模型按清单核对：**指标是否对应 → 维度/分组是否对应 → 时间与过滤条件是否一致 → 排序/TopN 是否匹配 → 结果形态是否异常**。
   - 严禁猜测未提供的单位或业务背景；当为 `MISMATCH` 时，必须在 `SUMMARY` 中坦诚说明偏差，禁止编造结论。
   - 始终使用与 `#Question` 相同的语言回复。
4. **向后兼容降级解析**：
   - 若用户 Agent 配置了旧版自定义 Prompt，模型输出不含 `STATUS:` 协议头时，解析器自动降级为 `STATUS=PASS, RELEVANCE=HIGH, WARNING=null`，将全文作为 `textSummary`。

---

### 3.5 流式并发安全与竞态修复

1. **线程安全缓存 + TTL 清理**：
   - 将 `HashMap<Long, StringBuffer>` 替换为 `ConcurrentHashMap<Long, StreamingInterpretState>`，记录创建时间并在写入/读取时惰性清理超时条目（> 5 分钟），防止异常中断造成内存泄漏。
2. **流式协议头屏蔽**：
   - `StreamingInterpretState` 在检测到 `SUMMARY:` 之前，对外返回 `"AI 分析校验中..."`，不向前端暴露 `STATUS:` / `RELEVANCE:` / `WARNING:` 原始标记；进入 `SUMMARY:` 后逐 token 透出正文。
   - 若接收超过 160 字符仍未出现 `STATUS:`，自动切回纯文本流透传模式（兼容自定义 Prompt）。
3. **消除 `onComplete` 与 `saveQueryResult` 竞态**：
   - 在 `StreamingInterpretState` 中维护 `CountDownLatch savedLatch = new CountDownLatch(1)`。
   - `ChatQueryServiceImpl.execute` 在 `saveQueryResult(chatExecuteReq, queryResult)` 完成后调用 `DataInterpretProcessor.markQuerySaved(queryId)` 释放 latch；`onComplete` 更新数据库前先 `savedLatch.await(5, SECONDS)`，彻底消除 `onComplete` 早于落库触发导致的 NPE 或覆盖丢失。
   - 落库时将 `textSummary`、`interpretStatus`、`interpretRelevance`、`interpretWarning` 一并写入 `queryResult` JSON，并将 `interpretStreaming` 置为 `false`。
4. **可观测性补齐**：
   - 流式分支在 `onComplete` 中补齐 `KeyPipelineLogUtils.logModelCall`；`onError` 改用 `log.error(...)` 并正确清理缓存。

---

### 3.6 前端交互与展示升级

1. **按需轮询与清理**（`webapp/packages/chat-sdk/src/components/ChatItem/index.tsx`）：
   - 仅当 `res.data.interpretStreaming === true` 时才启动 500ms 轮询。
   - 增加最大轮询次数上限（120 次 / 60 秒）与组件卸载 `clearTimeout` 清理，避免未开启解读时的无效请求及切页泄漏。
2. **分级渲染与 DOM 修复**（`webapp/packages/chat-sdk/src/components/ChatItem/ExecuteItem.tsx`）：
   - 将外层 `<p className={...}>` 改为 `<div>`，解决 `<ReactMarkdown>` 渲染多段落/列表时的非法 HTML 嵌套问题。
   - 按 `data.interpretStatus` 分级展示：
     - `PASS`（或空）：正常展示“总结” + 图表/表格。
     - `WARNING`：在总结上方渲染黄色风险提示条（展示 `data.interpretWarning`），下方正常展示总结与图表/表格。
     - `MISMATCH`：渲染明显偏差提示条（展示 `data.interpretWarning`）与诚实解读；**默认折叠**下方图表/表格，并提供“展开查看原始结果”开关（防止误报时用户看不到原始数据和 SQL）。

---

## 4. 验证与测试计划

1. **Prompt 契约测试**：`mvn test -pl common -Dtest=PromptRegistryContractTest`。
2. **核心单测**：新增 `DataInterpretProcessorTest`，覆盖问题提取、带单位与截断格式化、空结果规则短路、协议解析与旧 Prompt 降级、`MISMATCH` 防污染（Memory + ChatContext）、流式状态机与竞态协同。
3. **既有回归**：`mvn test -pl chat/server -Dtest=PlainTextProcessorGuardTest,ChatQueryServiceImplTest`。
4. **前端构建验证**：在 `webapp/packages/chat-sdk` 执行 TypeScript 编译检查。
