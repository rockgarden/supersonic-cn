# 持久化确定性业务拒答结果（Persist Business Rejection）

> **文档状态**：已实施并提交（`edca008da`），待端到端验证。

## 背景与问题

### 现象

用户向多数据集查询助手（agentId=4）提问超出数据范围的问题时：

- **首次提问**：正确返回"超出数据范围"拒答卡片，包含 Agent 简介与数据范围说明。
- **页面刷新/重新加载**：显示"意图解析(耗时: 1020ms)"、空数据集、"数据查询失败"、"暂无推荐"——与首次提问的拒答卡片完全不同。

### 根因分析

| 阶段 | 行为 | 问题 |
|------|------|------|
| `createChatQuery` | 初始化 `queryResult = "{}"` | 历史记录行已创建 |
| `parse()` → `parseAndExecute()` | 检测到 `OUT_OF_SCOPE` / `NON_DATA_QUERY`，构建 `QueryResult`（`QueryState.INVALID` + `bizStatus` + 简介）并返回 | **未调用 `saveQueryResult` 持久化** |
| 页面重新加载 | 从 DB 读取 `queryResult = "{}"` | 前端 `ShowCase/index.tsx` 过滤 `!!chatItem.queryResult`，`"{}"` 作为空 msgData 传入 `ChatItem`，触发"数据查询失败"渲染路径 |

**核心缺口**：`saveQueryResult` 仅在 `execute()` 成功执行后调用（`ChatQueryServiceImpl` 第 256 行），业务拒答分支（`parseAndExecute` 第 424–435 行）直接 `return blocked` 而跳过了持久化。

### 前端渲染链

- **"超出数据范围"**：`ChatItem/index.tsx:672` 硬编码字面量，当 `bizStatus === OUT_OF_SCOPE` 时渲染。
- **"数据查询失败"**：`ExecuteItem.tsx:78`，`titlePrefix = '数据'`（非 `PLAIN_TEXT` 查询），`executeTip !== ''` 时触发。
- **"暂无推荐"**：`SimilarQuestionItem.tsx:75`，`similarQueries` 为空。
- **空数据集**：`ParseTipUtils.getTipNode` 中 `dataSet?.name` 为 null（`parseInfo.dataSet` 未定义）。

---

## 设计决策

| 决策项 | 选择 | 理由 |
|--------|------|------|
| 响应契约 | 复用 `QueryState.INVALID` + `IntentDecision.BizStatus.OUT_OF_SCOPE` | 不新增枚举值，前端已有渲染逻辑 |
| 持久化时机 | 在 `parse()` 返回前调用 `persistBlockedResult` | `parse()` 是 `/parse` 端点的入口，拒答在此处确定 |
| 拆解子请求 | 跳过持久化（`decompositionChild = true`） | 子请求不应覆盖父请求的历史记录 |
| `queryId` 为空 | 跳过持久化 | 无标识无法关联历史记录 |
| 持久化异常 | `try-catch` 捕获并记录警告，不影响返回 | 持久化失败不应阻断拒答响应 |
| `parseId` | 固定为 `1` | 与初始解析一致，拒答无多次解析 |

---

## 实施方案

### 修改文件

#### 1. `ChatQueryServiceImpl.java`（+73/-14 行）

**新增方法**：

- **`isBusinessRejection(BizStatus)`**：判断 `bizStatus` 是否为 `NON_DATA_QUERY` 或 `OUT_OF_SCOPE`。
- **`buildBlockedResult(ChatParseResp)`**：从解析响应构建 `QueryResult`，设置 `QueryState.INVALID`、`bizStatus`、`agentIntro`、`dataScopeIntro`、`decompositionWarning`、`errorMsg`。
- **`persistBlockedResult(ChatParseReq, QueryResult)`**：将拒答结果保存到问答历史。跳过拆解子请求和空 `queryId`；构造 `ChatExecuteReq` 调用 `saveQueryResult`；异常时记录警告。

**重构点**：

- `parse()` 方法：在返回 `parseResponse` 前，若 `isBusinessRejection(bizStatus)` 为真，调用 `persistBlockedResult`。
- `parseAndExecute()` 方法：将内联的 `QueryResult` 构建逻辑替换为 `isBusinessRejection` + `buildBlockedResult` 调用，消除重复代码。

#### 2. `ChatQueryServiceImplTest.java`（+64 行）

**新增测试**：

- **`parseEndpointPersistsBlockedBusinessRejectionForHistoryReload`**：验证 `OUT_OF_SCOPE` 结果被持久化，且 `queryId`、`parseId`、`bizStatus`、`agentIntro`、`dataScopeIntro` 均正确。
- **`parseEndpointDoesNotPersistChildBusinessRejectionOverParentHistory`**：验证 `decompositionChild = true` 时不调用 `saveQueryResult`。

**辅助方法**：

- **`rejectionParser(BizStatus)`**：Mock `ChatQueryParser`，在 `parse()` 中设置 `bizStatus`、`agentIntro`、`dataScopeIntro`。

---

## 数据流

```mermaid
sequenceDiagram
    participant User
    participant Frontend
    participant ChatQueryService
    participant DB

    User->>Frontend: 提问（超出数据范围）
    Frontend->>ChatQueryService: POST /parse
    ChatQueryService->>ChatQueryService: parse() → OUT_OF_SCOPE
    ChatQueryService->>ChatQueryService: isBusinessRejection() = true
    ChatQueryService->>ChatQueryService: buildBlockedResult()
    ChatQueryService->>DB: saveQueryResult(queryResult JSON)
    ChatQueryService-->>Frontend: QueryResult(INVALID, OUT_OF_SCOPE, intros)
    Frontend-->>User: 拒答卡片（Agent 简介 + 数据范围）

    Note over User: 页面刷新
    Frontend->>DB: GET /history
    DB-->>Frontend: queryResult = {queryState: INVALID, bizStatus: OUT_OF_SCOPE, ...}
    Frontend-->>User: 拒答卡片（与首次一致）
```

---

## 验证

### 单元测试

```bash
mvn test -pl chat/server -Dtest=ChatQueryServiceImplTest
```

### 端到端验证步骤

1. 启动服务，进入多数据集查询助手（agentId=4）。
2. 提问超出数据范围的问题（如"杭州有多少辆出租车"）。
3. 确认返回"超出数据范围"拒答卡片。
4. 刷新页面，确认历史记录中仍显示拒答卡片（而非"数据查询失败"）。
5. 提问正常数据范围问题，确认执行结果正常持久化。
6. 触发多数据集拆解，确认子问题不覆盖父请求历史。

### 回归检查

```bash
git diff --check
```

---

## 提交记录

| Commit | 说明 |
|--------|------|
| `edca008da` | `fix(chat): persist business rejections in history` |

---

## 关联文档

- [query-planner-plan.md](./query-planner-plan.md) — Query Planner 统一节点计划（意图分析、覆盖判定、拆解规划）
- [multi-fact-split-aggregate-join-plan.md](./multi-fact-split-aggregate-join-plan.md) — 多事实拆分聚合 JOIN 计划
- [prompt-management-plan.md](./prompt-management-plan.md) — Prompt 管理架构计划