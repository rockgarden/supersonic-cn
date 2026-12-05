# 提示词管理架构改进方案与实施记录

> **文档状态**：**已完成落地（Phase 1 + Phase 2 + Phase 3 + Phase 4-Lite 增强版）**，基于 `refactor` 分支实施并通过全量回归验收（后端 172 项定向单测 + Python 契约/评测校验 + 本地 Java 服务实测 + 前端 TypeScript 校验 0 错误）。
>
> **最终确认的架构决策**：
>
> 1. **模板文件格式**：Markdown + YAML Front-Matter（`.md`），正文无缩进、Git Diff 友好，Java（SnakeYAML 2.x `SafeConstructor`）与 Python（标准库零依赖）共享同一份文件。
> 2. **默认基线策略**：`default/` 保持与原线上逻辑逐字等价（零风险平滑迁移），`profiles/zh-cn/` 与 `profiles/en-us/` 采用**稀疏覆写（Sparse Override）**提供语言/语义适配套件。
> 3. **多语言生效粒度（0 DDL）**：支持全局配置（`s2.prompt.profile`）+ 调试/评测指定 + **Agent 级 `visualConfig.promptProfile`**（含 `auto` 按数据集 Schema 语言两级自动识别），无需修改数据库表结构。
> 4. **消除存量僵死副本**：约定 `prompt` 为空或等于内置 `default` 未改原样拷贝时自动跟随系统模板与热更新；管理员真正自定义的文本保留为 `AGENT_DB` 覆写。

---

## 一、背景与现状痛点

改造前，全仓 **25 处业务提示词** + **2 处动态拼装片段**分散硬编码在 13 个 Java 类及 Python 评测脚本中，存在四类结构性痛点：

1. **存量“僵死副本”**：已接入 `ChatAppManager` 的 12 个提示词在创建 Agent 时会将默认正文全量拷贝写入数据库（`s2_agent.chat_model_config` / `s2_chat_app_config`），导致升级默认提示词后存量 Agent 无法生效，被迫引入运行时字符串打补丁逻辑。
2. **12 处系统内部提示词完全写死**：数据集路由（`AgentDataSetMapper` 4 处）、向量召回过滤（`EmbeddingMatchStrategy` 1 处）、元数据描述与别名生成（`AliasGenerateHelper` 6 处，`ModelSchemaAIHelper` 1 处）改一个字就必须重编译打包重启；且存在隐蔽缺陷（如 `NAME_ALIAS` 漏写 `{{field}}` 占位符、`MEMORY_REVIEW` 使用 `%s` 而非 `{{...}}`）。
3. **语言混杂与多语种 Schema 冲突**：同一链路中英文提示词混用，部分英文模板内又硬编码中文规则（如“禁止生成英文别名”“补全中文单位”），切换到英文 Schema 时语义冲突。
4. **Java 与 Python 评测割裂**：`evaluation/model_eval/prompts.py` 需手工复制 Java 常量并依赖正则脚本 `check_prompt_sync.py` 防止漂移。

---

## 二、目标架构与核心机制

### 1. 分层解析与优先级链

```mermaid
flowchart LR
    subgraph Sources["提示词来源（优先级由高到低）"]
        L1["1. 调试请求级临时覆写\n(受 s2.prompt.debug-override.enabled 门控)"]
        L2["2. Agent 级 DB 自定义版本\n(仅真正修改过的 AGENT_DB 正文)"]
        L3["3. 外部目录 Profile 覆写\n{externalDir}/profiles/{profile}/..."]
        L4["4. 外部目录 Default 覆写\n{externalDir}/default/..."]
        L5["5. 内置 Classpath Profile\nprompts/profiles/{profile}/..."]
        L6["6. 内置 Classpath Default\nprompts/default/..."]
    end

    L1 --> L2 --> L3 --> L4 --> L5 --> L6

    subgraph Core["common 模块：com.tencent.supersonic.common.prompt"]
        REG["PromptRegistry\n(不可变 PromptSnapshot + 原子热重载)"]
        VAL["PromptContractValidator\n(占位符 / 跨 Profile 契约校验)"]
        REN["PromptRenderer\n(单次正则安全渲染 + 字面量保护 + Token 估算)"]
        CTX["PromptScopeContext + SchemaLanguageDetector\n(TransmittableThreadLocal + 线程池 wrap 透传)"]
    end

    Sources --> VAL --> REG --> REN
    CTX --> REG

    subgraph Consumers["消费方"]
        CHAT["chat / headless 全部 27 项调用点"]
        API["/api/chat/prompt/{catalog,preview,reload}"]
        PY["evaluation/model_eval/prompt_loader.py\n直接读取同源 prompts/ 目录"]
    end

    REN --> CHAT
    REN --> API
    L5 -.->|"单一事实源"| PY
    L6 -.->|"单一事实源"| PY
```

