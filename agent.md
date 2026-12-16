# agent.md · 个人跨智能体上下文

> **个人自用**：在 Claude Code、Codex、Cursor、WorkBuddy 等不同智能体平台之间切换时，把项目现状、约束和已拍板口径喂给当前会话，让新 AI 快速接上，不依赖聊天历史。不是团队文档。
> 核对日期：**2026-12-16**（main `13530f1`）。易变数字（契约计数、表/索引数）以 `npm run check:contracts` 和 PG16 实测为准，不手抄。
> 优先级：`packages/contracts/openapi/v0.1.json`（契约真源）＞ `COLLABORATION.md`（仓库既有合并规则）＞ 本文 / `README.md` ＞ `docs/` 旧台账。发现本文过时就直接改本文。

---

## 1. 项目概述

**一句话**：让 AI 替你上网办事——你在网页上看、随时能抢过来自己操作、事后能回看全过程。云端真 Chromium 浏览器 + Agent 执行任务 + 人在网页上接管 + 录像回放。不是浏览器，不是大模型，是「AI 上网干活 + 全程可管」的平台。

仓库是 **monorepo**：

| 组成部分 | 技术栈 | 角色定位 |
|---|---|---|
| `apps/web` | Vue 3 + Vite + Element Plus + TypeScript | Web 控制台（12 条路由） |
| `apps/server` | Spring Boot 3 + Java 17/21，Maven Wrapper | 任务控制面：鉴权、会话编排、业务 API、数据持久化 |
| `apps/browser-worker` | Spring Boot 3 + Playwright Java | 浏览器执行体：一容器一 Chromium，推帧 + 输入中继 |
| `packages/contracts` | OpenAPI 3.0.3 + Node 脚本 | 跨模块契约唯一真源（C1~C6）+ 生成/自检 |

**当前完成度（12-16 核对，别按旧印象）**：

- **M1**：后端账户/项目/JWT + 服务令牌过滤器已实现（`m1` 约 18 个 Java 文件）；前端页面尚未落。
- **M2**：会话生命周期、WS 帧通道、录像与对象存储、`ObjectStoreJanitor` 已实现（`m2` 约 41 个 Java 文件 + `browser-worker`）；前端 `/browsers` 已接 `LiveView`。
- **M3**：**业务代码尚未开始**（`m3` 只有 `package-info.java`；5 张表已在 `schema.sql`），是当前主要待开发模块。
- **M4**：回放读接口（`ReplayController` 等 9 个 Java 文件）+ `ReplayPage.vue` 组件已有；路由仍指向占位组件。
- **M5**：仅 `package-info.java`（工作流未开始）。
- **M6**：Profile 存储与观测、评测中心 C6 后端已实现（`m6` 约 28 个 Java 文件）；前端 `/profiles`、`/evaluation` 已接真实页面。
- 其余路由（`/`、`/tasks*`、`/login`、`/settings`、`/workflows`）仍是 `PagePlaceholder`。

---

## 2. 目录结构

```text
mini-browser-use-agent/
├── agent.md                         # 本文（个人跨平台 AI 上下文，非团队文档）
├── COLLABORATION.md                 # 自留地、公共文件、撞车处理、分支规则（改代码前必读）
├── README.md                        # 环境准备、三步跑通、已验证记录、已知边界
├── apps/
│   ├── web/                         # Vue 3 前端
│   │   └── src/
│   │       ├── main.ts / App.vue    # 公共，勿改
│   │       ├── api/client.ts        # 统一 request()（鉴权注入由 M1 维护）
│   │       ├── router/index.ts      # 12 条路由（全局，勿改）
│   │       └── views/M1..M6/        # 各模块页面自留地
│   ├── server/                      # Spring Boot 主服务
│   │   ├── Dockerfile
│   │   └── src/main/
│   │       ├── java/com/minibrowser/server/
│   │       │   ├── ServerApplication.java / controller/HealthController.java   # 公共，勿改
│   │       │   ├── m1..m6/                                                   # 六个模块自留地
│   │       │   └── contract/                                                 # （生成物在 target，不入库）
│   │       └── resources/
│   │           ├── application.yml / application-postgres.yml
│   │           └── db/schema.sql       # 全部建表脚本（18 表 / 58 索引，12-15 实测）
│   └── browser-worker/              # Playwright 浏览器 Worker（端口 8081）
├── packages/contracts/
│   ├── openapi/v0.1.json            # ★ 契约单一真源（C1~C6）
│   ├── ws/v0.1.md                   # WS 帧协议真源（二进制帧/文本帧/背压/close code）
│   ├── src/types.ts                 # 由 gen:types 生成的 TS 类型，勿手改
│   ├── scripts/{check,generate}.mjs
│   ├── README.md / CONTRIBUTING.md / CHANGELOG.md
├── deploy/docker-compose.yml        # PostgreSQL 16 + Redis 7 + MinIO + server + worker
├── .github/workflows/{ci,docker-build}.yml
├── .env.example                     # 环境变量模板（复制为 .env）
├── pom.xml / package.json / mvnw / mvnw.cmd
```

