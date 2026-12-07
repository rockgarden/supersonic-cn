# SuperSonic

## 本地开发调试

本地开发需要分别启动后端（Java）和前端（React）。

### 后端

要求：Java 21 + Maven。

先整体构建再启动脚本：

```bash
./assembly/bin/supersonic-build.sh standalone
./assembly/bin/supersonic-daemon.sh start
```

输出：assembly/log/error.log

```log
错误: 找不到或无法加载主类 com.tencent.supersonic.StandaloneLauncher
原因: java.lang.ClassNotFoundException: com.tencent.supersonic.StandaloneLauncher
```

`ClassNotFoundException` 的原因是：`supersonic-daemon.sh` 是从 `assembly/lib/*.jar` 加载类路径的，而 `baseDir` 被解析为脚本所在目录的上一级（即 `assembly/`）。源码仓库里 `assembly/lib/` 并不存在 —— jar 包只存在于构建产物中。

也就是说，**不能直接在源码目录里运行 `supersonic-daemon.sh`**。

正确流程：

```bash
# 1. 构建（会执行 mvn package + 前端打包，产物在 assembly/build/ 下）
./assembly/bin/supersonic-build.sh standalone

# 2. 解压生成的 release zip
cd assembly/build
unzip supersonic-standalone-<version>.zip
cd supersonic-standalone-<version>

# 3. 在解压后的目录里启动（该目录下有 bin/ lib/ conf/）
./bin/supersonic-daemon.sh start
```

`supersonic-build.sh` 会把 `launchers/standalone/target/*.tar.gz` 和前端包打进 `assembly/build/supersonic-standalone-<version>.zip`，解压后的目录才包含 `lib/` 下的所有 jar 和 `conf/` 配置。

如果你只是想做本地开发调试，更简单的方式是跳过 daemon 脚本，在 IDE 中直接运行 `launchers/standalone` 模块的启动类 `com.tencent.supersonic.StandaloneLauncher`（这是合并 Chat + Headless 的默认模式）。

1. 先 `mvn install -DskipTests` 编译依赖模块
2. 配置环境变量

   > 2026-10-14 的提交 9ca13f8791f5895a9f24ebb3afa4dd0bcd19f089 添加了强制要求，提交说明是 fix(auth): require a deployment-specific JWT signing secret。这个提交移除了 appSecret 的公开默认值，并在 AuthenticationConfig.java 增加启动校验。目的是避免部署继续使用公开的 JWT 签名密钥——否则知道默认值的人可能伪造令牌。见 README_CN.md。

   配置方式是：

   ```bash
   <!-- 一次性 -->
   export SUPERSONIC_JWT_SECRET="$(openssl rand -hex 64)"
   <!-- 存于环境变量 -->
   echo "export SUPERSONIC_JWT_SECRET=\"$(openssl rand -hex 64)\"" >> ~/.zshenv
   ```

   随后启动应用；配置文件会将它映射为 supersonic:${SUPERSONIC_JWT_SECRET}。Docker Compose 也要求设置该环境变量。

   如果配置缺失，@Value("${s2.authentication.token.appSecret}") 没有默认值，会在注入配置时失败；如果配置了但格式错误、密钥过短或仍是公开默认值，则会被 @PostConstruct 校验拒绝。校验要求 appKey:secret 映射，密钥至少 64 字节，并拒绝公开默认值。

3. 在 IDE 里运行 `launchers/standalone/src/main/java/com/tencent/supersonic/StandaloneLauncher.java`
4. 默认端口 **9080**，数据库通过环境变量 `S2_DB_TYPE` 控制，默认使用内置的 `h2`，无需额外配置即可启动。

   可以加 JVM 参数指定数据库：java -Dspring.profiles.active=h2

5. 如需 MySQL/PostgreSQL，设置 `S2_DB_TYPE=mysql` 或 `S2_DB_TYPE=postgresql`（对应 `application-mysql.yaml` / `application-postgresql.yaml`）。

启动后访问 <http://localhost:9080> 。

#### 增量编译

以headless/chat,chat/server为例，修改后端代码后，在项目根目录 `/Volumes/mini/git/supersonic-en` 执行以下命令即可：

```bash
mvn -o -pl headless/core,headless/server install -DskipTests -Dspotless.skip=true
```

```powershell
mvn -o -pl headless/core,headless/server install "-DskipTests -Dspotless.skip=true"
```

_(如果需要连同 `launchers/standalone` 一起完整重编译，可跑：`mvn -o -pl headless/chat,chat/server,launchers/standalone -am install -DskipTests -Dspotless.skip=true`)_

重启后端进程：