### 2. Profile 解析优先级与两级 `auto` 自动识别

**Profile 生效优先级**：
`显式传入 requestedProfile（如 S2SQL 单数据集精确识别）` → `PromptOverrideContext（调试开关开启时）` → `PromptScopeContext（Agent 级配置或 auto 入口识别）` → `全局 s2.prompt.profile（默认 default）`

**Agent 级 `visualConfig.promptProfile`（0 改表结构）支持三种模式**：

- `""` / `null`（默认）：跟随全局 `s2.prompt.profile`；
- `auto`：**按数据集 Schema 语言两级自动识别**：
  1. **入口级**（`AgentPromptProfileResolver`）：在 `ChatQueryServiceImpl#parse`、`#execute` 及 `MemoryReviewTask#processMemory` 入口，统计目标数据集或 Agent 绑定数据集的名称/指标/维度字符分布（CJK 占比 ≥ 15% 判 `zh-cn`，Latin 主导判 `en-us`），通过 `PromptScopeContext` 透传全链路（已通过 `PromptScopeContext.wrap` 覆盖 `plannerExecutor`、`chatExecutor`、`mapExecutor` 等复用线程池）；
  2. **数据集级精确细化**（`OnePassSCSqlGenStrategy`、`LLMSqlCorrector`）：当 `isAutoDetectBySchema=true` 时，针对当前命中的单张目标 `DataSetSchema` 二次判定语言——即使同一 Agent 同时挂载中文与英文数据集，也能查中文表走 `zh-cn`、查英文表走 `en-us`。
- 显式指定（如 `zh-cn` / `en-us`）：该 Agent 固定使用对应语言套件。

### 3. 目录结构与模板规范

内置模板位于 `common/src/main/resources/prompts/`（共 **27 项托管模板、81 个 `.md` 文件**）：

```text
common/src/main/resources/prompts/
├── default/                                  # 27 项完整基线（与原线上逐字等价）
│   ├── chat/                                 # 12 项 Chat 场景
│   │   ├── data_interpreter.md               # DATA_INTERPRETER
│   │   ├── intent_analysis.md                # INTENT_ANALYSIS
│   │   ├── memory_review.md                  # MEMORY_REVIEW（已统一 {{...}} 并兼容旧 %s）
│   │   ├── physical_sql_corrector.md         # PHYSICAL_SQL_CORRECTOR
│   │   ├── query_decompose.md                # QUERY_DECOMPOSE（literals: [slot, "1", "2"]）
│   │   ├── query_decompose_necessity.md      # QUERY_DECOMPOSE_NECESSITY
│   │   ├── rewrite_error_message.md          # REWRITE_ERROR_MESSAGE
│   │   ├── rewrite_multi_turn.md             # REWRITE_MULTI_TURN
│   │   ├── s2sql_corrector.md                # S2SQL_CORRECTOR
│   │   ├── s2sql_parser.md                   # S2SQL_PARSER
│   │   ├── small_talk.md                     # SMALL_TALK
│   │   └── unit_completion_parser.md         # UNIT_COMPLETION_PARSER
│   ├── mapper/                               # 5 项路由与召回（SYSTEM_INTERNAL）
│   │   ├── dataset_match.md                  # DATASET_MATCH
│   │   ├── decompose_dataset_match.md        # DECOMPOSE_DATASET_MATCH
│   │   ├── embedding_llm_filter.md           # EMBEDDING_LLM_FILTER
│   │   ├── metric_dimension_match.md         # METRIC_DIMENSION_MATCH
│   │   └── refine_dataset.md                 # REFINE_DATASET
│   ├── headless/                             # 8 项建模与元数据辅助
│   │   ├── build_data_model.md               # BUILD_DATA_MODEL
│   │   ├── dataset_desc.md                   # DATASET_DESC
│   │   ├── dimension_desc.md                 # DIMENSION_DESC
│   │   ├── metric_desc.md                    # METRIC_DESC
│   │   ├── model_desc.md                     # MODEL_DESC
│   │   ├── model_smart_save.md               # MODEL_SMART_SAVE
│   │   ├── name_alias.md                     # NAME_ALIAS（已修复 {{field}} 占位符）
│   │   └── value_alias.md                    # VALUE_ALIAS
│   └── fragments/                            # 2 项动态拼装片段
│       ├── decompose_coverage_suffix.md      # DECOMPOSE_COVERAGE_SUFFIX
│       └── decompose_unsupported_suffix.md   # DECOMPOSE_UNSUPPORTED_SUFFIX
└── profiles/                                 # 语言/语义适配套件（缺失自动回退 default/）
    ├── zh-cn/                                # 27 项完整中文 Schema / 语义套件
    └── en-us/                                # 27 项完整英文 Schema / 语义套件
```