---

## 3. 核心模块与职责

### 3.1 业务模块（M1~M6）

每个模块的自留地 = 前端 `views/Mx/` + 后端 `com.minibrowser.server.mx`。路由路径**固定，不要改**。

| 模块 | 职责 | 前端目录 | 后端包 | 路由 | 相关契约 |
|---|---|---|---|---|---|
| M1 账户·项目·权限 | 注册登录、JWT、项目与成员、按 projectId 隔离、服务令牌 | `views/M1/` | `m1` | `/login`、`/settings` | C1 |
| M2 云浏览器基础设施 | 会话生命周期、WS 帧通道、控制权锁、录像落对象存储、`ObjectStoreJanitor`；含 `apps/browser-worker` | `views/M2/` | `m2` + `browser-worker` | `/browsers` | C2、C4 |
| M3 任务主链路 | 案例库首页、任务列表/创建/详情、Agent 循环、人工接管确认、管理 Profile 观测上报 | `views/M3/` | `m3` | `/`、`/tasks`、`/tasks/new`、`/tasks/:id`、`/tasks/:id/approval` | C3 |
| M4 录制回放与产物 | 回放页、事件时间轴、截图/文件聚合、失败定位 | `views/M4/` | `m4` | `/tasks/:id/replay` | C4 |
| M5 工作流 | 工作流模板/参数/复制（未开始） | `views/M5/` | `m5` | `/workflows` | C1、C2 |
| M6 评测中心 + Profile | 测试集接入、成绩/成本/失败分布、报告导出、Profile 认证/检查/观测 | `views/M6/` | `m6` | `/evaluation`、`/profiles` | C5、C6 |

> **Profile 归属在 M6**（12-06 已统一：`m6` 包 + `views/M6/` + `/profiles` 的 `meta.module=M6`）。别再往 `m5` 里加 Profile 代码。

### 3.2 公共文件（不属于单一模块，别乱改）

| 文件 | 谁能改 |
|---|---|
| `apps/server/.../ServerApplication.java`、`controller/HealthController.java` | 组长 |
| `apps/web/src/main.ts`、`App.vue`、`api/client.ts`、`components/PagePlaceholder.vue`、`router/index.ts` | 组长；**鉴权三件套**（`api/auth.ts`、`api/client.ts`、`router/index.ts` 登录守卫）由 M1 统一维护 |
| `packages/contracts/openapi/v0.1.json` | 提 PR 全员 review |
| `.github/workflows/*`、根 `pom.xml`、根 `package.json` | 组长 |
| `apps/server/src/main/resources/db/schema.sql` | 改表单独 DDL PR，遵守 §6.4 约定 |

### 3.3 契约（C1~C6）

契约全部声明在 `openapi/v0.1.json` 的 `x-contracts`，当前实测：**6 条契约 / 53 个操作 / 94 个 schema / 34 个错误码**（`npm run check:contracts`，12-16）。

| 编号 | 约定 |
|---|---|
| C1 | JWT + `X-Project-Id`，服务端按 projectId 强制过滤 |
| C2 | 会话生命周期 + 控制权锁（同一会话同一时刻只有一个控制方，冲突 409） |
| C3 | 任务事件流只追加不改，时间戳服务器 UTC 毫秒 |
| C4 | 录像与截图对象 key，时间轴与 C3 事件对应 |
| C5 | Profile 只传引用（`storageRef` / `profileId` + `profileVersion`），明文不出边界 |
| C6 | 官方 v2 submission schema，开发/正式分库 |