- 如果是在 IDEA 里直接跑的 `com.tencent.supersonic.StandaloneLauncher`：点击 **Stop → Run** 重启即可。
- 如果是命令行启动的：先停掉旧的 `StandaloneLauncher`（占用 `9080` 端口）再重新启动：

   ```bash
   # 查看并停止占用 9080 端口的后端进程
   lsof -i :9080 -t | xargs kill
   # 重新启动 standalone（如使用特定 profile 如 local/mysql，追加 -Dspring-boot.run.profiles=<profile>）
   mvn -o -pl launchers/standalone spring-boot:run
   ```

#### 测试

部分模块（如 launchers-chat 等）打包时它需要把 reactor 内的模块依赖（如 common:jar）以jar 文件形式打进 texgz。但当前这次 Maven 构建对上游模块 common 没有执行 jar 打包（源码里 mvn test / 断点续跑 -rf ：launchers-chat 这类构建只跑到 test 或未产出/注册 jar），Maven 就把该 inter-module 依赖解析到了编译输出目录 common/target/classes —— 这是一个目录，而 assembly 要求是文件，于是报 "isn't a file"。

按仓库文档的完整构建命令，先走完整的 clean package(或 install)，把各依赖模块的 jar 都产出来，再单独跑测试：

```powershell
# 完整构建(生成所有模块 jar)
mvn clean install -DskipTests "-Dspotless.skip=true"

# 之后单独跑测试，不会触发 launchers-chat 的汇编打包
mvn test "-Dspotless.skip=true"

# 限定模块与单元测试，不会触发汇编打包
mvn test -pl headless/chat -am "-Dtest=SchemaCorrectorTest" "-Dspotless.skip=true"

# 限定模块测试
mvn test -pl launchers/standalone "-Dspotless.skip=true"
```

> bash环境不用加""号。

### 前端

要求：Node.js >= 16，pnpm 9.12.3+。

```bash
cd webapp
./start-fe-dev.sh
```

```powershell
cd webapp
./start-fe-dev.bat
```

前端 dev server 运行后访问 <http://localhost:9000>，接口代理到后端 9080。

注意：`webapp/package.json` 只是 workspace 根配置，实际前端代码在 `webapp/packages/supersonic-fe/`。

## 提示词（Prompt）配置与使用

全仓 27 项提示词模板（25 个业务提示词 + 2 个拆解动态片段）统一采用 **Markdown + YAML Front-Matter（`.md`）** 格式，内置于 `common/src/main/resources/prompts/`，支持多语言套件（`default` / `zh-cn` / `en-us`）、外部目录覆盖、原子热重载，以及按 Agent/数据集语言自动切换。详细架构见 [docs/plans/prompt-management-plan.md](docs/plans/prompt-management-plan.md)。

### 配置项总览

在 `launchers/standalone/src/main/resources/s2-config.yaml`（发布包中位于 `conf/s2-config.yaml`）中提供以下配置：

```yaml
s2:
  prompt:
    profile: ${S2_PROMPT_PROFILE:default}   # 全局默认套件：default / zh-cn / en-us
    external-dir: ${S2_PROMPT_DIR:}         # 外部覆盖目录（留空则仅使用内置模板）
    hot-reload:
      enabled: false                        # 是否自动轮询外部目录热更新
      interval-seconds: 5                   # 轮询间隔（秒）
    debug-override:
      enabled: false                        # 是否开启调试覆写与 preview dryRunLlm
```

**解析优先级（由高到低）**：
`调试请求覆写（仅 debug-override=true）` → `Agent 数据库自定义正文` → `外部目录 profiles/{profile}/` → `外部目录 default/` → `内置 profiles/{profile}/` → `内置 default/`。

**Agent 级语言适配（页面操作）**：
- 在助理编辑页 **基本信息 → 提示词语言套件** 可选：`跟随系统全局配置` / `自动按数据集语言识别 (auto)` / `zh-cn` / `en-us`（修改后需**保存并发布**生效）。
- 在 **大模型配置** 中，提示词留空即「跟随系统默认」（自动随语言套件和外部 `.md` 热更新生效）；存量老助理可点击提示词标签旁的 **恢复跟随系统默认** 解除旧副本锁定。

---

### 开发环境

适合高频调优提示词、免重编译验证及离线评测对比。

#### 1. 准备本地外部覆盖目录（仅需放入要修改的文件）

```bash
mkdir -p /tmp/my-prompts/default/chat
mkdir -p /tmp/my-prompts/profiles/zh-cn/chat

# 复制需要调整的模板进行编辑（未复制的模板自动回退内置版本）
cp common/src/main/resources/prompts/profiles/zh-cn/chat/s2sql_parser.md \
   /tmp/my-prompts/profiles/zh-cn/chat/s2sql_parser.md
```

#### 2. 启动配置（推荐开启自动热重载）

- **IDEA 启动 `StandaloneLauncher`**：在 Run Configuration → Environment variables 中设置：
  ```text
  S2_PROMPT_DIR=/tmp/my-prompts;S2_PROMPT_PROFILE=default
  ```
  如需保存 `.md` 文件后 5 秒内自动生效、并允许单步 LLM 试跑，可在本地临时把 `s2-config.yaml` 中的 `s2.prompt.hot-reload.enabled` 和 `s2.prompt.debug-override.enabled` 设为 `true`（切勿提交到生产配置）。
