# M6 Week2 自测记录与接口调用清单（v0.1）

- 日期：2026-12-15（2026-12-16 更新；2026-12-16 晚补充真实 Redis 与 C6 端到端证据、前端页面验收；2026-12-19 更新 M6 页面接入 M1 统一登录会话后的 UI 验收，并补充 `/profiles` 的 C5 四个前端入口验收；2026-12-20 同步 main `f27274c`，复核回归通过：33 个测试套件 / 232 tests 全绿，`npm run check` 通过，并更新 M3 现状）
- 负责人：M6 胡轩齐
- 仓库：`m6/repo`
- 分支与基线：`feature/v0.1/huxuanqi`；PR #42 已合入 main `13530f1`；PR #45 已合入 main `3944745`；PR #48 已合入 main `ba35a3b`；2026-12-19 已 `git merge origin/main` 同步至 `c86c969`（含 M2 #44/#46/#47、M1 PR #49/#50 的统一登录与项目会话）
- 环境：Windows + PowerShell，JDK 17，Node 18+，Maven Wrapper；默认 H2 内存库

## 0. 本记录覆盖范围

| 模块 | 接口/页面 | 状态 |
|---|---|---|
| C5 Profile | `POST/GET/DELETE /api/profiles`、`GET /api/profiles/{profileId}` | 已实现、已自测 |
| C5 Profile | `PUT /api/profiles/{profileId}/storage-ref`、`POST /api/profiles/load`、`POST /api/profiles/{profileId}/verify`、`POST /api/profiles/{profileId}/observations` | 已实现、已自测（见下方已知缺口） |
| C5 Profile | `POST /api/storage-refs/redeem` | M2 实现已合入 main；**真实 Redis 6380 联调已验证**（2026-12-16，证据见 §2.3 与 `m6/repo/evidence/week2/load-redeem-redis-e2e.json`） |
| C6 评测 | `/api/eval/runs` 6 个操作（创建/列表/详情/任务/报告/取消） | 已实现、已自测；**真实服务端到端已验证**（2026-12-16，证据见 §2.3 与 `m6/repo/evidence/week2/c6-eval-e2e.json`） |
| 前端 | `/profiles`（列表/新建/删除/详情/更新登录态/验证/加载）、`/evaluation`（列表/新建/详情/报告/取消） | 已实现、已构建；**真实浏览器 UI 验收已验证**（2026-12-16、2026-12-19，证据见 §2.4、§2.5、§2.6） |

2026-12-19 补充：`/profiles` 与 `/evaluation` 已接入 M1 统一登录会话（复用 `@/api/session` 的 `getProjectId()`，由 `client.ts` 自动注入 `Authorization: Bearer` 与 `X-Project-Id`），移除了页面内的手工项目 ID 输入以及 `m6.profiles.projectId` / `m6.eval.projectId` 两个旧本地键；页面受全局路由守卫保护，验收见 §2.5。

## 1. 本地启动

默认 H2、对象存储本地目录。当前 main 已包含 M2 的 Redis ref 实现（PR #44/#46 后）；本地只测 M6 接口时仍可显式使用内存 ref-store（**仅本地自测；联调 Redis 时不要打开这个模式**）：

```powershell
$env:SERVICE_TOKEN = 'demo-service-token'
$env:SERVICE_TOKEN_PROJECT_ID = '<真实 projects.id>'
.\mvnw.cmd -q -DskipTests package
java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar --app.profile.ref-store=memory
```

需要和 M2 的 redeem 联调时，使用真实 Redis（胡梅环境是 6380；先用 `redis-server --port 6380 --save "" --appendonly no` 启动，确保 server 与 redeem 使用同一个 Redis/端口）：

```powershell
$env:REDIS_HOST = 'localhost'
$env:REDIS_PORT = '6380'
$env:SERVICE_TOKEN = '<与 worker 一致的服务令牌>'
$env:SERVICE_TOKEN_PROJECT_ID = '<真实 projects.id>'
java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar
```

胡梅机器上的 Redis 路径示例：`/d/Apps/Redis-x64-5.0.14.1/redis-server.exe --port 6380 --save "" --appendonly no`。

启动后健康检查：`GET http://localhost:8080/api/health`。

说明：

- 当前 main 的用户接口链仍是过渡态：`/api/auth/me`、`/api/projects` 已要求 JWT，其余业务接口尚未强制 JWT；联调时按 §3.8 流程先 register→login 取 Bearer，再创建/使用 project。
- `observations` 走服务链：只带 `X-Service-Token`，不带 `X-Project-Id`、不带 `Authorization`。`SERVICE_TOKEN_PROJECT_ID` 必须等于 Profile 的项目，否则 403 `project-mismatch`。
- `SERVICE_TOKEN_PROJECT_ID` 必须是真实的 `projects.id`（UUID），不能用占位 UUID 或空值，否则所有 observations 返回 403 `project-mismatch`；scope (a) 是「服务令牌绑定单项目」，多项目时其他项目的 observations 一律拒（Week 3 回看）。实际部署的 `deploy/.env` 由胡梅填写（2026-12-16 确认），仓库只保留 `.env.example` 说明；占位值不要用于联调。
- 对象存储默认根目录 `./data/objects`；Profile 密文对象 key 为单段 `profile-<profileId>-v<version>.enc`，`profile.profile_ref` 仍保持契约格式 `prf_<profileId>@v<version>`，不存放对象 key。
- 前端统一会话（2026-12-19）：先在 `/login` 登录（或注册后登录），在 `/settings` 创建/选择项目后进入 `/profiles`、`/evaluation`；不要再使用旧的 `?projectId=...` 或 `m6.*` 本地键。未登录访问受保护页面会跳 `/login?redirect=...`，登录后回到目标页。

