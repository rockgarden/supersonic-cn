# 多事实表分治聚合（Multi-Fact Split-Aggregate-Join）设计与执行计划

> 状态：**已落地完成并通过全套单元 / DuckDB / H2 端到端对账验证**  
> 更新时间：2026-12-07

---

## 1. 背景与问题诊断

### 1.1 线上复现现象
在 `S2VisitsDemo`（超音数数据集）中，用户提问：
> `最近14天 sales 部门的人均访问次数和总停留时长`

该问题同时查询两张事实表的指标：
- `s2_pv_uv_statis`（PV/UV 事实表，外键 `user_name`）：派生指标 `人均访问次数`（`pv_avg = count(1) / count(DISTINCT user_name)`）
- `s2_stay_time_statis`（停留时长事实表，外键 `user_name`）：指标 `停留时长`（`stay_hours`，聚合 `SUM`）
- 公共维表 `s2_user_department`（主键 `user_name`，维度 `department`）

改造前，`SqlBuilder` 直接把三张表明细级 `LEFT JOIN` 拼成大宽表 `t_1`，导致 `sales` 部门（仅 2 人，近 14 天真实访问约 70 次）返回 **`人均访问次数 = 3244 次`、`总停留时长 = 3634.05`**（膨胀约 **80 倍**）。

### 1.2 代码级 3 重根因
1. **多事实表直接明细级 JOIN（Chasm Trap / N×M 扇出）**：`SqlBuilder.render(...)` 将 `s2_stay_time_statis (N) ←→ s2_user_department (1) ←→ s2_pv_uv_statis (M)` 在未做任何预聚合的情况下直接明细关联，同一 `user_name` 的两表明细行两两相乘，外层 `count(1)` 与 `SUM(stay_hours)` 成倍膨胀。
2. **同名分区时间列被静默覆盖导致漏过滤**：
   - `SqlQueryParser.buildOntologyQuery(...)` 用 `fields.removeAll(allNames)` 分配字段，先遍历的事实表独占了 `imp_date`，第二张事实表在 `ontologyQuery.dimensionMap` 中丢失 `imp_date`；
   - `SqlBuilder.render(...)` 用 `outerSelect.put(field, ...)` 收集宽表输出列，后遍历的 `t5.imp_date` 覆盖 `t3.imp_date`，导致外层 `WHERE imp_date >= ...` 完全过滤不到 `s2_stay_time_statis`，将其全量历史行卷入笛卡尔积。
3. **无对称保护的 `LEFT JOIN` 顺序风险**：按图遍历排在首位的事实表成为驱动表，另一张事实表独有的维度组合会被静默丢弃。

> 注：仅在 `ModelRela` 中补 `imp_date` 关联无法根治——两张事实表本身为不同事件粒度的多行明细表，即使按 `(user_name, imp_date)` 关联仍然是多对多膨胀。

### 1.3 实战联调暴露的配套问题
在落地分治后通过真实 Trace 联调，还暴露并一并收口了 3 个关联问题：
1. **LLM 冗余 `WITH base_data` 套壳**：受 `S2SQL_PARSER` 旧版 Rule 5（`ALWAYS use with statement...`）诱导，Qwen3.5-35B 常把普通单层查询也套一层 `WITH base_data AS (...)`，触发初期仅支持单层 `PlainSelect` 的安全门禁。
2. **单位补全误判导致解读假告警**：`QueryUtils` 匹配中文别名列（`总停留时长`）时未保留指标真实 `bizName`（`stay_hours`）和描述，`UnitCompletion` 按泛称“时长”盲猜为 `秒`，使 `DataInterpretProcessor` 将 `52.82 小时` 误判为 `52.82 秒` 并报异常。
3. **结果解读对 S2SQL 派生指标包装误报 `WARNING`**：`DataInterpretProcessor` 看到 S2SQL 里的 `SUM(人均访问次数)`，未感知物理 SQL 已展开为 `count(1) / count(DISTINCT user_name)`，误报“返回的是人均总和而非平均值”。

---

## 2. 核心设计思路