服务间鉴权：`securitySchemes.serviceAuth` = `apiKey` in header **`X-Service-Token`**（独立头，不是 `Authorization` 加前缀）。

---

## 4. 依赖与运行方式

### 4.1 环境要求

| 依赖 | 要求 | 说明 |
|---|---|---|
| JDK | 17 或 21 | 编译目标 17；`java -version` 显示 1.8 说明 `JAVA_HOME` 没指对 |
| Node.js | ≥ 18 | 契约脚本与前端 |
| Maven | 不用装 | 仓库自带 Wrapper，首次自动下载 |
| Docker | 可选 | 起基础设施或容器化时才需要，守护进程要开 |
| Chromium | 可选 | 本机直跑 `browser-worker` 时装一次；Docker 镜像已内置 |

Windows：Git Bash 用 `./mvnw`；CMD/PowerShell 用 `mvnw.cmd`（根 `package.json` 的 `build:java`/`test:java` 写死 `./mvnw`，只在 bash 类终端可用）。

### 4.2 端口

Web 5173 ｜ server 8080 ｜ browser-worker 8081 ｜ PostgreSQL 5432 ｜ Redis 6379 ｜ MinIO 9000 / 9001。

### 4.3 常用命令（仓库根执行）

| 目的 | 命令 |
|---|---|
| 契约自检 | `npm run check:contracts` |
| 重生成 TS 类型 | `npm run gen:types`（写 `packages/contracts/src/types.ts`） |
| 前端安装 / 开发 / 构建 | `npm --prefix apps/web install` ／ `npm run dev:web` ／ `npm --prefix apps/web run build` |
| 前端 + 契约一起校验 | `npm run check` |
| 后端打包 / 测试 | `./mvnw -q -DskipTests package` ／ `./mvnw -B test` |
| 起基础设施 | `npm run dev:infra`（= `docker compose -f deploy/docker-compose.yml up -d`） |
| 本地装 Chromium（跑 Worker 前一次） | `./mvnw -pl apps/browser-worker exec:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"` |

### 4.4 启动

```bash
# 后端：默认 H2 内存库，零外部依赖
./mvnw -q -DskipTests package
java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar
curl --noproxy '*' http://127.0.0.1:8080/api/health

# 后端：PostgreSQL profile（先起基础设施）
npm run dev:infra
java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar --spring.profiles.active=postgres

# 前端：Vite 代理 /api、/ws 到 8080
npm --prefix apps/web install && npm run dev:web

# 全链路容器化
npm run dev:infra
docker compose -f deploy/docker-compose.yml up -d --build
```

- 探活只认 `/api/health`（不查库，UP ≠ 数据库通）。
- H2 默认 `create-drop`，重启数据全丢；要保留数据用 postgres profile（`ddl-auto=validate`，表必须由 `schema.sql` 先建好）。
- 契约 `servers[0].url` 已含 `/api`，`paths` 里写 `/health` 等相对路径，别误判成缺前缀。

---

## 5. 开发/调试流程

1. 从 `main` 切 `feature/v0.1/<你的名字>`（见 §6.1）。
2. **先定契约再写实现**：接口字段有变化 → 改 `openapi/v0.1.json` → `npm run gen:types` → `npm run check:contracts`（§6.3）。
3. 后端只在自己的 `mx` 包里加 Controller / Service / Entity / Repository；需要新表走 `schema.sql` 的 DDL PR（§6.4）。
4. 前端只在自己的 `views/Mx/` 里建组件，调接口统一用 `api/client.ts` 的 `request()`；组件写好后把「组件路径 + 路由」发组长替换 `router/index.ts` 的 `component`（或按现状由组长统一改）。
5. 本地自测：`npm run check` + `./mvnw -B test`，与 CI 对齐。
6. 推分支、开 PR，等 CI 全绿 + 组长 review。

**调试要点**