## 2. 自动化测试结果

### 2.1 服务端全量

命令：

```powershell
.\mvnw.cmd -q -pl apps/server "-DargLine=-Djdk.attach.allowAttachSelf=true" test
```

结果（同步 main `d136d1c` 后）：**25 个测试套件、147 tests、0 failures、0 errors、0 skipped**（退出码 0；包含 M2 合并后新增的 StorageRef/Session 测试）。

新增/相关用例：

- `ProfileC5ControllerTest`：12 tests（C5 四个新接口的成功/错误/跨项目/删除/幂等/状态流转）
- `ProfileObservationConcurrencyTest`：1 test（并发提交同一 `(runId, profileVersion, stepIndex)`，一个 `stored=true`、一个 `stored=false` 的重放 202）
- `ProfileObservationServiceTest`：2 tests（唯一约束冲突后重放、正常写入并更新状态）
- `RedisProfileRefBackendTest`：4 tests（Redis key/JSON/TTL 兼容、`isRefUsable`、Redis 异常不静默降级、memory 模式）
- 既有 `ProfileControllerTest` 4 tests、`ProfileRepositoryTest` 1 test、C6 `EvalControllerTest`/`EvalServiceTest`/`EvalRepositoryTest` 等均通过

> 说明：`ProfileObservationConcurrencyTest` 在 H2 上实际触发了 `SQL Error: 23505` 唯一索引冲突（`UQ_PROFILE_OBSERVATION_RUN_VERSION_STEP_INDEX_2`），由 `ProfileObservationService` 捕获后在新事务中按幂等重放，返回 202 + `stored=false`。

### 2.2 前端/契约

- `npm run check`：已通过（`npm run gen:types` 重新生成 `packages/contracts/src/types.ts` 后）；契约 6 契约 / 53 操作 / 94 schema / 34 错误码
- 2026-12-19 统一会话改造后重新 `npm run check`：通过（契约 6 契约 / 53 操作 / 94 schema / 34 错误码；`vue-tsc` + `vite build` 成功，仅保留既有 chunk 体积提示）；本次改了 `apps/web/src/views/M6/api.ts`、`ProfilesPage.vue`、`EvaluationPage.vue`
- 2026-12-19 补充 C5 前端 4 个入口（详情/更新登录态/验证/加载）后再次 `npm run check`：通过（需将 TMP/TEMP 指向工作区 `.tmp/esbuild`，否则本机 esbuild 报 Access denied）

### 2.3 真实环境联调结果（2026-12-16）

环境：Windows；从 main `ba35a3b` 重新构建 `apps/server/target/server-0.1.0-SNAPSHOT.jar`；默认 H2 内存库；本地便携 Redis 5.0.14.1 监听 **6380**；server 以 `--app.profile.ref-store=redis` 启动。证据文件：

- C5 load→redeem：`m6/repo/evidence/week2/load-redeem-redis-e2e.json`
- C6 评测端到端：`m6/repo/evidence/week2/c6-eval-e2e.json`

**C5：真实 Redis 6380 的 load → redeem（200 成功）**

- `POST /api/auth/register`、`POST /api/auth/login` 取 token；`POST /api/projects` 创建项目（示例 project `452ad2ef-60f4-4477-a664-ffee25a7a8cd`）。
- `POST /api/profiles` 创建 Profile（`prof_f9681bc8147e40429124f13290683d99`，version=1）。
- `PUT /api/profiles/{id}/storage-ref`：`storageStateCipher` 为 `{"cookies":[]}` 的 base64、`keyVersion=1`、`expectedVersion=1`、`sha256` 为解码后字节小写 hex；返回 200，version=2、status=`UNVERIFIED`。
- `POST /api/profiles/load`（`purpose=verify`，sessionId `sess_e2e_...`）：HTTP 200，返回 `storageRef=srf_ded299f7adbf368af94ca76326b24d78`。
- `POST /api/storage-refs/redeem`（只带 `X-Service-Token`）：HTTP 200，返回 6 字段 `profileId / profileVersion / storageStateCipher / keyVersion / sha256 / redeemedAt`，其中密文、keyVersion、sha256 与 PUT 时一致。
- 同一 `storageRef` 再次 redeem：HTTP 410 `storage-ref-consumed`（`error.type=urn:minibrowser:error:storage-ref-consumed`）。
- Redis 实际写入 `m2:ref:srf_ded299f7adbf368af94ca76326b24d78` 和 `m2:ref:...:used`，两条 TTL 均剩余 **600 秒**。