**配套 Exemplar 稀疏回退**：`PromptRegistry#resolveProfiledResource` 接入 `ExemplarServiceImpl` 与 `LLMSemanticModeller`，按 `{externalDir}/exemplars/{stem}.{profile}.{ext}` → `{externalDir}/exemplars/{base}` → `classpath:{stem}.{profile}.{ext}` → `classpath:{base}` 顺序加载。

---

## 三、核心代码变更清单

| 模块              | 新增 / 修改文件                                                                                                                                                                                                 | 说明                                                                                                                                                                                                                                                                                                                                                    |
| ----------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `common`          | `common/src/main/java/com/tencent/supersonic/common/prompt/*`                                                                                                                                                   | 统一提示词引擎（`PromptRegistry`、`PromptSnapshot`、`PromptMarkdownParser`、`PromptContractValidator`、`PromptRenderer`、`PromptScopeContext`、`PromptOverrideContext`、`PromptTraceContext`、`SchemaLanguageDetector`、`PromptProperties`、`PromptConfig`、`PromptDefinition`、`RenderedPrompt`、`PromptReloadResult`、`PromptScope`、`PromptSource`） |
| `common`          | `KeyPipelineLogUtils.java`、`ChatAppManager.java`、`ExemplarServiceImpl.java`                                                                                                                                   | LLM 日志自动打印 `promptMeta` 指纹；`ChatAppManager` 动态跟随最新模板；Exemplar 支持 Profile 回退                                                                                                                                                                                                                                                       |
| `chat/server`     | `NL2SQLParser.java`、`QueryPlanner.java`、`PlainTextExecutor.java`、`DataInterpretProcessor.java`、`ErrorMsgRewriteProcessor.java`、`MemoryReviewTask.java`                                                     | 全部迁入 `PromptRegistry`；`QueryPlanner` 拆解后缀改为受管片段并向复用线程池透传 `PromptScopeContext`                                                                                                                                                                                                                                                   |
| `chat/server`     | `VisualConfig.java`、`Agent.java`、`AgentPromptProfileResolver.java`、`ChatQueryServiceImpl.java`                                                                                                               | 0 DDL 增加 Agent 级 `promptProfile` 并在 `parse`/`execute`/并发子问题链路透传作用域                                                                                                                                                                                                                                                                     |
| `chat/server`     | `PromptController.java`                                                                                                                                                                                         | 超级管理员鉴权接口：`GET /api/chat/prompt/catalog`、`POST /api/chat/prompt/preview`、`POST /api/chat/prompt/reload`                                                                                                                                                                                                                                     |
| `headless/chat`   | `OnePassSCSqlGenStrategy.java`、`LLMSqlCorrector.java`、`LLMPhysicalSqlCorrector.java`、`UnitCompletionSqlGenStrategy.java`、`AgentDataSetMapper.java`、`EmbeddingMatchStrategy.java`、`BaseMatchStrategy.java` | 全部迁入 `PromptRegistry`；`OnePassSCSqlGenStrategy` 与 `LLMSqlCorrector` 支持 `auto` 模式下按单数据集精确判定语言；`BaseMatchStrategy` 透传线程池作用域                                                                                                                                                                                                |
| `headless/server` | `LLMSemanticModeller.java`、`AliasGenerateHelper.java`、`ModelSchemaAIHelper.java`                                                                                                                              | 全部迁入 `PromptRegistry`；修复 `NAME_ALIAS` 漏写 `{{field}}`；`customPrompt` 前缀按活跃 Profile 切换                                                                                                                                                                                                                                                   |
| `launchers`       | `launchers/standalone/src/main/resources/s2-config.yaml`                                                                                                                                                        | 新增 `s2.prompt` 配置项（支持 `S2_PROMPT_PROFILE`、`S2_PROMPT_DIR`、`hot-reload`、`debug-override`）                                                                                                                                                                                                                                                    |
| `evaluation`      | `evaluation/model_eval/prompt_loader.py`、`prompts.py`、`check_prompt_sync.py`、`evaluate.py`                                                                                                                   | 零依赖直读 `common/src/main/resources/prompts/`；`evaluate.py` 支持 `--profile` 与 `--prompt-override-dir` 并在报告中记录指纹                                                                                                                                                                                                                           |
| `webapp`          | `webapp/packages/supersonic-fe/src/pages/Agent/AgentForm.tsx`、`type.ts`                                                                                                                                        | 新增「提示词语言套件」下拉框；新建 Agent 默认留空 `prompt` 跟随系统；提示词框旁展示 `跟随系统默认`/`已自定义覆盖` 徽标与一键恢复/载入按钮                                                                                                                                                                                                               |

