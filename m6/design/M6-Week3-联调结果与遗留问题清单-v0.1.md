# M6 Week3 联调结果与遗留问题清单（v0.1）

- 日期：2026-12-25 初稿；2026-12-26 更新（补登录页 PR #67、visibleText PR #65、UNKNOWN 兜底 `fe6698e` 与最新回归）
- 归属：M6（Profile 与登录态存储）
- 相关：PR #62（`c7c06a2`）、PR #64（`9422113`）、PR #65（`3053436`，`ecfab04`）、PR #67（`901e977`，`e026e15` + `aecedc4`）、`fe6698e`（verify 兜底 UNKNOWN）；最新 main `8980a78`；2026-12-23 本机隔离联调交接单

## 1. 结论口径

**12-23 本机隔离联调通过；团队共享环境尚未复测，登录页四步流程也尚未在真实浏览器环境完成端到端验证。**

2026-12-23 晚，M3（朱涛）使用真实 Java Server、真实 M2 Browser Worker、无头 Chrome、M6 Profile 模块（PR #62 / `58d1be2` 的 verify 探测）与真实 M3 观测上报 HTTP 客户端完成隔离联调。数据为独立 H2，页面为本机测试站，登录态由测试页模拟，模型决策由脚本提供；没有使用团队账号、团队数据库、团队 Redis 或真实模型。该结论不能写成“团队环境已验证”。

2026-12-26 补充状态：
- `fe6698e` 已把 verify `judge()` 兜底从“有标题/节点/正文即已登录”改为 `UNKNOWN`。M2 侧（胡梅）已用真机验证：`example.com` 返回 `UNKNOWN` 且 Profile 状态与 `lastVerifiedAt` 不变，bilibili 登录页仍返回 `LOGIN_REQUIRED`；这属于 M2 的验证记录，**不等于** M6 登录页或 Profile 复用已完成团队/真实站点验证。
- M6 拍板 UNKNOWN 落库口径为 **A：不改状态、不刷新 `lastVerifiedAt`**，因此 `example.com` 这类公开页验证后新 Profile 会停在 `UNVERIFIED`；M3 只认 `VALID`，提交任务会进入 `waiting_config`（`profile-login-required`）。演示必须换成真实登录的站点。
- 登录页四步流程已合并（PR #67），但当前只有 `npm run check` 类型/构建检查通过，没有自动化浏览器端到端验证，也没有团队环境实测。

## 2. 本机隔离联调结果明细

| 场景 | runId | 终态 / 步数 | M6 `profile_observation` |
|---|---|---|---|
| 有效时已启动的正常任务 | `26eb0cc0-bd52-4563-9781-54fa1aa15366` | `SUCCEEDED`，2 步 | **0 条** |
| 排队期间 Profile 失效的任务 | `7cdad8da-ed88-408c-91b4-28346fa65be3` | `STOPPED`，`stop_reason=config`，0 步 | **1 条**：`LOGIN_REQUIRED`，`profile_version=2`，`step_index=0` |

### 2.1 正常任务

1. 联调前对测试 Profile（`prof_fc8c3e4cbba641c78bb6973aa3f7a7eb`，版本 2）执行 M6 verify，返回 `VALID`。
2. 提交绑定该 Profile 的任务，任务执行 2 步后 `SUCCEEDED`。
3. 该 run 在 `profile_observation` 表中为 0 条。

说明：当前 M3 实现只在启动校验发现 Profile 非 `VALID`/版本变化，或创建会话时 M2 返回 Profile 409/400/422 等失效信号时上报 `LOGIN_REQUIRED`（`stepIndex=0`）；正常成功任务不发送 `LOGGED_IN` 观测。因此 0 条是设计预期，不能理解为漏报，也不能宣称已验证“正常任务上报”。

### 2.2 登录失效任务

1. 测试页切到登录页后再次执行 M6 verify，返回 `LOGIN_REQUIRED`，Profile 状态被置为 `EXPIRED`。
2. 同 Profile 的另一条任务当时已在队列中（`CREATED`）；放行后在启动校验发现 Profile 非 `VALID`，写入 `run.waiting_config`（`WAITING_CONFIG`，`profile-login-required`），最终 `STOPPED`、`stop_reason=config`、执行 0 步。
3. M3 调 `POST /api/profiles/{profileId}/observations`（仅携带 `X-Service-Token`）上报；用只读 JDBC 按 runId 查询 M6 `profile_observation`，恰好 1 条：`result=LOGIN_REQUIRED`、`profile_version=2`、`step_index=0`。
4. 同 run 事件顺序：`run.created` → `run.waiting_config` → `run.finished`。

### 2.3 环境与记录局限