**C6：评测端到端（mock runner）**

- `POST /api/eval/runs`：HTTP 201，`runId=run_c647ffe5e9254d51aa9f5b4539e000a7`，`totalTasks=20`。
- 轮询 `GET /api/eval/runs/{runId}`：一次轮询即 `SUCCEEDED`，`finishedTasks=20/20`。
- `GET /tasks`：20 条任务结果；`GET /report`：HTTP 200，`invalidTasks=2`、`effectiveTasks=18`、`successRate=0.7777777777777778`（14/18）、`totalCost=0.09956`、`costPerTask=0.005531`；`failureDistribution`：`NONE=14`、`MODEL_ACTION_ERROR=2`、`TIMEOUT=2`、`LOGIN_REQUIRED=2`；`p50LatencyMs=1600`、`p95LatencyMs=2600`。已按任务列表逐项复算：successRate、invalidTasks、effectiveTasks、totalCost 与报告一致（costPerTask 按报告保留 6 位小数）。
- 终态后调用 `POST /api/eval/runs/{runId}/cancel`：HTTP 409 `eval-run-state-conflict`。

### 2.4 前端页面验收（2026-12-16）

环境：Vite dev server `http://localhost:5173` + 本机 server `http://localhost:8080`（H2 内存库）；通过真实浏览器页面操作，使用 M1 创建的项目 `e13ce654-a178-46ed-b81b-8bf269d46be4`。证据文件：`m6/repo/evidence/week2/frontend-ui-e2e.json`。

**Profile 页面**

- 打开 `/profiles?projectId=<项目 ID>`：页面加载 200，项目 ID 自动填入，初始显示“暂无 Profile”。
- 点击“新建 Profile”，填写名称 `UI验收-Profile`、站点 `example.com`，提交后列表出现一条记录：状态“未验证”、版本 `v1`、`profileRef=prf_prof_a36e5120f18440b8ac8ad3ff71a90587@v1`。截图：`m6/repo/evidence/week2/frontend-profiles-created.png`。
- 点击“删除”并确认，提示“已删除”，列表回到“暂无 Profile”。截图：`m6/repo/evidence/week2/frontend-profiles-deleted.png`。

**评测页面**

- 打开 `/evaluation?projectId=<项目 ID>`：初始显示“暂无评测批次”。
- 点击“新建评测”，使用默认值（`miniwob_v1` / `subset_miniwob_20` / `mock-v1` / `prompt-v1` / `dev` / `maxSteps=20`）点击“创建并运行”。
- 批次自动进入详情并显示报告。列表行/弹窗显示：runId `run_c73040dbc62b493ab959744d2cefcc3c`，状态“已成功”，进度 `20 / 20`；报告区显示成功数/有效任务 `14 / 18`、成功率 `77.78%`、无效任务 `2`、总成本 `0.099560`、单任务成本 `0.005531`、P50/P95 `1600 / 2600`。截图：`m6/repo/evidence/week2/frontend-evaluation-list.png`（列表）与 `m6/repo/evidence/week2/frontend-evaluation-report.png`（报告）。
- 终态批次的“取消”按钮为禁用状态；页面上的取消操作遵循“只允许 QUEUED/RUNNING”的规则。

说明：本次验收覆盖 `/profiles` 的列表/新建/删除与 `/evaluation` 的列表/新建/详情/报告；登录态相关的页面入口（`/profiles/:profileId/login`）尚未实现，未纳入本次验收。前端本轮未改业务代码，仅做运行验证并补充证据。

### 2.5 接入 M1 统一登录会话后的前端 UI 验收（2026-12-19）

环境：基线 main `c86c969`；后端 `apps/server/target/server-0.1.0-SNAPSHOT.jar`（8080，H2 内存库，`--app.profile.ref-store=memory`）+ Vite dev `http://127.0.0.1:5173`；通过真实浏览器 UI 注册并登录账号 `m6session_20261219_0009@example.com`，在 `/settings` 创建项目 `M6 Week2联调项目`（项目 ID `a8f87c5b-6cf4-4d74-b6af-088726e15c36`）。证据文件：`m6/repo/evidence/week2/frontend-ui-e2e-login.json`。