---

## 四、配置与日常使用指南

### 1. 服务端配置（`s2-config.yaml` / 环境变量）

```yaml
s2:
  prompt:
    profile: ${S2_PROMPT_PROFILE:default} # 全局默认：default / zh-cn / en-us
    external-dir: ${S2_PROMPT_DIR:} # 外部覆写目录（按 default/ 与 profiles/{profile}/ 存放 .md）
    hot-reload:
      enabled: false # 本地开发可设 true（自动轮询重载），生产建议 false
      interval-seconds: 5
    debug-override:
      enabled: false # 仅 dev/test 开启（允许 preview dryRunLlm 与请求级覆写）
```

### 2. 管理与调试接口（需超级管理员会话 Token）

- **查看全量目录与指纹**：`GET /api/chat/prompt/catalog?profile=zh-cn&includeTemplate=false`
- **单步契约校验与渲染预览**：

  ```bash
  curl -X POST -H "Authorization: Bearer <TOKEN>" -H "Content-Type: application/json" \
    "http://localhost:9080/api/chat/prompt/preview" \
    -d '{"promptId":"S2SQL_PARSER","profile":"zh-cn","variables":{"exemplar":"","question":"查昨天销售额","schema":"Table=[销售数据]","information":"CurrentDate=[2026-12-05]"}}'
  ```

- **外部目录原子热重载（校验失败自动保留上一健康快照）**：`POST /api/chat/prompt/reload`
- **排查日志**：
  - `s2-info.log`：`Resolved Agent promptProfile=auto for agent=... -> zh-cn`
  - `s2-llm.log`：每次 LLM 调用自动输出 `promptMeta: id=..., profile=..., source=..., hash=..., estTokens=...`

### 3. Python 离线评测对比

```bash
# 契约校验（覆盖全部 27 项共享模板）
python3 evaluation/model_eval/check_prompt_sync.py --profile zh-cn
python3 evaluation/model_eval/check_prompt_sync.py --profile en-us

# 多 Profile / 外部覆写目录 A/B 评测
python3 evaluation/model_eval/evaluate.py --dry-run --mode planner --profile en-us
python3 evaluation/model_eval/evaluate.py --config config.json --mode planner \
  --profile zh-cn --prompt-override-dir /tmp/exp-prompts
```

---

## 五、实施与验证记录

| 阶段                                                                                                           | 完成状态 | 验证结果                                                                         |
| -------------------------------------------------------------------------------------------------------------- | -------- | -------------------------------------------------------------------------------- |
| **Phase 1**：`common` 引擎 + 9 项核心迁移 + 日志指纹                                                           | 已完成   | `PromptRegistryContractTest` / `PromptRegistryTest` / 核心调用方回归通过         |
| **Phase 2**：Python 单一事实源 + 调试/热重载接口                                                               | 已完成   | 本地服务 9 项实测通过；Java 与 Python 哈希 100% 一致                             |
| **Phase 3**：剩余 16 项全量外置 + `zh-cn`/`en-us` 套件 + 动态片段与 Exemplar 联动                              | 已完成   | 全仓 27 项 × 3 Profile（81 份解析结果）Java/Python 0 差异；Maven 149/149 通过    |
| **Phase 4-Lite 增强版**：Agent 级 `promptProfile`（含 `auto` 两级识别与线程池透传）+ 跟随系统默认 + 前端配置页 | 已完成   | Maven 172/172 通过（含预热复用线程池防泄漏单测）；前端 `AgentForm.tsx` 0 TS 错误 |

### 后续可选演进（按需）

- 若未来有大量非研发人员在页面直接维护长提示词，可按需补充前端“系统默认模板更新 Diff 对比弹窗”；
- 若需适配日语或其他语种 Schema，只需在 `common/src/main/resources/prompts/profiles/ja-jp/` 放入差异 `.md` 文件并扩展 `SchemaLanguageDetector` 字符集判定即可，引擎与接口无需改动。