- H2 重启丢数据是预期；验收/长任务用 postgres profile。
- 改契约后必须 `gen:types`；`src/types.ts` 与真源不同步时 `check:contracts` 会红（第 19 条断言）。
- Java 契约 model 由 `openapi-generator-maven-plugin` 生成到 `target/generated-sources/openapi`（包 `com.minibrowser.server.contract.model`），**生成物不入库**，与手写 DTO 并存。
- 前端构建 1MB chunk 警告来自 Element Plus 全量引入，骨架阶段忽略，不要为此改 `main.ts`。
- Windows 控制台中文乱码加 `-Dfile.encoding=UTF-8` 或改终端编码。

---

## 6. 项目约束（仓库既有规则，AI 照此执行）

> 以下来自仓库 `COLLABORATION.md` 与契约规范。仓库按模块分工、有公共文件归属；不管当前用哪个智能体平台，进仓库干活都按这套来，别绕。

### 6.1 分支与提交

```bash
git checkout main && git pull
git checkout -b feature/v0.1/<你的名字>
```

- **禁止直推 `main`**（保护分支），一律 PR。
- 分支名规范只有 `feature/v0.1/<名字>`（不是 `feature/0.1/`）。
- 旧分支/已合并/废弃的契约分支**不要复用**（如 `feat/m3-contract-service-auth`、`feat/m3-contract-obs-media`、`feat/m3-ddl-schema`），新改动从最新 `main` 新切。
- 提交风格：`feat:` / `fix:` / `docs:` / `chore:` / `test:`，一句话说清改了什么。
- 一个 PR 只做一件事；别夹带无关格式化改动（全仓 LF，`.gitattributes` 已约束）。
- PR 正文写清「改了什么 / 影响谁 / 谁提供、谁消费、缺了会怎样」，涉及他人模块时 @ 对方；等 CI 绿 + review。
- **密钥永不提交**：只放本地 `.env`（已 gitignore）。`.env`、`*.key`、`*.pem`、`application-local.yml` 不入库。

### 6.2 谁能改什么

| 情况 | 做法 |
|---|---|
| 自己模块目录/包内 | 随便改，你就是 owner |
| 想改 `router/index.ts` | 不改，组件路径+路由发组长统一换 |
| 想改 `App.vue` / `main.ts` / `api/client.ts` / `PagePlaceholder.vue` | 先在群里说，组长同意后由组长改（鉴权三件套归 M1） |
| 想改 `ServerApplication` / `HealthController` | 走组长 |
| 需要别的模块的数据 | 走契约调接口，**不 import 别的 `mx` 包里的类、不直接 new 别人的 Service** |
| 需要别人在接口上加字段 | 提契约 PR 并 @ 对方，**不偷偷改别人代码/schema** |

### 6.3 契约变更六步

```bash
# 1. 只改真源 packages/contracts/openapi/v0.1.json
# 2. npm run gen:types
# 3. npm run check:contracts（红了按报错改，不许 --force 绕）
# 4. 读 git diff：应只出现 v0.1.json / src/types.ts（+ 涉及 README.md 码表 / CHANGELOG.md）
# 5. CHANGELOG.md 加一行：改了什么 / 影响谁 / 对方要动什么手
# 6. 提 PR：正文回答「谁提供 / 谁消费 / 缺了会怎样」，@ 受影响的人
```

硬约束（细则见 `packages/contracts/CONTRIBUTING.md`）：

- **禁止手写类型副本**：TS 由脚本生成，Java model 由 Maven 插件生成。
- **同一个 `path + method` 只能有一份定义**，不要再起 overlay 分别定义已有接口（静默覆盖踩过三趟）。
- **加字段先答三问**：谁提供（C1~C6 归属）？谁消费（对方不改会挂吗）？缺了会怎样（决定 required）？
- **可空字段只有两种写法**：可能不出现 → 不进 `required`；一定出现但可能为 null → 进 `required` + `nullable: true`。禁止「required + 描述里写可能缺省」。`$ref` 旁的 `nullable` 无效。
- **4xx/5xx 用 `application/problem+json`**：`$ref ErrorBody` 或 `allOf: [{$ref ErrorBody}, 扩展]`（≥2 项）；禁止 inline。
- **错误码六规则**：只追加不删不改名；kebab-case + 域前缀；`type = "urn:minibrowser:error:" + code`；新增码同步 `README.md` 码表（脚本双向断言）；通用码锁死（`invalid-argument` / `unauthenticated` / `internal`）；一个码固定一个 HTTP status。
- **加/改 `check.mjs` 断言必须反向验证**（改红一次确认报错指对原因再改回）。
- **契约计数不手抄**：对外只写「以 `check:contracts` 输出为准」。
- 文档同步：改契约/表设计等影响面大的，在 `docs/对接确认/` 留带日期文档；如需共享再同步飞书 wiki（见 §9）。