- 未登录访问 `/profiles` → 跳转 `/login?redirect=/profiles`；登录后自动回到目标页。统一会话只保留 `mb.token` / `mb.projectId`，清除旧 `m6.*` 键后页面功能正常。
- `/profiles` 页面显示“当前项目”与“项目设置”按钮，无手工项目 ID 输入框；新建 Profile `登录守卫验收-Profile`（站点 example.com）显示：状态“未验证”、版本 `v1`、`profileRef=prf_prof_4b6eaa78de204d7389ce46f9f8d3ea99@v1`。截图 `m6/repo/evidence/week2/frontend-profiles-login-created.png`；删除后回到“暂无 Profile”，截图 `m6/repo/evidence/week2/frontend-profiles-login-deleted.png`。
- `/evaluation` 页面无手工项目 ID 输入框；使用默认值新建并运行批次 `run_a2b55a2e5587471fb3db6c5979764c15`，状态“已成功”、进度 `20 / 20`；报告显示成功数/有效任务 `14 / 18`、成功率 `77.78%`、无效任务 `2`、总成本 `0.099560`、单任务成本 `0.005531`、P50/P95 `1600 / 2600`；终态“取消”按钮禁用。截图 `m6/repo/evidence/week2/frontend-evaluation-list-login.png`（列表）和 `m6/repo/evidence/week2/frontend-evaluation-report-login.png`（详情/报告）。
- 在 `/evaluation` 按 F5 刷新：仍保持登录、项目 ID 与批次记录；退出登录后访问 `/profiles` 再次跳转登录页，重新登录后回到 `/profiles`，项目 ID 保留。
- 本次验收使用 H2 内存库与 memory ref-store（重启销毁数据）；真实 Redis 6380 的 load→redeem 与 C6 端到端证据见 §2.3。

### 2.6 C5 前端四个入口补齐验收（2026-12-19）

环境：基线 main `c86c969`；本地 server `http://127.0.0.1:8080`（H2 内存库、`--app.profile.ref-store=memory`）+ Vite `http://127.0.0.1:5173`；真实浏览器 UI 注册并登录账号 `m6c5ui_20261219_1508@example.com`，在 `/settings` 创建项目 `M6 C5入口验收项目`（项目 ID `458d7869-a91f-41a4-baea-49497155e0c3`）。证据文件：`m6/repo/evidence/week2/frontend-profiles-c5-entries.json`。

- 入口补齐：`ProfilesPage` 操作列新增“详情”“验证/重新验证”“加载”“更新登录态”四个入口；对应 `apps/web/src/views/M6/api.ts` 中 `getProfile`、`verifyProfile`、`loadProfile`、`updateStorageRef`。
- 详情：点击“详情”调用 `GET /api/profiles/{profileId}`，弹窗展示名称、状态、站点、版本/keyVersion、profileId、profileRef、最近验证、最近使用、创建/更新/保留截止时间。截图 `m6/repo/evidence/week2/frontend-profiles-c5-detail.png`。
- 更新登录态：弹窗输入 `storageStateCipher=eyJjb29raWVzIjpbXX0=`（`{"cookies":[]}` 的 base64），页面用 WebCrypto 自动算得 `sha256=0f490e818e16b4db4e58034daa7e9d60b69cbfbb7cc0ff100511f81f56c8ce47`；提交 `keyVersion=1`、`expectedVersion=1` 后保存成功，列表刷新为 `v2`、状态“未验证”、profileRef `prf_prof_e15a8f5c49a14a4195fa6a716bb8c6f7@v2`。截图 `m6/repo/evidence/week2/frontend-profiles-c5-storage.png`。
- 验证：点击“验证”成功，toast 显示 `验证（占位）完成：已登录，Profile 状态：有效。当前仅检查密文是否存在，不代表真实登录态探测。`；列表状态变为“有效”，按钮文案变为“重新验证（占位）”，tooltip 明确占位；一期为密文存在性判定，真实登录态探测 TODO 保留（见 §3.5）。
- 加载：在 VALID 状态点击“加载”，弹窗默认 `purpose=run`、可换 `sessionId`；点“加载（签发）”成功 toast `storageRef 已签发`，界面只显示 `profileId / profileVersion=2 / status=有效 / expiresAt=2026/12/19 15:19:23`，并明确提示“按契约不回显、不落前端存储”。实现主动忽略响应中的 `storageRef`，不将其写入 URL、日志、事件或浏览器存储（契约 §5.2/R3；consumers 为 M2/worker）。截图 `m6/repo/evidence/week2/frontend-profiles-c5-load.png`。
- 列表状态“有效”与 5 个操作按钮的总览截图：`m6/repo/evidence/week2/frontend-profiles-c5-entries.png`。
- 本次运行使用 H2 内存库与 memory ref-store（重启后数据清空）；真实 Redis 的 load→redeem 证据仍见 §2.3。

### 2.7 C5 load/verify 校验修复验收（2026-12-19，PR #51 复检）

环境：同上（H2 内存库 + `--app.profile.ref-store=memory` + Vite `http://127.0.0.1:5173`），项目 `458d7869-a91f-41a4-baea-49497155e0c3`；证据文件：`m6/repo/evidence/week2/frontend-profiles-c5-fixes.json`。