- 环境：M3 `8f08f3b` 临时副本 + M6 `58d1be2` 的 Profile 模块，同一 Spring Boot 实例仅本机回环；Reactor `Mini Browser Use Agent`。
- Redis：本机临时 `redis-server` 端口 **6854**；本机 `127.0.0.1:6380` 拒绝连接，Windows TCP 保留范围 6288–6387 包含 6380，临时换端口；本次未改常驻配置。
- 数据库：独立 H2；Browser：真实 M2 Worker + 无头 Chrome 159；模型：脚本替身。
- 联调时将 M3 并发数临时设为 1，以稳定构造“第一条已运行、第二条仍排队”的时序。
- 第二条任务首次脚本断言错误地期望终态为 `WAITING_CONFIG`，导致末尾断言失败；对照 `RunFinisher.markWaitingConfig` 后，对同一轮数据库数据执行更正后的只读断言，结果 `PASS`，未改业务代码。
- 原始记录未单独记录 HTTP 响应码；两份 run 只存在于本次独立 H2，团队服务器无法按上述 runId 查询。
- 覆盖：`M6 verify 判定 LOGIN_REQUIRED` → Profile 置 `EXPIRED` → `M3 启动校验发现非 VALID` → `M3 observations 上报` → `M6 profile_observation 落库` 的完整本机链路，以及正常有效任务 0 条对照。
- 未覆盖：团队共享环境真实部署、团队 PostgreSQL/Redis、真实站点登录态及真实过期/重新登录、真实模型、团队账号。

### 2.4 12-26 合入与回归状态（local main `8980a78`）

- M6 登录页（PR #67，含 `aecedc4` 修正）、visibleText（PR #65）、verify 兜底 UNKNOWN（`fe6698e`）、Week3 文档（PR #64）均已合入 main。
- 2026-12-26 在最新 main 重跑：
  - 后端 `.\mvnw.cmd test`：server **364 tests / 47 suites**，browser-worker **26 tests**，0 failures / 0 errors / 0 skipped，BUILD SUCCESS；其中 M6 profile 包 51 个用例（`M2ProfileProbeTest` 21、`ProfileC5ControllerTest` 14、`ProfileVerifierTest` 4、`ProfileObservationServiceTest` 2，另 Controller/并发/Repository/Redis 共 10）。日志：`evidence/week3/mvn-test-full-20261226.log`。
  - 前端 `npm run check`：6 契约 / 54 操作 / 95 schema / 34 错误码；vue-tsc 与 vite build 通过（1733 modules，index chunk 1,289.69 kB 既有告警）。日志：`evidence/week3/npm-check-20261226.log`。
- 这些是仓库回归与类型/构建检查，不是团队环境联调结论；登录页四步流程仍待真实 Server/Worker/Chrome 实机验证。

## 3. 正式联调前参数对齐

以下只列口径，不包含任何密钥值；令牌只在部署环境内注入和核对，不在聊天、文档、仓库或日志中传明文。**截至 2026-12-26，本清单仍未记录以下四项的实际值/团队地址，需在正式联调前给出。**

| 参数 | 当前状态 | 正式联调前需对齐 |
|---|---|---|
| `SERVICE_TOKEN` | 本机临时生成并在服务间对齐，未写入文档/日志；团队值未提供 | 部署方生成静态高熵令牌（契约形态：`mbs_` 前缀 + 32 字节随机串的 base64url，共 47 字符），注入 M3 server、M2 Worker 与提供 M6 接口的同一 server，所有参与方同值。为空时 M3 跳过上报并 warn，M2 redeem 会失败 |
| `SERVICE_TOKEN_PROJECT_ID` | 取测试 Profile 所属项目；原记录未保存项目 UUID；团队值未提供 | 设为**共享测试 Profile 所属项目**的真实项目 ID（等于 Profile 的 `project_id`），不是 Profile ID；该服务令牌只允许这一个项目。M3 的 `X-Service-Token` 请求不带 `X-Project-Id`，M6 按此绑定校验，作用域不符返回 403 `project-mismatch` |
| Redis host/port | 本机临时端口 6854；团队地址未提供 | 部署方给出共享 Redis 实际地址和端口，并从 M3/M6 所在网络确认可达；如团队约定宿主机 6380，需先确认映射、放行且 `PING` 返回 `PONG`。仓库默认 `localhost:6379` / Compose 容器内 `redis:6379` 不能直接当团队地址 |
| M6 server 地址 / `M3_CONTRACT_BASE_URL` | 本机隔离组合为同一 Spring Boot 实例；团队地址未提供 | 确认提供 M6 Profile 接口的 server 基址（**含 `/api`**），据此设置 `M3_CONTRACT_BASE_URL`（对应 `app.m3.contract-base-url`）。M3 用同一基址访问 `GET /api/profiles/{profileId}`、`POST /api/profiles/{profileId}/observations` 等；M6 侧需部署最新 main `8980a78` 或更新版本（至少含 PR #62/#65/#67 与 `fe6698e`），不要停留在 `58d1be2` |