### 6.4 数据库与 `schema.sql` 约定

`schema.sql` 头部写死 5 条约束 + 幂等，改表时不要破坏：

1. 不用 `JSONB`（H2 建不出来），JSON 一律 `VARCHAR(4000)`。
2. 不用 `AUTO_INCREMENT`，统一 `GENERATED BY DEFAULT AS IDENTITY`。
3. 不建物理外键（`*_id` 只是逻辑引用）。
4. 枚举不加 `CHECK`（加值要改表，值域由应用层校验）。
5. 时间统一 `TIMESTAMP`，不用 `TIMESTAMPTZ`。
6. 全部 `IF NOT EXISTS`，脚本可重复执行。
7. **引用 M3 id（run/task）的列一律 `VARCHAR(36)`**（契约 `format: uuid` 带横线 36 字符）；`VARCHAR(32)` 只用于 `type` / `error_code` / `failure_category` / `icon`。
8. 改表**单独提只含 DDL 的 PR**；PG16 容器实测两遍 rc=0 并核对表/索引数（当前 18 表 / 58 索引，12-15 实测）；H2 以 CI 用例为准（未实测要如实说）。

**M3 五张表**（已随 PR #37 合入 main，设计见 `docs/对接确认/08-M3数据库表设计-2026-12-13.md`）：`agent_case`、`agent_task`、`agent_run`、`agent_run_event`、`agent_run_artifact`。

- `agent_run_event`：`UNIQUE (run_id, seq)`，seq 严格连续、只追加。
- `agent_run_artifact`：`UNIQUE (run_id, seq)` 用于契约 `content?seq=N` 唯一取图；`artifact_key` 另设 UNIQUE 防重兜底。
- `agent_run.session_status` **不落库**（M2 空闲回收不回调，快照必过期）；`RunDetail.sessionStatus` 由 `GET /runs/{id}` 现查 M2 填，查不到就不返回（可选字段）。
- `agent_run` 另有 `reject_count`、`version`（JPA `@Version`）、`resume_action` 等内部列；`RunDetail` 24 字段中仅 `sessionStatus`、`evidenceScreenshots` 不直接对应列。

---

## 7. 配置说明

| 文件 | 作用 |
|---|---|
| `apps/server/src/main/resources/application.yml` | 默认：8080、H2、security、M2 相关、对象存储 TTL 等 |
| `application-postgres.yml` | postgres profile：PG 连接、`ddl-auto: validate` |
| `apps/browser-worker/.../application.yml` | 8081、Chromium 无头/视口、screencast |
| `deploy/docker-compose.yml` | 基础设施 + 两服务编排 |
| `.env.example` | 环境变量模板，复制为 `.env` |

关键环境变量：

| 变量 | 作用 |
|---|---|
| `JWT_SECRET` | HS256 签名密钥（`app.security.jwt-secret`），≥32 字节必填，生成 `openssl rand -base64 32` |
| `SERVICE_TOKEN` | 服务间令牌（`X-Service-Token`）；server 与 browser-worker **必须同值**；未配置时服务接口拒绝一切（401） |
| `SERVICE_TOKEN_PROJECT_ID` | 服务令牌绑定的单项目作用域；M6 observations / M2 redeem 用来校验归属，不一致或为空返回 403 `project-mismatch` |
| `JWT_TTL_SECONDS` | 登录令牌有效期，默认 7200 |
| `DB_URL` / `DB_USER` / `DB_PASSWORD` | postgres profile 连接 |
| `REDIS_HOST` / `REDIS_PORT` | Redis 地址 |
| `DEEPSEEK_BASE_URL` / `DEEPSEEK_API_KEY` / `DEEPSEEK_MODEL` | 模型服务（阿里云百炼 OpenAI 兼容；变量名是历史命名别改），Key 只放 `.env` |
| `MINIO_USER` / `MINIO_PASSWORD` | MinIO 账号 |
| `VITE_API_TARGET` / `VITE_WS_TARGET` | 前端开发代理目标（默认 `http://localhost:8080` / `ws://localhost:8080`） |