- 无密文 load：新建 `C5无密文验收-Profile`（v1、状态 UNVERIFIED、从未上传密文），点击“加载”并提交 `purpose=verify` 后，后端返回 409 `profile-login-required`，页面提示“Profile 当前版本尚未上传登录态密文，需要先更新登录态”；不再签发指向空对象的假 `storageRef`。截图 `m6/repo/evidence/week2/frontend-profiles-c5-load-nocipher-error.png`。
- verify 占位标注：密文上传并验证进入 VALID 后，列表按钮显示“重新验证（占位）”，tooltip 与 toast 均说明“当前仅检查密文是否存在，不代表真实登录态探测”；单测断言 verify 后 `lastUsedAt` 保持 null、`lastVerifiedAt` 非空。截图 `m6/repo/evidence/week2/frontend-profiles-c5-verify-placeholder.png`。
- 失效态加载禁用：用服务令牌向 `POST /api/profiles/{profileId}/observations` 上报 `profileVersion=2, result=LOGIN_REQUIRED`（200、`stored=true`、`profileStatus=EXPIRED`）后刷新列表，“加载”按钮禁用，悬停提示“登录态已失效，请先点击「更新登录态」”；前端不再允许直接触发 load。截图 `m6/repo/evidence/week2/frontend-profiles-c5-expired-load-disabled.png`。
- 自动化复检：`ProfileC5ControllerTest` 定向 12/12；服务端全量 25 suites / 147 tests，0 failures / 0 errors / 0 skipped；`npm run check` 通过（contracts 6/53/94/34 + vue-tsc + vite build）。

## 3. C5 接口调用清单

以下示例使用 `curl`（Windows PowerShell 请用 `curl.exe`）：

```bash
BASE=http://localhost:8080/api
P=<真实 projects.id>
TOKEN=<与 worker 一致的服务令牌>
```

### 3.1 创建 Profile

```bash
curl -s -X POST "$BASE/profiles" \
  -H "X-Project-Id: $P" \
  -H "Content-Type: application/json" \
  -d '{"name":"self-test-1","site":"https://example.com"}'
```

预期：201，返回 `profileId`（`prof_` 开头）、`profileRef`（`prf_<profileId>@v1`）、`status=UNVERIFIED`、`currentVersion=1`、`keyVersion=1`。

记下：

```bash
PROFILE_ID=返回的 profileId
PROFILE_REF=返回的 profileRef
```

### 3.2 列表 / 详情 / 删除

```bash
curl -s "$BASE/profiles" -H "X-Project-Id: $P"
curl -s "$BASE/profiles/$PROFILE_ID" -H "X-Project-Id: $P"
curl -i -X DELETE "$BASE/profiles/$PROFILE_ID" -H "X-Project-Id: $P"
```

预期：列表 200；详情 200；删除 204。删除后再 GET 预期 410 `profile-deleted`，同名可重新创建。重复创建同名未删除 Profile 预期 400 `invalid-argument`。

### 3.3 PUT storage-ref（密文唯一写入口）

示例密文：`{"cookies":[]}` 的 UTF-8 字节。

```bash
CIPHER='eyJjb29raWVzIjpbXX0='
SHA='0f490e818e16b4db4e58034daa7e9d60b69cbfbb7cc0ff100511f81f56c8ce47'

curl -s -X PUT "$BASE/profiles/$PROFILE_ID/storage-ref" \
  -H "X-Project-Id: $P" \
  -H "Content-Type: application/json" \
  -d "{\"storageStateCipher\":\"$CIPHER\",\"keyVersion\":1,\"expectedVersion\":1,\"sha256\":\"$SHA\"}"
```

预期：200，返回 ProfileMeta，`currentVersion=2`、`profileRef=prf_<profileId>@v2`、`status=UNVERIFIED`；本地对象目录出现 `profile-<profileId>-v2.enc`。

错误样例：

- `expectedVersion` 不等于当前版本 → 409 `profile-version-conflict`（响应附带 `profileId/currentVersion/profileStatus`）
- `storageStateCipher` 不是有效 base64、sha256 与解码后字节不一致、`keyVersion` 未登记 → 422 `profile-storage-invalid`
- 请求体带未登记字段 → 400 `invalid-argument`

### 3.4 POST /profiles/load（验证用 ref）

`UNVERIFIED` 只允许 `purpose=verify`（因为 `run` 需要先通过验证）；且当前版本必须有已上传的密文对象。刚创建、从未上传密文的 UNVERIFIED Profile 即使 `purpose=verify` 也会返回 409 `profile-login-required`（消息“Profile 当前版本尚未上传登录态密文，需要先更新登录态”），避免签发假 ref 到 worker 兑换时才失败。

```bash
curl -i -X POST "$BASE/profiles/load" \
  -H "X-Project-Id: $P" \
  -H "Content-Type: application/json" \
  -d "{\"profileRef\":\"${PROFILE_REF/@v1/@v2}\",\"sessionId\":\"self-test-verify-1\",\"purpose\":\"verify\"}"
```

预期（当前版本密文存在时）：200，响应头 `Cache-Control: no-store`，响应体 `storageRef=srf_<32 位小写 hex>`、`expiresAt`（600 秒 TTL）、`status=UNVERIFIED`。

验证幂等/状态：

- 同一 `(sessionId, profileRef, purpose)` 在 ref 仍有效时重复调用 → 复用同一个 `storageRef`
- 同一 `sessionId` 的 verify ref 已被消费或过期后再次 load → 409 `profile-not-verified`
- 换 `sessionId` 可重新签发
- `UNVERIFIED` 调 `purpose=run` → 409 `profile-not-verified`
- Profile 当前版本与 ref 不一致 → 409 `profile-version-conflict`
- 删除后 load → 410 `profile-deleted`