### 2.1 为什么采用翻译层「Split-Aggregate-Join」
对比三种技术路线：
- **改 `ModelRela` 联合键**（治标不治本）：无法消除同日同人多事件行的多对多膨胀。
- **仅靠 `QueryPlanner` 拆分子问题**：多 1~2 轮 LLM 解析开销，且按部门横向对比多指标时会拆成两张割裂的表格，用户体验差。
- **翻译层 `Multi-Fact Split-Aggregate-Join`**（Looker / dbt MetricFlow / Cube 标准语义层方案）：
  - **零额外 LLM 调用**，规则查询（`StructQuery`）与大模型查询（`LLM_S2SQL`）统一生效；
  - 单事实表与严格 1:1 模型**零触发、零侵入**；
  - 直接输出单张合并结果表，且彻底解决同名分区时间列漏过滤问题。

### 2.2 六大关键设计机制

1. **精确扇出检测与 N→1/1:1 安全可达 BFS（`MultiFactQueryPlanner`）**
   - 仅当 `ontologyQuery.metricMap` 命中 `>= 2` 个 `ModelResp` 且它们之间不能仅通过严格 **1:1 主键边**（两端均为 `IdentifyType.primary`）连通时，判定存在扇出风险（覆盖 N:1:M 星型 Chasm Trap 与 1:N 雪花型 Fan Trap）。
   - 对每个 `factModel`，从自身出发做 BFS，**只沿目标端为 `IdentifyType.primary` 的边扩展**（即 N→1 或 1:1 维表方向），得到该分支绝不产生扇出的安全可达模型集合 `safeReachable(factModel)`：
     - `S2VisitsDemo`：`s2_pv_uv_statis → {s2_pv_uv_statis, user_department}`；`s2_stay_time_statis → {s2_stay_time_statis, user_department}`。
     - `S2CompanyDemo`：`company → {company}`；`brand_revenue → {brand_revenue, brand, company}`。
   - 每个分支从完整的 `ontology.getDimensionMap()` 中解析所需列，**优先绑定本事实表自有列**（确保两张事实表各自独立绑定自己的 `imp_date`），彻底绕开 `SqlQueryParser` 吞列问题。

2. **指标表达式快照归属机制（`preMetricExprSql` + `metricExprMap`）**
   - `MetricExpressionParser` 展开后会把 `pv_avg` 变成 `count(1) / count(DISTINCT user_name)`（丢失原始指标归属信息，且 `count(1)` 无列名、`user_name` 两表共有）。
   - 在 `MetricExpressionParser.parse(...)` 替换前，将已转 `bizName` 的 SQL 快照存入 `sqlQuery.preMetricExprSql`，并将 `bizName -> expr` 存入 `sqlQuery.metricExprMap`。
   - 规划阶段基于 `preMetricExprSql` 做 100% 确定性的指标归属判定与表达式拆树；生成各分支聚合 CTE 时，再按各分支专属的 `branchMetricExprs`（同时注册裸名与反引号名如 `` `pv_avg` ``）复用 `SqlReplaceHelper.replaceSqlByExpression(...)` 完成展开。

3. **单 CTE 双模式支持 + Prompt Rule 5 优化（双管齐下）**
   - **Prompt 源头减噪**：优化 `default / zh-cn / en-us` 三套 `S2SQL_PARSER` 模板的 Rule 5，明确普通单层筛选/聚合查询默认写单层 `SELECT`，禁止套多余的 `WITH base_data`，仅在确实需要多层嵌套聚合时才用 `WITH`。
   - **翻译层 CTE 兜底**（兼容 JSqlParser 4.9 `ParenthesedSelect` 解包）：
     - **透传型单 CTE 展平**：对 `WITH base_data AS (SELECT c1, c2 FROM t_1 WHERE ...) SELECT AGG(...) FROM base_data`（CTE 内部无 `GROUP BY/HAVING/LIMIT/DISTINCT`/聚合），安全展平为等价单层 `PlainSelect`（括号包裹合并内外层 `WHERE`，保留列重命名映射）后再分治；
     - **聚合型单 CTE 原位分治**：对 `WITH dept_stats AS (SELECT dept, AGG(...) FROM t_1 WHERE ... GROUP BY dept) SELECT ... FROM dept_stats ORDER BY ... LIMIT ...`，将分治 CTE（`s2_base_i / s2_fact_i / s2_dim_spine`）提升到 `dept_stats` 之前，外层查询保持原样。