---

## 8. 已拍板的跨模块口径（写代码直接照这个）

### 8.1 serviceAuth 与 C5 observations

- **服务面**：独立 header `X-Service-Token`（`securitySchemes.serviceAuth`），**不放 `Authorization`、不用前缀分流**；server 读 env `SERVICE_TOKEN`、整串常量时间比较，未配置拒绝一切（401）。
- **`POST /api/profiles/{profileId}/observations`**（M3 调用，C5 实现已合 main，PR #42）：
  - 只带 `X-Service-Token`，**不带 `Authorization`、不读 `X-Project-Id`**。
  - body 严格 5 字段：`profileVersion`（int64≥1；传 run 启动时 pin 的 `agent_task.profile_version` 快照，不现查当前版本）、`result`（`LOGGED_IN` / `LOGIN_REQUIRED` / `UNKNOWN`）、`runId`、`stepIndex`（int≥0；0=未动作撞登录墙，>0=运行中登出；不是事件 `seq`，按实际已执行的 Agent 步数）、`observedAt`（int64 **epoch ms**）。多字段/少字段 400。
  - 幂等键 `(runId, profileVersion, stepIndex)`：首次 200（`stored` true/false）；重复或并发提交 202 `stored=false`（PR #45 `c624a86` 已做并发重放，**尚待合 main**）。
  - `403 project-mismatch`：`SERVICE_TOKEN_PROJECT_ID` 与 `profile.project_id` 不一致或为空（方案 (a)：M6 自校，不依赖 M1 scope）。联调时 server 必须同时配 `SERVICE_TOKEN` 与 `SERVICE_TOKEN_PROJECT_ID`。
  - `401` 令牌未配/不匹配；`404 profile-not-found`；`410 profile-deleted`；`500` 未预期。
  - 状态回写只在 `profileVersion == currentVersion`：`LOGGED_IN→VALID`、`LOGIN_REQUIRED→EXPIRED`；旧版本与 `UNKNOWN` 只记录不改状态。
  - M3 全程 best-effort：拿不到令牌或调用失败只打 warn，不阻塞 run、不改 run 状态；`202` 与 `200 stored=false` 都当成功不重试。

### 8.2 M3 ↔ M2 边界

- **controlVersion 是同一把锁，M2 是权威**：真源 `browser_session.control_version`，CAS 只在 M2 `transferControl` 一处。`agent_run.control_version` 只是**镜像**（初值 0，M2 转让成功后同步新版本，**M3 绝不自行 +1**）。M3 confirm 先用请求值比本地镜像，不符直接 409 `session-version-conflict`；相符再用同值作 `expectedVersion` 调 M2；M2 返 409 时以 M2 为准刷新镜像并返 409，不自动重试。
- **`agent.action` 只写 `agent_run_event`**，不双写 `browser_session_event`（契约无接口/无类型定义、M2 零实现）。两表 `seq` 独立不对齐，关联靠 `sessionId`/`runId`；反查建会话时传 `correlationId = runId`（纯 UUID，不加前缀，每次必传）。
- **截图 key 写两处同值**：`agent_run_artifact.artifact_key` + 对应事件 `agent_run_event.screenshot_key`（`screenshotKey` 单值，一事件一张图）。`is_evidence` 不独立录入，由 key 前缀派生：`snap-` → TRUE + `retention_until NULL`；`obs-` → FALSE + 24h。**对象删除权唯一在 M2 `ObjectStoreJanitor`**（`snap-`/`profile-` 永久豁免、`obs-` 24h、`rec-`/`recf-` 30d）；M3 不建清理任务、不删对象，`evidence_retention_until` 只供 M4 展示。
- **`stop_reason` 两边独立**：`agent_run.stop_reason` 取 `StopRunRequest.reason`（user/system/deadline，`RunDetail` 不暴露）；`browser_session.stop_reason` 是 M2 内部值（契约未定义）；不互抄。
- **STOP 双 CAS 补偿**：M3 run 侧 CAS 成功即 `STOPPED`；随后调 M2 `POST /sessions/{id}/stop` 若返 409/404，按「已停/已回收」吞掉并记 system 事件，**不回滚 run**（M2 stopSession 幂等；回滚会把已 STOPPED 的 run 拉回 RUNNING）。
- **失败与终态口径**：`POST /sessions` 的 410 是 `profile-deleted`；`profile-login-required` 是 409；`RunFailReason` 共 13 值（含 `PROFILE_DELETED`）；`WAITING_CONFIG` 是死胡同（`POST /runs` 无 taskId，每次新建 task+run），判准终态、`resumeAction = NEW_RUN`、旧 run `STOPPED`。
- **证据帧清理**：`snap-` 证据帧永久保留归 M2；M3 不建第二个删除源；`evidence_retention_until` 非删除触发器。