### 3.5 POST verify

```bash
curl -s -X POST "$BASE/profiles/$PROFILE_ID/verify" \
  -H "X-Project-Id: $P"
```

预期（当前一期口径）：对象存储中当前版本密文可读 → 200，`result=LOGGED_IN`、`profileStatus=VALID`；密文不可读且状态为 UNVERIFIED → `UNKNOWN`；其余 → `LOGIN_REQUIRED`/`EXPIRED`。

> **已知缺口（周报必须注明）**：当前 verify 是“检查当前版本密文是否存在”的确定性实现，不代表浏览器真实登录态已被验证；上传密文即可进入 VALID/run。代码中已留 `TODO(M6-C5)`，待 M2/M3 验证会话落地后接入真实探测结果。

> **Week3 更新（2026-12-23）**：verify 已接入真实探测——`ProfileVerifier` 读快照后由 `M2ProfileProbe` 创建一次性 M2 会话（UNVERIFIED 用 `purpose=verify`，VALID 重新验证用 `purpose=run`），导航站点并轮询 observe，按密码框/登录路径/退出文案等信号判定 `LOGGED_IN`/`LOGIN_REQUIRED`/`UNKNOWN`，最后带版本校验写回（旧的探测结果不覆盖新版本，UNKNOWN 不改状态、不刷新 `lastVerifiedAt`）。探测页面在 12 秒内未稳定一律返回 UNKNOWN；仍是启发式，公开首页/错误页可能误判为已登录，真实 worker 浏览器 E2E 尚未在现场跑过。

### 3.6 POST /profiles/load（run 用 ref，验证完成后）

```bash
curl -i -X POST "$BASE/profiles/load" \
  -H "X-Project-Id: $P" \
  -H "Content-Type: application/json" \
  -d "{\"profileRef\":\"${PROFILE_REF/@v1/@v2}\",\"sessionId\":\"self-test-run-1\",\"purpose\":\"run\"}"
```

预期：200，`storageRef=srf_...`、`status=VALID`、`Cache-Control: no-store`。同一 session 有效期内复用 ref；ref 被消费/过期后，同一 session 再次 load 会签发新 ref（`run` 的幂等键是 `(sessionId, profileRef, purpose)`）。

### 3.7 POST observations（M3 上报，服务间）

```bash
curl -i -X POST "$BASE/profiles/$PROFILE_ID/observations" \
  -H "X-Service-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"profileVersion":2,"result":"LOGGED_IN","runId":"run_self_test_1","stepIndex":0,"observedAt":1765800000000}'
```

预期：

- 首次（当前版本）：200，`stored=true`、`profileStatus=VALID`（`LOGGED_IN`）或 `EXPIRED`（`LOGIN_REQUIRED`）；记录写入，状态按当前版本规则更新
- 同一 `(runId, profileVersion, stepIndex)` 重放：202，`stored=false`，不重复写、不改状态
- `profileVersion` 不是当前版本：只记录事件，不改 Profile 状态，`stored=false`（200，不重试）
- `result=UNKNOWN`：只记录，不改状态
- 服务令牌绑定的项目与 Profile 所属项目不一致：403 `project-mismatch`（旧版本上报本身仍是 200 + `stored=false`，只记录、不改状态）
- 请求体缺字段、多字段、字段类型不对 → 400 `invalid-argument`
- Profile 不存在 → 404；已删除 → 410
- 请求体只允许 5 个字段：`profileVersion`、`result`（`LOGGED_IN|LOGIN_REQUIRED|UNKNOWN`）、`runId`、`stepIndex`、`observedAt`（UTC epoch ms），不带 `projectId`

> 备注：唯一约束冲突的并发重放在 `ProfileObservationService` 中用新事务重放吸收，已由并发测试覆盖。

### 3.8 load → redeem 联调（M2 已合入 main）

> **实现口径（胡梅 2026-12-16 核对）**：`load` 当前还没有调用 M2 的 `StorageRefService.issue()`，而是由 `ProfileStorageService.issueRef()` 生成 `srf_` + 32 位小写 hex 后调用 `refBackend.putRef(...)`；M2 的 `StorageRefService.issue() → RedisStorageRefStore.put()` 也写 `m2:ref:<ref>`，JSON 字段同为 `{profileId, profileVersion, keyVersion}`，TTL 600 秒。两边是 **两个实现、一套格式**，key 与字段名一致、互通不冲突；目前生产路径只有 `load` 签发（M2 的 issue 只在 `StorageRefRedeemTest` 中调用），会话创建接上后会成为第二个真实写入点。统一入口是待办：胡梅下次动 M2 时把 `load` 收口到 `StorageRefService.issue()`；现在按 `putRef` 使用即可。`ProfileStorageService` 的 `objectKey` 与 M2 `ProfileCipherStore.keyOf` 同构（`profile-<profileId>-v<version>.enc`），密文读写暂未改走 `ProfileCipherStore`。