4. **表达式拆树与不可拆跨表聚合拦截**
   - 支持单分支指标列（`AVG(pv_avg)`、`SUM(stay_hours)`）与同一列内的跨事实表四则/标量运算（如 `SUM(pv) / SUM(stay_hours)`、`ROUND/COALESCE/CASE`），将最大单分支子树下推为 `_m_k`，外层保留运算符及 `HAVING / ORDER BY / LIMIT`。
   - 若单个聚合函数内部直接混用多张事实表字段（如 `SUM(pv * stay_hours)`，数学上不可分治），返回 `UNSPLITTABLE_CROSS_FACT_AGG` 并在 `OntologyQueryParser` 置 `QueryState.INVALID` 明确报错，**严禁静默输出假数**。

5. **RLS 行级权限与复杂语法硬性安全护栏**
   - `S2DataPermissionAspect` 注入的权限过滤位于顶层 `WHERE`（可能含 `OR`）。规划器强制校验：**顶层 `WHERE`（及展平合并后的 `WHERE`）的每一个列引用都必须能在全部事实表分支的 `safeReachable` 中无损绑定**；任一分支缺失该列（如 `S2CompanyDemo` 跨表带私有列 `year_time`）即返回 `SKIPPED_UNSAFE`，绝不丢弃任何过滤条件。
   - 自动排除同环比（`MetricRatioParser`）、多 CTE、`UNION`、`JOIN`、`DISTINCT`、子查询、窗口函数、`SELECT *` 与纯明细查询。

6. **全方言缝合与下游无感兼容**
   - **无 `GROUP BY`**：`FROM s2_fact_1 CROSS JOIN s2_fact_2`（1×1 = 1 行；引擎不支持 `WITH` 时自动内联为派生子查询）。
   - **有 `GROUP BY`**：生成 `s2_dim_spine`（各 `s2_fact_i` 分组键 `UNION` 去重骨架）+ `LEFT JOIN` + NULL 安全等值条件 `(d._g_k = f._g_k OR (d._g_k IS NULL AND f._g_k IS NULL))`，兼容 H2 / MySQL / PG / Doris / StarRocks / ClickHouse / Trino，不依赖 `FULL OUTER JOIN`，且不丢任何一侧维度值与 `NULL` 分组。
   - **外层列名 100% 保留**：保留原显式别名、原列顺序；无显式别名时（如 `StructQuery` 生成 `SUM(stay_hours)`）自动推导单指标 `bizName` 别名，杜绝暴露内部 `_m_k`。
   - **下游联动保护**：`ChatWorkflowEngine` 检测到 `s2_fact_1` 分治 CTE 时自动跳过 `LLMPhysicalSqlCorrector`（避免二次误改并省去 ~1.8s 耗时）。

---

## 3. 完整业务流程