- **命令行启动**：
  ```bash
  export S2_PROMPT_DIR=/tmp/my-prompts
  export S2_PROMPT_PROFILE=zh-cn
  mvn -o -pl launchers/standalone spring-boot:run
  ```

#### 3. 调试预览接口与日志排查

使用超级管理员登录后的会话 Token（请求头 `Authorization: Bearer <TOKEN>`）：

```bash
# 查看全部 27 项托管模板、命中来源（BUILTIN/EXTERNAL）与 8 位内容指纹
curl -s -H "Authorization: Bearer <TOKEN>" \
  "http://localhost:9080/api/chat/prompt/catalog?profile=zh-cn" | python3 -m json.tool

# 单步渲染预览与草稿契约校验（不跑整条查数链路）
curl -s -X POST -H "Authorization: Bearer <TOKEN>" -H "Content-Type: application/json" \
  "http://localhost:9080/api/chat/prompt/preview" \
  -d '{
    "promptId": "S2SQL_PARSER",
    "profile": "zh-cn",
    "variables": {
      "exemplar": "",
      "question": "查昨天各部门访问次数",
      "schema": "Table=[超音数数据集]",
      "information": "CurrentDate=[2026-12-05]"
    }
  }' | python3 -m json.tool
```

发起对话后可在日志中确认实际命中的模板与版本：
- `logs/s2-info.log`：`Resolved Agent promptProfile=auto for agent=... -> zh-cn`
- `logs/s2-llm.log`：`promptMeta: id=S2SQL_PARSER, profile=zh-cn, source=BUILTIN_PROFILE, hash=43229f3a, estTokens=...`

#### 4. Python 离线评测（与 Java 共享同一份模板）

```bash
# 校验全部 27 项模板契约（支持指定 profile 与外部覆写目录）
python3 evaluation/model_eval/check_prompt_sync.py --profile zh-cn
python3 evaluation/model_eval/check_prompt_sync.py --profile en-us --prompt-override-dir /tmp/my-prompts

# 离线对比评测（dry-run 桩模型；跑真实模型将 --dry-run 替换为 --config evaluation/model_eval/config.json）
python3 evaluation/model_eval/evaluate.py --dry-run --mode planner --profile zh-cn --outdir /tmp/s2_eval_zh
python3 evaluation/model_eval/evaluate.py --dry-run --mode planner --profile en-us --outdir /tmp/s2_eval_en
```

---

### 发布环境

发布包（`supersonic-standalone-<version>.zip` 解压后的目录包含 `bin/`、`lib/`、`conf/`）中，**保持以下生产安全基线**：
- `s2.prompt.hot-reload.enabled: false`（关闭后台文件轮询，改为人工受控触发重载）
- `s2.prompt.debug-override.enabled: false`（禁止请求级覆写与 `dryRunLlm` 接口）

#### 1. 配置外部提示词目录与全局默认套件

在发布目录的 `conf/s2-config.yaml` 中配置（或通过部署脚本/Docker 环境变量注入）：

```bash
# 示例：将外部覆盖目录指向发布包 conf/prompts（可按需挂载外部卷）
export S2_PROMPT_DIR=/opt/supersonic/conf/prompts
export S2_PROMPT_PROFILE=default   # 单语种部署可直接设为 zh-cn 或 en-us；多语种混跑建议在各助理中设为 auto
./bin/supersonic-daemon.sh restart
```

如需为特定语种覆盖 Few-Shot 示例文件，可将对应文件放于 `${S2_PROMPT_DIR}/exemplars/` 下（如 `s2-exemplar.en-us.json`、`s2-buildModel-exemplar.en-us.json`），缺失时自动回退内置默认文件。

#### 2. 线上免重启受控更新（原子校验 + 失败回滚）

1. 将经过测试验收的 `.md` 文件更新到 `${S2_PROMPT_DIR}/default/...` 或 `${S2_PROMPT_DIR}/profiles/{profile}/...`；
2. 使用超级管理员会话 Token 调用重载接口：
   ```bash
   curl -s -X POST -H "Authorization: Bearer <TOKEN>" \
     "http://localhost:9080/api/chat/prompt/reload" | python3 -m json.tool
   ```
3. 核对返回结果：
   - `"success": true` 且 `changedIds` 列出预期变更的提示词 ID，说明新快照已原子切换生效；
   - 若文件存在 YAML 语法错误、未声明占位符或缺失必填变量，接口返回 `"success": false` 与具体 `errors`，**线上自动保留上一健康快照，不影响正在服务的请求**。
4. 通过 `GET /api/chat/prompt/catalog` 或 `logs/s2-llm.log` 中的 `promptMeta` 指纹确认生效版本。