> **验证状态更新（2026-12-16 晚）**：当日白天胡梅确认本机没有 Redis 时先按“逻辑已验证、环境未验证”记录；当晚已在本机补起 Redis 6380 并按下面顺序跑通 load→redeem，结果见 §2.3 与 §5（真实 Redis 环境已验证通过）。

Redis 与 server（胡梅环境；先在 6380 起 Redis）：

```bash
redis-server --port 6380 --save "" --appendonly no
# 胡梅机器上的路径示例：
# /d/Apps/Redis-x64-5.0.14.1/redis-server.exe --port 6380 --save "" --appendonly no
```

```bash
SERVICE_TOKEN=<令牌> SERVICE_TOKEN_PROJECT_ID=<真实项目id> \
REDIS_HOST=localhost REDIS_PORT=6380 \
java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar
```

load→redeem 顺序（胡梅 10/10 跑通）：

1. `POST /api/auth/register` → `POST /api/auth/login` 取 token
2. `POST /api/projects`（`Authorization: Bearer <token>`）→ 拿 `id`，即 `SERVICE_TOKEN_PROJECT_ID`；也可 `psql -U minibrowser -d minibrowser -c 'SELECT id FROM projects LIMIT 1'`
3. `POST /api/profiles`（`X-Project-Id: <projectId>`）→ `profileId`、`currentVersion=1`
4. `PUT /api/profiles/{id}/storage-ref` body `{"storageStateCipher":"<字节的 base64>","keyVersion":1,"expectedVersion":1,"sha256":"<字节的小写 hex>"}` → 版本变为 2、状态 `UNVERIFIED`（sha256 服务端重算，不一致 422）
5. `POST /api/profiles/load` body `{"profileRef":"prf_<profileId>@v2","sessionId":"sess_x","purpose":"verify"}` → 拿 `storageRef`
6. `POST /api/storage-refs/redeem` body `{"storageRef":"..."}`，头 `X-Service-Token`（不是 `Authorization`、不带 `Bearer`）

预期 redeem 200 返回 6 个字段：`profileId`、`profileVersion`、`storageStateCipher`、`keyVersion`、`sha256`、`redeemedAt`；同一 ref 第二次调用 410 `storage-ref-consumed`；过期 410；TTL 600 秒；必须与 load 使用同一个 Redis/同一个端口（否则表现为刚签的 ref 返回 410 `storage-ref-expired`）。

## 4. C6 接口调用清单

统一请求头：

```bash
H=(-H "X-Project-Id: $P" -H "Content-Type: application/json")
```

### 4.1 创建评测批次

```bash
curl -s -X POST "$BASE/eval/runs" \
  -H "X-Project-Id: $P" \
  -H "Content-Type: application/json" \
  -d '{"tasksetVersion":"v1","subsetId":"miniwob-core","modelVersion":"mock-1","promptVersion":"p1","mode":"dev"}'
```

预期：201，返回 `runId`（`run_...`）、`status=QUEUED`、`totalTasks` 等；服务异步调度 mock runner。可选字段：`maxSteps`、`maxBudget`、`taskIds`（数组）、`profileId`+`profileVersion`（必须成对，版本不存在/不可用 → 400 `profile-version-invalid`）、`source`（只允许 `EVAL`，默认 EVAL）。可选字段不允许显式 null。

### 4.2 列表 / 详情 / 任务 / 报告 / 取消

```bash
curl -s "$BASE/eval/runs" -H "X-Project-Id: $P"
curl -s "$BASE/eval/runs/$RUN_ID" -H "X-Project-Id: $P"
curl -s "$BASE/eval/runs/$RUN_ID/tasks" -H "X-Project-Id: $P"
curl -s "$BASE/eval/runs/$RUN_ID/report" -H "X-Project-Id: $P"
curl -i -X POST "$BASE/eval/runs/$RUN_ID/cancel" -H "X-Project-Id: $P"
```

预期：

- 列表/详情/任务 200；批次跨项目 403 `project-mismatch`，不存在 404 `eval-run-not-found`
- 报告只允许终态（SUCCEEDED/FAILED/CANCELLED）；非终态 → 409 `eval-run-not-finished`
- 取消只允许 QUEUED/RUNNING；已终态 → 409 `eval-run-state-conflict`
- 报告口径：`invalidTasks` 只统计 `failureCategory=LOGIN_REQUIRED` 的已完成任务；`successRate` 分母为 `finishedTasks-invalidTasks`（为 0 时 0）；`failureDistribution` 按 failureCategory 分组；成本单位 CNY
- 单任务失败不会把批次整体置 FAILED；批次失败只表示执行级失败（contract 约定）

## 5. 对照设计清单的自测结论