配置位置：
- `apps/server/src/main/resources/application.yml`：`app.security.service-token`、`app.security.service-token-project-id`、`spring.data.redis`、`app.m3.contract-base-url`
- `deploy/docker-compose.yml`：server / browser-worker 的 `SERVICE_TOKEN`、server 的 `SERVICE_TOKEN_PROJECT_ID`、Redis 端口映射

## 4. 团队环境复测步骤

1. 确认团队部署包含最新 main `8980a78` 或更新版本（PR #62 verify 真实探测、#65 visibleText、#67 登录页四步流程、`fe6698e` UNKNOWN 修正），并确认 `SERVICE_TOKEN`、`SERVICE_TOKEN_PROJECT_ID`、Redis host/port、`M3_CONTRACT_BASE_URL` 与实际环境一致；只在实际环境核对令牌。
2. 用专用测试 Profile：通过 `/profiles/:profileId/login` 登录页（或等价接口）走一次“页面登录 → 导出登录态 → 保存为 Profile 新版本 → 停止会话 → verify”，确认返回 `VALID`；记录 Profile 版本号和新 runId。
3. 提交一条绑定该 Profile 的正常任务并记录新 runId；确认任务成功且 M6 侧该 run 无观测记录。
4. 用同一 Profile 构造一条尚在排队的任务；切换登录状态后执行 verify，确认返回 `LOGIN_REQUIRED` 且 Profile 变 `EXPIRED`；等待任务到终态并记录新 runId。
5. 在 M6 数据库只读查询：

```sql
SELECT run_id, profile_id, profile_version, step_index, result
FROM profile_observation
WHERE run_id IN ('<正常任务runId>', '<失效任务runId>');
```

6. 在团队 Week3 结果中写明环境、Profile ID/版本、两条新 runId、M6 查询结果、Redis 地址/端口及验证时间；真实站点登录过期/重新登录与登录页实机闭环仍单列为待验（见 R11）。

> 注意：新 Profile 初始 `UNVERIFIED`；用 `example.com` 等公开页 verify 会返回 `UNKNOWN` 且状态保持 `UNVERIFIED`，无法被任务使用，演示/联调必须使用真实登录站点。

## 5. 遗留问题清单

| 编号 | 问题 | 影响 | 状态 | 下一步 / 负责人 |
|---|---|---|---|---|
| R1 | M2 `login-load` 页面 `/profiles/:profileId/login` 与登录态写入流程 | M6 无法完成登录态写入/重新登录闭环 | **实现已合并**（PR #67 + `aecedc4`）：四步流程已接 `POST /api/sessions`、`GET /api/sessions/{id}/storage-state`、`PUT /api/profiles/{profileId}/storage-ref`；**实机未验证** | 团队/本地真实 Server+Worker+Chrome 走通“登录→导出→保存→verify→任务”并记录；当前只有类型/构建检查 |
| R2 | M6 load 仍走现有 `ProfileStorageService` 签发路径，未收口到 `StorageRefService.issue()` | profileRef/storageRef TTL 与签发入口分散 | 待办（Week4） | 先与胡梅对齐再收口；login-load 使用 profileRef、run/verify 使用 storageRef；不要此时改 M2 热路径 |
| R3 | M1 project scope / `SERVICE_TOKEN_PROJECT_ID` 归属未对齐 | 团队环境服务令牌作用域校验可能 403 `project-mismatch` | 待办 | M1（李東政）确认项目 UUID，部署方注入；不在文档写明文 |
| R4 | 团队共享环境尚未复测（四项配置待给出实际值） | 本机隔离通过不等于团队环境验证 | 待办 | M3（朱涛）/M2/M6 给出配置后按第 4 节新 runId 复测 |
| R5 | verify 判定曾仅看标题/节点，不看 `visibleText`，且无信号时假报 `LOGGED_IN` | 公开首页/错误页可能误判 `LOGGED_IN`；段落中“退出登录”文本可能漏判 | **已修复**：PR #65 加入 `visibleText` 并收紧退出词（去掉裸“退出”）；`fe6698e` 把兜底改 `UNKNOWN`（口径 A：不改状态、不刷新 `lastVerifiedAt`）；`M2ProfileProbeTest` 21 个用例通过 | 真实站点样本回归留 Week4；演示不要用 `example.com`（见 R12） |
| R6 | 跨域登录/SSO 跳转到其他域或登录子域被 allowedDomains 拦截 | verify 返回 `UNKNOWN` | verify 仍为已知边界；**登录页 PR #67 已不传 allowedDomains**，支持跨域 SSO 登录 | 登录页实机验证；verify 侧后续评估安全白名单，M6 Week4 |
| R7 | `EXPIRED`/`LOGGED_OUT` 直接返回 `LOGIN_REQUIRED`，不启动探测会话 | 使用者可能误以为重新验证了页面 | 已知行为 | 登录页对 `EXPIRED`/`LOGGED_OUT` 改用匿名会话重新登录并保存新区本；verify 探测语义不变 |
| R8 | 默认 4 个会话名额，verify 占 1 个；每次约 5–15 秒、最长等待 12 秒、最多约 30 帧观察、单次约 3MB 截图落盘 | 并发 verify 会 429 或放大存储/阻塞压力 | 已知代价 | 前端仅单行 verifyingId，无全局互斥；后续按项目/Profile 加互斥或限流，M6 Week4 |
| R9 | PR #62 正文过时（仍写 251 tests/13 probes、“未改前端代码”） | 评审记录与合并后事实不一致 | **已完成**：PR #62 正文已于 12-25 更新并归档 `evidence/week3/pr62-body-after-20261225.md` | 最新数据以本清单和 20261226 回归日志为准（server 364、worker 26） |
| R10 | 2026-12-23 两个 runId 仅存在于本机 H2，不可在团队环境复用 | 直接查团队库会查不到 | 已知局限 | 团队环境必须新 runId 复测；旧 runId 仅作本机隔离证据 |
| R11 | 真实站点登录过期/重新登录、真实模型、团队账号、登录页四步流程均未做真实环境端到端验证 | 结果外推受限，登录页只有编译/类型检查 | 待验（Week4/团队环境） | M3/M6 在团队环境按第 4 节走通登录页+真实登录态闭环，并单列过期/重新登录步骤 |
| R12 | 用 `example.com` 等公开页建 Profile 演示会卡在 `profile-login-required` | `fe6698e` 后公开页返回 `UNKNOWN`，新 Profile 保持 `UNVERIFIED`；M3 只认 `VALID`，任务进入 `waiting_config` | 已知行为（不是缺陷） | 演示/联调改用真实登录站点；如必须演示失败场景可保留该预期 |