### 8.3 契约与 PR 状态（12-16 核对）

- main `13530f1`：PR #37（M3 五表 DDL）已合、#41（M1 账户项目三表）已合、#42（M6 C5 存储与观测）已合；**#45（M6 并发观测重放 + 403 project scope，head `c624a86`）open 待合**。
- M3 写代码前必读（工作区根 `docs/`，非本仓库内）：`docs/对接确认/08-M3数据库表设计-2026-12-13.md`（表设计 + 接入约束 + 边界拍板）与 `docs/M3-契约基线-v1.1-合并M2冻结清单-2026-12-11.md`。

---

## 9. 文档地图与个人工作习惯

> 说明：`docs/` 位于仓库外的本机工作区根（`D:/browser-use-agent/docs`，与仓库同级），不在 git 仓库里；换机器/换平台时注意路径，仓库内规范看 `COLLABORATION.md` 与 `packages/contracts/*`。需要跨机器看时再同步飞书 wiki 备份。

| 文档 | 内容 |
|---|---|
| `COLLABORATION.md` | 自留地、公共文件禁改清单、契约流程、撞车处理 |
| `packages/contracts/README.md` | 错误码六规则 + 前缀分配 + 码表（`check` 读它） |
| `packages/contracts/CONTRIBUTING.md` | `check.mjs` 断言表、可空写法、409 扩展体、常见报错对照 |
| `packages/contracts/CHANGELOG.md` | 每次契约改动一行 |
| `packages/contracts/ws/v0.1.md` | WS 帧协议真源 |
| `README.md` | 环境准备、三步跑通、实测记录、已知边界 |
| `docs/M3-契约基线-v1.1-合并M2冻结清单-2026-12-11.md` | 字段级口径表（能写代码 / 待定） |
| `docs/M3-详细设计.md`、`docs/M3-功能拆分与排期.md` | M3 设计/排期 |
| `docs/对接确认/08-M3数据库表设计-2026-12-13.md` | M3 表设计、C5 observations 接入、M2 边界拍板 |
| `docs/对接确认/` 其余 | 过程台账（回执/验收/审计），**不是当前口径**；以基线文档 + 真源为准 |

个人工作习惯：
- 跨模块有结论就落 `docs/对接确认/` 一份带日期文档，写清「原文/实测/修法/待办」，附可直接转发的话术（需要回复对方时直接复制）。
- 重要文档按需同步飞书 wiki（M3 08 文档节点 `PnsqwwrAiibawrkOkMyc9IefnLg`，用 `lark-cli` overwrite）；同步后回读比对关键内容。
- 对外汇报、PR 正文不手抄易变计数（契约计数/表数）；写「以 check 输出为准」或注明实测日期。
- 本地 `.workbuddy/memory/` 记工作日志（项目内，不提交）；长期偏好放个人 `MEMORY.md`。

---

## 10. 关键注意事项

### 10.1 已知坑（踩过，别重踩）