| 清单项 | 结论 |
|---|---|
| C5 同名重复 400、删除后同名可建 | 已覆盖 |
| 两个并发 PUT 同 expectedVersion 只有一个成功 | CAS 逻辑已实现，控制器测试覆盖旧版本 409；未单独压并发 PUT |
| UNVERIFIED 的 run 拒绝、verify 只签一次、换 session 可重试 | 已覆盖 |
| storageRef 二次兑换 410、过期 410、跨项目 403 | 已验证：2026-12-16 真实 Redis 6380 load→redeem 200（密文/keyVersion/sha256 一致），同 ref 二次兑换 410，TTL 600 秒；证据 `m6/repo/evidence/week2/load-redeem-redis-e2e.json`（§2.3） |
| 墓碑删除后 GET 410、30 天重删 204 | 已实现/已覆盖（删除后 GET 410） |
| observations 并发唯一冲突幂等重放 202 | 本轮修复并测试通过 |
| C6 状态/报告/成本口径 | EvalControllerTest/EvalServiceTest 覆盖并通过；2026-12-16 真实服务端到端验证（20 任务、报告逐项复算一致），证据 `m6/repo/evidence/week2/c6-eval-e2e.json`（§2.3） |
| 前端接入 M1 统一登录会话（2026-12-19） | 已通过真实浏览器验证：未登录守卫、项目会话、Profile 创建/删除、评测创建/详情/报告、刷新保持、退出重登；证据 `m6/repo/evidence/week2/frontend-ui-e2e-login.json`（§2.5） |
| C5 前端 4 个入口（详情/更新登录态/验证/加载，2026-12-19） | 已通过真实浏览器验证；load 弹窗按契约不回显、不落前端存储；证据 `m6/repo/evidence/week2/frontend-profiles-c5-entries.json`（§2.6） |
| C5 load/verify 校验修复（2026-12-19，PR #51 复检） | 已通过真实浏览器 + 单测：无密文 load 409 `profile-login-required`；verify 按钮标注占位且不写 `lastUsedAt`；EXPIRED/LOGGED_OUT 的“加载”按钮禁用；证据 `m6/repo/evidence/week2/frontend-profiles-c5-fixes.json`（§2.7） |
| 服务端全量测试（清单原写 69 tests） | 当前 147 tests 全绿（含 M2 合并后新增） |

## 6. 待办 / 风险

1. **M2 ref 收口（待办，胡梅下次动 M2 时处理）**：`load` 目前仍用 M6 自己的 `issueRef`/`objectKey`，未调用 `StorageRefService.issue()`/`ProfileCipherStore`；两边 ref key、JSON 字段与 TTL 一致，密文 key 同构（见 §3.8）。现阶段按 `putRef` 使用，不需等；真实 Redis 6380 联调已于 2026-12-16 完成并通过（§2.3），后续由胡梅在 M2 收口 load 到 `StorageRefService.issue()`。
2. **verify 真实探测（2026-12-23 已接入）**：改为临时 M2 会话真实导航站点探测登录态，见 §3.5 的 Week3 更新；剩真实 worker 浏览器 E2E 与误判边界验收。
3. **observations 项目作用域**：当前通过配置 `SERVICE_TOKEN_PROJECT_ID` 单项目绑定实现；M1 的 project scope claim 落地后由 M1 统一解析，再把 403 判断移到 M1 或使用 claim 属性。
4. **前端**：`/profiles` 已具备列表/新建/删除 + 详情/更新登录态/验证/加载 4 个 C5 入口（2026-12-19 验收，§2.6）；独立的 `/profiles/:profileId/login` 验收入口页面尚未实现，等 M2 login-load 联调后再补。
5. **唯一冲突并发**：修复已覆盖同一进程内并发；若未来 M3 多实例并发写同一 key，仍依赖数据库唯一约束 + 重放逻辑，行为一致。
6. observations 并发幂等修复已提交 `c624a86` 并推送到 `feature/v0.1/huxuanqi`；全量测试已重跑通过。后续如再改代码，按仓库门禁重新跑全量测试和 `npm run check`。
7. **M3 现状（2026-12-20 复核）**：main `f27274c` 上 M3 代码已落地，包含 `HttpObservationReporter`（调 `/profiles/{profileId}/observations`）、`HttpProfileClient`（查 Profile）和 M3 前端页面；但 M6 尚未实际跑通真实 M3 端到端链路，Week3 需要和 M3 确认联调环境（`SERVICE_TOKEN`、`SERVICE_TOKEN_PROJECT_ID`、Redis 6380）后补 observations 真实上报联调。C6 评测不接主链，已验证的是 mock runner；verify 真实登录态探测已于 2026-12-23 接入临时 M2 会话（§3.5）。
8. **PR #48**：已合入 main `ba35a3b`（修复 PR #47 漏生成的前端 `types.ts`，并整理两份 `.env.example` 的 `SERVICE_TOKEN_PROJECT_ID` 说明）；胡梅已确认 #45 正文中文正常、#48 由她合并。
9. **C6 真实端到端**：2026-12-16 以 `mock` runner 跑通创建→终态→任务→报告→取消 409；报告口径与任务结果逐项复算一致；原始响应见 `m6/repo/evidence/week2/c6-eval-e2e.json`，结论已写入 §2.3。
10. **统一会话 UI 改造（2026-12-19）**：`/profiles`、`/evaluation` 已改为读取 M1 统一会话，旧项目 ID 输入与旧本地键已移除；验收见 §2.5 与 `m6/repo/evidence/week2/frontend-ui-e2e-login.json`。