## 6. 证据索引

- `evidence/week3/M3-M6-观测上报联调-交接-20261224.md`：朱涛交接单原件复制
- `evidence/week3/mvn-test-full-20261225.log`：main `c7c06a2` 全量回归（历史基线：server 331、worker 26）
- `evidence/week3/npm-check-20261225.log`：12-25 前端检查（历史）
- `evidence/week3/mvn-test-full-20261226.log`：main `8980a78` 全量回归（server 364、worker 26，全部通过）
- `evidence/week3/npm-check-20261226.log`：12-26 前端契约/类型/构建检查通过
- `evidence/week3/pr62-merge-20261225.json`：PR #62 合并元数据（merged=true，merge commit `c7c06a2`，head `4c0a4d2`）
- `evidence/week3/pr62-body-after-20261225.md`：PR #62 合并后正文快照
- `evidence/week3/README.md`：Week3 证据索引与口径提醒
- `m6/design/M6-Week3-开发文档-v0.1.md`：实现、判定规则、登录页流程、边界与测试说明

## 7. 对外同步摘要（可直接引用）

> **M6 Week3 当前状态（2026-12-26，main `8980a78`）**：12-23 M3↔M6 观测上报联调为朱涛本机隔离环境验证（独立 H2、Redis 6854、无头 Chrome、测试页模拟登录、脚本模型），有效 Profile v2 的 run `26eb0cc0-bd52-4563-9781-54fa1aa15366` 完成 2 步 SUCCEEDED、M6 `profile_observation` 0 条（正常任务不上报 LOGGED_IN，属预期）；排队期间 verify 判 LOGIN_REQUIRED、Profile 变 EXPIRED 的 run `7cdad8da-ed88-408c-91b4-28346fa65be3` 以 `STOPPED / stop_reason=config` 结束，落库恰好 1 条 `LOGIN_REQUIRED`（`profile_version=2`、`step_index=0`）。12-26 已合入 visibleText（PR #65）、登录页四步流程（PR #67）、verify 兜底 UNKNOWN（`fe6698e`；口径 A：不改状态、不刷新 `lastVerifiedAt`）；最新 main 全量回归 server 364 / worker 26，前端 check 通过（6 契约 / 54 操作 / 95 schema / 34 错误码）。团队共享环境、真实站点登录过期/重新登录与登录页实机闭环仍未验证，正式联调前需给出 `SERVICE_TOKEN`、`SERVICE_TOKEN_PROJECT_ID`、Redis host/port、`M3_CONTRACT_BASE_URL`（含 `/api`）实际值；团队复测必须产生新 runId。公开页 `example.com` 验证会返回 UNKNOWN 并保持 UNVERIFIED，演示请用真实登录站点。