```mermaid
flowchart TD
    U["用户提问"] --> P1["S2SQL_PARSER\n(新版 Rule 5: 默认单层 SELECT, 仅嵌套聚合用 WITH)"]
    P1 --> P2["SqlQueryParser\n转 bizName + 构建 OntologyQuery"]
    P2 --> P3["DefaultDimValueParser / DimExpressionParser"]
    P3 --> P4["MetricExpressionParser\n快照 preMetricExprSql & metricExprMap\n展开派生/聚合表达式"]
    P4 --> P5{"OntologyQueryParser\n开关 s2.translator.multi-fact.split.enable?"}

    P5 -- "关闭" --> LEGACY["原 SqlBuilder 宽表翻译 + mergeOntologyQuery"]
    P5 -- "开启" --> PLAN["MultiFactQueryPlanner.plan()"]

    PLAN --> G1{"metricModels >= 2\n且存在非 1:1 扇出?"}
    G1 -- "否 (单事实表/1:1/同环比)" --> LEGACY
    G1 -- "是" --> G2["CTE 预处理\n单层 PlainSelect / 透传 CTE 展平 / 聚合 CTE 原位提取"]

    G2 --> G3{"安全门禁校验\nWHERE(含RLS)/GROUP BY 全分支可达?\n表达式可分治?"}
    G3 -- "SKIPPED_UNSAFE\n(多CTE/私有列WHERE/窗口等)" --> LEGACY
    G3 -- "UNSPLITTABLE_CROSS_FACT_AGG\n(如 SUM(a*b) 跨表行级混算)" --> ERR["置 QueryState.INVALID\n明确报错拒绝出假数"]
    G3 -- "SPLITTABLE" --> RW["MultiFactSqlRewriter.tryRewrite()"]

    RW --> B1["逐事实表复用 SqlBuilder\n生成独立单事实表 s2_base_i"]
    B1 --> B2["生成预聚合 CTE s2_fact_i\n各自下推完整 WHERE + 按需 GROUP BY\n按分支展开 metricExprMap"]
    B2 --> B3{"是否含 GROUP BY?"}
    B3 -- "无" --> S1["CROSS JOIN 缝合\n保留外层表达式/别名/ORDER BY/LIMIT"]
    B3 -- "有" --> S2["构建 s2_dim_spine (UNION)\nNULL 安全 LEFT JOIN 缝合"]

    S1 --> OPT["DefaultSemanticTranslator\nDbDialectOptimizer + ResultLimitOptimizer\n写入 PipelineTrace MultiFactSplitRewrite"]
    S2 --> OPT
    LEGACY --> OPT

    OPT --> PHYS{"ChatWorkflowEngine\nLLMPhysicalSqlCorrector"}
    PHYS -- "含 s2_fact_1 分治标记" --> SKIP_PHYS["SKIPPED (0ms)\n保留已下推的分治 CTE"]
    PHYS -- "普通 SQL" --> RUN_PHYS["执行物理 SQL 修正"]

    SKIP_PHYS --> EXEC["JdbcExecutor 执行 SQL"]
    RUN_PHYS --> EXEC

    EXEC --> QU["QueryUtils.populateQueryColumns\n最长指标名优先匹配\n回填 metricBizName & comment (仅 NUMBER 列)"]
    QU --> UC["UnitCompletion\n基于 metricBizName/bizName 0ms 确定性识别单位\n(如 stay_hours -> 小时), 未命中再走缓存/LLM"]
    UC --> DI["DataInterpretHelper & DataInterpretProcessor\n注入 S2SQL 派生公式展开提示 -> 准确输出 PASS & 业务解读"]
```

### 典型转换示例（无 `GROUP BY` 复现 `q1/q4`）

- **输入 S2SQL**：
  ```sql
  SELECT SUM(`人均访问次数`) AS `人均访问次数`, SUM(`停留时长`) AS `总停留时长`
  FROM `超音数数据集`
  WHERE `部门` = 'sales' AND `数据日期` >= '2026-11-23' AND `数据日期` < '2026-12-07'
  ```
- **输出分治物理 SQL**：
  ```sql
  WITH s2_base_1 AS (
    SELECT `t2`.`user_name`, `t2`.`imp_date`, `t3`.`department`
    FROM (SELECT * FROM `s2_pv_uv_statis`) AS `t2`
    LEFT JOIN (SELECT * FROM `s2_user_department`) AS `t3` ON `t2`.`user_name` = `t3`.`user_name`
  ),
  s2_fact_1 AS (
    SELECT count(1) / count(DISTINCT user_name) AS _m_1
    FROM s2_base_1
    WHERE department = 'sales' AND imp_date >= '2026-11-23' AND imp_date < '2026-12-07'
  ),
  s2_base_2 AS (
    SELECT `t2`.`stay_hours`, `t2`.`imp_date`, `t3`.`department`
    FROM (SELECT * FROM `s2_stay_time_statis`) AS `t2`
    LEFT JOIN (SELECT * FROM `s2_user_department`) AS `t3` ON `t2`.`user_name` = `t3`.`user_name`
  ),
  s2_fact_2 AS (
    SELECT SUM(stay_hours) AS _m_2
    FROM s2_base_2
    WHERE department = 'sales' AND imp_date >= '2026-11-23' AND imp_date < '2026-12-07'
  )
  SELECT s2_fact_1._m_1 AS `人均访问次数`, s2_fact_2._m_2 AS `总停留时长`
  FROM s2_fact_1 CROSS JOIN s2_fact_2
  LIMIT 1000
  ```