| 现象 / 坑 | 原因与处理 |
|---|---|
| 删了 Dockerfile 里 `COPY packages/contracts/openapi` 后 CI `check` 绿但 Docker 构建红 | server `generate-sources` 依赖契约 JSON；这行不是多余 |
| `openapi-generator-maven-plugin` 四个配置不可随手改 | `openApiNullable=false`、`useJakartaEe/useSpringBoot3=true`、`annotationLibrary/documentationProvider=none`、`generateApis/generateSupportingFiles=false`（详见 README） |
| 改了契约忘了 `gen:types` | `check:contracts` 第 19 条红（types.ts 不同步） |
| 新错误码只加 enum 忘了 README 码表 | `check:contracts` 第 11/12 条双向断言红 |
| 新 4xx/5xx 写成 inline 对象 | 必须 `$ref ErrorBody` 或 `allOf` 扩展体 |
| ID 列宽写 32 | 引用 M3 run/task id 的列必须 `VARCHAR(36)`（uuid 带横线） |
| 需要别的模块数据直接 import 对方包 | 走契约接口 |
| 把 `main` 当开发分支直推 | 保护分支，一律 PR |
| `java -jar` 起不来，jar 只有 4KB | 父 POM 用 `dependencyManagement` 导入时，子模块必须显式绑 `spring-boot-maven-plugin` 的 `repackage` execution（两个子模块已配） |
| Windows 上 `./mvnw` 找不到 | 用 Git Bash；CMD/PowerShell 用 `mvnw.cmd`；JDK 17/21 的 `JAVA_HOME` 要在 PATH 前 |
| 本机 curl 访问 localhost 502 / 超时 | 本机有代理时加 `--noproxy '*'`；用 `127.0.0.1` 而非 `localhost` |
| 端口占用 | 8080 等常被其他进程占，`netstat -ano \| grep :8080` 查 PID 再处理 |
| 后台进程随 shell 退出被回收 | 用工具的后台方式；别用 `&` 挂起长驻进程 |
| 中文控制台乱码 | 加 `-Dfile.encoding=UTF-8` 或改终端 |
| 换行符整文件标红 | `.gitattributes` 强制 LF，检查 IDE 设置 |
| 用旧分支继续推 | `feat/m3-contract-*`、`feat/m3-ddl-schema` 等已合/废弃分支不要复用 |
| H2 与 PG16 兼容性 | 本地无 H2 完整环境时以 CI 为准，文档里如实写「未实测」 |

### 10.2 安全与数据

- `.env`、`*.key`、`*.pem`、`application-local.yml` 已在 `.gitignore`：**密钥只放本地**，不提交、不发群、不写代码常量。
- 运行数据（`data/postgres`、`data/redis`、`data/minio`、`recordings/`、`screenshots/`）不入库。
- compose 里开发默认密码上线前必须换。
- 提交前 `git status` 扫一眼，确认没有 `.env`、`target/`、`node_modules/` 混进暂存区。

### 10.3 架构红线

- **一容器一浏览器**：Worker 只负责浏览器生命周期、帧推送、输入中继；Agent 决策归 server，录像归 M4。
- **跨模块只走契约**，禁止直接依赖对方内部类。
- **事件流只追加**：C3 `TaskEvent` 不可修改，时间戳一律服务器 UTC 毫秒。
- **敏感态不出边界**：Profile 只传 `storageRef` / `profileId`+`profileVersion`，明文不出服务边界。
- **按 projectId 强制过滤**：服务端做隔离，不靠前端。
- **健康检查不查库**：`/api/health` 保持轻量静态状态。

---

## 11. 新会话 5 分钟自检

> 换智能体平台 / 开新会话时，先跑这三条确认基线没漂移。

```bash
git status -sb && git log --oneline -5 origin/main    # 确认基线
npm run check:contracts                               # 契约 OK + 当前计数
./mvnw -B test                                        # 后端测试绿
```

- [ ] 我只改了自己模块目录 / 契约 PR 允许的文件
- [ ] 没动公共文件、没 import 别的模块 Service
- [ ] 改契约：`gen:types` + `check:contracts` + CHANGELOG + PR 三问 + @ 受影响人
- [ ] 改表：单独 DDL PR + 5 条 schema 约定 + PG16 两遍幂等
- [ ] 没提交任何密钥
- [ ] 跨模块口径有变化：同步 `docs/对接确认/`，需要时知会对方

**本文与真源冲突时以真源为准，并顺手改本文。**