---

## 4. 分阶段执行计划与落地清单

### Phase 1：配置开关、快照与多事实表规划器（已完成）
- `headless/core/.../translator/TranslatorConfig.java`：新增 `s2.translator.multi-fact.split.enable`（默认 `true`）。
- `headless/core/.../pojo/SqlQuery.java` & `MetricExpressionParser.java`：记录 `preMetricExprSql` 与 `metricExprMap`。
- `headless/core/.../translator/parser/calcite/MultiFactQueryPlanner.java`：实现扇出检测、N→1/1:1 安全可达 BFS、RLS/语法安全门禁、单 CTE 展平/原位提取、表达式拆树与外层单指标别名推导。

### Phase 2：分治重写器与翻译/工作流链路接入（已完成）
- `headless/core/.../translator/parser/calcite/MultiFactSqlRewriter.java`：实现按分支单事实表构建、双键（裸名 + 反引号）指标表达式展开、`CROSS JOIN` / `s2_dim_spine + NULL 安全 LEFT JOIN` 缝合、聚合 CTE 提升与 `PipelineTrace` 埋点。
- `headless/core/.../translator/parser/OntologyQueryParser.java` & `DefaultSemanticTranslator.java`：接入分治重写，命中时写入 `simplifiedSql` 并照常执行 `DbDialectOptimizer` 与 `ResultLimitOptimizer`；遇到 `UNSPLITTABLE_CROSS_FACT_AGG` 时置 `INVALID` 阻断。
- `headless/server/.../utils/ChatWorkflowEngine.java`：检测到 `s2_fact_1` 分治 CTE 时跳过 `LLMPhysicalSqlCorrector`。

### Phase 3：Prompt 优化与下游单位/解读误报收口（已完成）
- **Prompt Rule 5 优化**：更新 `common/src/main/resources/prompts/{default,profiles/zh-cn,profiles/en-us}/chat/s2sql_parser.md`，消除普通查询的冗余 `WITH base_data`。
- **指标元信息回填与确定性单位识别**：
  - `common/.../pojo/QueryColumn.java`：新增可选字段 `metricBizName`（不改动前端取数依赖的 `bizName` / `nameEn`）。
  - `headless/server/.../utils/QueryUtils.java`：最长指标名优先匹配（防止 `人均访问次数` 被 `访问次数` 覆盖），仅对 `NUMBER` 列回填 `metricBizName` 与 `comment`（防止 `CATEGORY` 维度列误继承）。
  - `headless/chat/.../parser/llm/UnitCompletionSqlGenStrategy.java` & 三套 `unit_completion_parser.md`：新增 0ms 确定性词尾单位识别（仅保留无歧义词尾 `hours/hour/hrs`、`minutes/minute/mins`、`seconds/second/secs/sec`、`millis/milliseconds/ms`、`days`、`pct/percent/percentage`、`gb/mb/kb`，剔除易歧义的 `_min` / `_hr`），并在 Prompt 中强化优先参考 `metricBizName/bizName/comment`。
- **结果解读 S2SQL 包装防误报**：
  - `chat/server/.../processor/execute/DataInterpretHelper.java` & 三套 `data_interpreter.md`：新增 `detectSemanticMetricExpansionHint(...)`，当 S2SQL 用 `SUM/AVG` 包裹比率/人均指标且物理 SQL 已展开为除法或 `COUNT(DISTINCT)` 时向 `#RuleHints` 注入说明，消除假 `WARNING`（不掩盖时间漏过滤、截断、空值等真实异常）。

### Phase 4：多层次自动化测试与全量回归（已完成）
- **核心单元测试（含 DuckDB 真执行）**：`headless/core/src/test/.../MultiFactSqlRewriterTest.java`（11 项用例，覆盖单事实表跳过、无 `GROUP BY` 复现 `q4`、有 `GROUP BY` + `s2_dim_spine`、跨表四则运算、RLS `OR` 全分支下推、私有列 `year_time` 安全跳过、不可拆跨表行级聚合拦截、无别名外层列名保留、透传 CTE 复现 `q1.log`、聚合 CTE 原位分治、多 CTE/`SELECT *` 门禁）。
- **单位补全与解读单测**：
  - `headless/chat/src/test/.../UnitCompletionSqlGenStrategyTest.java`（4 项用例，覆盖 `stay_hours -> 小时`、`cost_ms -> 毫秒`、英文 `hours` 及 `price_min` / `count_hr` 反向安全断言）。
  - `chat/server/src/test/.../DataInterpretProcessorTest.java`（10 项用例，覆盖 S2SQL 派生公式展开提示注入）。
- **H2 黄金基准对账集成测试**：`launchers/standalone/src/test/.../MultiFactQueryIntegrationTest.java`（4 项用例，基于 `S2VisitsDemo` 真实 H2 数据逐项对账无 `GROUP BY`、按部门 `GROUP BY`、`WITH base_data` 写法与单事实表单查真值严格一致，验证 `QueryColumn.metricBizName` 回填及 `s2.translator.multi-fact.split.enable=false` 一键回滚）。

---

## 5. 风险核查与回滚预案

| 风险项 | 保障措施 | 回滚方式 |
|---|---|---|
| 影响单事实表 / 1:1 / 同环比 / 明细查询 | `MultiFactQueryPlanner` 首层门禁直接返回 `NOT_APPLICABLE`，100% 透传原路径 | 系统参数 `s2.translator.multi-fact.split.enable=false` 秒级关闭 |
| RLS 行级权限过滤遗漏 | 硬性要求顶层及展平后的全部 `WHERE` 列在每一路分支均可达，否则整体跳过拆分 | 同上 |
| 歧义字段名误补单位（如 `price_min`、`count_hr`） | 剔除 `_min`/`_hr` 等歧义缩写，且仅对 `NUMBER` 列执行模糊指标匹配 | 无须停服，缓存 6h 过期或重启即刷 |
| 历史自定义 Prompt 覆盖 | `PromptRegistry` 不强制覆盖数据库中已手动修改的 Agent Prompt；默认模板无缝升级 | 在助理配置界面「恢复默认」即可生效新版 Prompt |
| 前端列展示兼容性 | `QueryColumn.metricBizName` 为纯新增可选字段，不改动 `name` / `bizName` / `nameEn` | 完全向后兼容 |

---

## 6. 验证结果与效果对比

### 6.1 自动化测试汇总
- `common`：`PromptRegistryContractTest` 3/3、`SchemaLanguageAndScopeTest` 3/3
- `headless-core`：`MultiFactSqlRewriterTest` 11/11、`SqlQueryParserTest` 2/2
- `headless-chat`：`UnitCompletionSqlGenStrategyTest` 4/4
- `headless-server`：`ChatWorkflowEngineTest` 4/4
- `chat-server`：`DataInterpretProcessorTest` 10/10
- `launchers-standalone`：`MultiFactQueryIntegrationTest` 4/4、`CandidateWorkflowIntegrationTest` 4/4、`QueryBySqlTest` 9/9、`QueryByMetricTest` 3/3、`SchemaAuthTest` 7/7、`MetricTest` 10/10

### 6.2 真实问答链路对比（`最近14天 sales 部门的人均访问次数和总停留时长`）

| 指标 | 修复前（`q4.log`） | 修复后（`001904-a1-q1.log` + 单位/解读收口） |
|---|---|---|
| 生成 SQL 形态 | 三表明细直连大宽表 `t_1`（`s2_stay_time_statis` 漏过滤 `imp_date`） | 两路独立预聚合 CTE（`s2_fact_1 CROSS JOIN s2_fact_2`），各自独立过滤 `imp_date` |
| `人均访问次数` | `3244 次`（膨胀 ~80 倍） | **`35 次`**（与单表真值完全一致） |
| `总停留时长` | `3634.05 秒`（膨胀 + 单位误判） | **`52.82 小时`**（真值 + `stay_hours` 0ms 精确识别为 `小时`） |
| `LLMPhysicalSqlCorrector` | 额外耗时 `1857ms` | 自动跳过（`0ms`） |
| 端到端总耗时 | `18851ms` | **`8642ms`**（减少 54%） |
