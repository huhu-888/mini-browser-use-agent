# M6 Week3 开发文档：verify 真实登录态探测与 Profile 登录页（v0.1）

- 日期：2026-12-25 初稿；2026-12-26 更新（合入 visibleText、登录页与 verify 兜底 UNKNOWN 修正）
- 归属：M6（Profile 与登录态存储）
- 代码基线：`main` `8980a78`；M6 相关合并提交：
  - PR #62 `c7c06a2`（最终代码提交 `4c0a4d2`，功能提交 `58d1be2`）
  - PR #64 `9422113`（Week3 文档归档，`67a842a`）
  - PR #65 `3053436`（`ecfab04`，visibleText 正文判定与退出词收紧）
  - PR #67 `901e977`（`e026e15` 登录页四步流程 + `aecedc4` 步骤/文案修正）
  - `fe6698e`（verify 兜底改判 UNKNOWN；直接入 main，非 PR）
- 关联文档：`m6/design/M6-Week2-自测记录-v0.1.md`、`evidence/week3/M3-M6-观测上报联调-交接-20261224.md`

## 1. 背景与目标

Week2 的 `POST /api/profiles/{profileId}/verify` 仍是占位实现，不能真实反映 Profile 登录态。Week3 目标是把 verify 改为通过 M2 会话加载 Profile 的登录态、访问目标站点并根据页面观察结果判定登录态，同时收紧判定并保持契约的 `VERIFY` 结果与版本语义不变。

Week3 后续还完成了两项闭环工作：① verify 判定加入 `visibleText` 正文并收紧退出词（PR #65）；② 实现 `/profiles/:profileId/login` 登录页四步流程（PR #67）；③ 按 M2 的 C5 复现结论，把 `judge()` 的最后兜底从“有标题/节点/正文即已登录”改判 `UNKNOWN`（`fe6698e`），避免公开页假通过。

不改数据库 schema，不新增契约端点；verify 响应仍为 `profileId`、`version`、`result`、`status`、`verifiedAt`、`latencyMs`。

## 2. 整体调用链

1. `ProfileController` 接收 `POST /api/profiles/{profileId}/verify`。
2. `ProfileVerifier.verify(projectId, profileId)` 先调用 `ProfileStorageService.snapshotForVerify()` 读取短事务快照：
   - 校验 Profile 存在、归属当前项目（403 `project-mismatch`）、未删除（410 `profile-deleted`）；
   - 读取当前版本、`profileRef`、`site`、状态以及当前版本密文是否存在于对象存储。
3. 按快照决策：
   - 密文不存在或 `site` 为空 → `UNKNOWN`；
   - 状态为 `EXPIRED` / `LOGGED_OUT` → 直接 `LOGIN_REQUIRED`（不启动会话）；
   - 其他状态 → 调用 `ProfileProbe.probe()`：`UNVERIFIED` 用 purpose=`verify`，`VALID` 等重新验证用 purpose=`run`。
4. 探测在数据库事务外执行，最后调用 `ProfileStorageService.applyVerifyResult()` 以版本比较写回并返回结果。

核心文件：
- `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileProbe.java:6-21`：探测接口与 `Outcome { LOGGED_IN, LOGIN_REQUIRED, UNKNOWN }`。
- `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileVerifier.java:12-38`：编排、跳过规则与版本写回。
- `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileStorageService.java:199-246`：`snapshotForVerify` / `applyVerifyResult`。
- `apps/server/src/main/java/com/minibrowser/server/m6/profile/M2ProfileProbe.java:39-320`：基于 M2 会话的真实探测实现。

## 3. M2ProfileProbe 探测实现

### 3.1 会话与页面加载

- 对 `site` 做规范化并解析 host；解析失败返回 `UNKNOWN`。
- 通过 `SessionService.create()` 创建一次性 M2 会话：
  - 请求携带当前 `profileRef`；
  - 会话标题 `m6-verify-{profileId}-v{version}`；
  - purpose 使用 `verify` 或 `run`；
  - 视口 `1280x720`；
  - `allowedDomains` 为站点 host；若 host 以 `www.` 开头，同时加入裸域，避免同站 www→裸域跳转被误拦；
  - 关闭录像（`recording=false`）；
  - 创建超时参数为 `900`。
- 先 `observe` 取得当前 `observationId` 与 `control.version()`，再 `act navigate` 到目标站点；导航失败（`ok=false`）返回 `UNKNOWN`。
- 轮询 `observe`：
  - 轮询间隔 `app.m6.verify.poll-interval-ms`，默认 `400ms`；
  - 最长等待 `app.m6.verify.max-wait-ms`，默认 `12000ms`；
  - 跳过 `about:blank` 与 `chrome-error:` 页面；
  - 页面签名稳定判定：同一签名连续出现至少 2 次即视为稳定，取最后一次观察结果判定；
  - 超时未稳定返回 `UNKNOWN`。
- `finally` 中始终调用 `sessions.stop()` 释放探测会话；M2 API 错误、运行时异常、线程中断均返回 `UNKNOWN`。

### 3.2 稳定签名与判定规则

- `signature()`（`M2ProfileProbe.java:172-194`）：
  - 包含 `url`、`title`、节点数以及每个节点的 `role/name/value/htmlTag`；
  - 包含 `visibleText`：`null` 写独立标记 `N`，非 null 写 `S{length}:{text}`，并附带 `visibleTextTruncated` 与 `visibleTextLength`，以区分“读不到”“读到但没字”“截断”三种状态；
  - 因此正文变化会重置稳定计数（单测 `changedVisibleTextResetsStabilityBeforeJudging`）。
- `judge()`（`M2ProfileProbe.java:196-240`）：
  1. 页面不可加载（URL 空、`about:blank`、`chrome-error:`）→ `UNKNOWN`；
  2. 强登录信号：登录路径正则、标题包含登录词、存在密码输入项（`input` 标签或 `textbox` 角色且 name 含密码词）→ `LOGIN_REQUIRED`；
  3. `LOGOUT_WORDS` 命中节点名/value 或非 null 的 `visibleText`（`退出登录`、`退出账号`、`注销`、`sign out`、`log out`、`logout`）→ `LOGGED_IN`；
  4. `LOGIN_TEXT_WORDS` 命中节点名/value 或非 null 的 `visibleText` → `LOGIN_REQUIRED`；
  5. 以上都不命中 → **`UNKNOWN`**（2026-12-26 `fe6698e` 修正；原实现把标题/节点/正文非空兜底成 `LOGGED_IN`，导致 `example.com` 这类公开页假通过）；
  6. 强登录信号优先于退出词，标题/节点/正文里出现无关“退出”字样不会把登录页反判成已登录。
- 登录路径正则（`M2ProfileProbe.java:43-45`）：
  `/(login|log-in|signin|sign-in|sign_in|auth|sso|passport|account/login|accounts/login|user/login)(/|$|\.|\?|#)`
  路径与 hash 片段均参与匹配，例如 `https://example.com/#/login?next=/home` 会被识别。
- login 词表 / logout 词表见 `M2ProfileProbe.java:47-53`；PR #65 已把裸“退出”从 `LOGOUT_WORDS` 移除，只用“退出登录/退出账号/注销”等明确注销短语。

## 4. 状态与版本写回语义

- `snapshotForVerify` 读快照，不长期持有事务/行锁，避免探测耗时占用数据库连接。
- `applyVerifyResult(projectId, profileId, probedVersion, result, latencyMs)`：
  - 若 Profile 当前版本与探测版本不一致 → 有效结果强制为 `UNKNOWN`，不覆盖状态与 `lastVerifiedAt`（防止探测期间上传新密文被旧结果覆盖）；
  - `LOGGED_IN` → 状态 `VALID`，更新 `lastVerifiedAt`、`updatedAt`；
  - `LOGIN_REQUIRED` → 状态 `EXPIRED`，更新 `lastVerifiedAt`、`updatedAt`；
  - `UNKNOWN` → 不改变状态、不刷新 `lastVerifiedAt`（12-26 与胡梅确认的落库口径选 **A**；不新增 `UNKNOWN` 状态，也不降级 `EXPIRED`）；
  - 返回最新 `profileId`、`version`、`result`、`status`、`verifiedAt`（epoch millis）与 `latencyMs`。

> 口径提醒：新 Profile 初始状态为 `UNVERIFIED`；`UNKNOWN` 不改变状态，因此 `example.com` 这类公开页验证后会停在 `UNVERIFIED`。M3 只认 `VALID`（见 `RunExecutor` 的 Profile 校验），提交任务会进入 `waiting_config`/`profile-login-required`；这是正确行为，演示必须使用真实登录的站点，不要用 `example.com` 建 Profile。

## 5. Profile 登录页四步流程（PR #67）

- 路由：`apps/web/src/router/index.ts:11,36-37`，路径 `/profiles/:profileId/login`，名称 `profile-login`，组件 `apps/web/src/views/M6/ProfileLoginPage.vue`（最终 722 行）。
- M6 API 增补（`apps/web/src/views/M6/api.ts`，+20）：`getSession`、`getSessionObservation`、`actSession`、`exportSessionStorageState`；Profile 列表页（`ProfilesPage.vue`，+11/-3）新增“页面登录”入口并调整操作列。
- 四步流程（与胡梅 12-26 发的口径一致）：
  1. `POST /api/sessions`：
     - `UNVERIFIED`：带 `profileRef` + `purpose=verify`；
     - `VALID`：带 `profileRef` + `purpose=run`；
     - `EXPIRED` / `LOGGED_OUT`，或加载返回 409 `profile-login-required` / `profile-not-verified`：改用匿名会话 + `purpose=verify` 打开登录页；
     - 返回 409 `profile-version-conflict`：刷新 Profile 并提示重新创建会话；
     - 为保证跨域 SSO 登录跳转，登录页**不传 `allowedDomains`**（verify 探测仍按站点 host 限制，两者不同）。
     - 等会话 `READY` 后，页面在控制权仍为 AGENT 时先用 `actSession` 导航到目标站点；用户再通过 `SessionStage` 工具栏点击“接管控制”，控制方变为 `HUMAN`。
  2. 用户在画布中完成登录。
  3. `GET /api/sessions/{id}/storage-state`（`exportSessionStorageState`）：仅当会话 `READY`、`control.holder === 'HUMAN'` 且本会话尚未导出时允许；返回 `storageStateCipher / keyVersion / sha256`。同一会话只能成功导出一次；导出后若未保存，页面禁止停止会话，避免丢掉唯一一份密文。
  4. `PUT /api/profiles/{profileId}/storage-ref`：携带 `storageStateCipher / keyVersion / sha256` 以及 `expectedVersion = profile.currentVersion`，保存成功后 Profile 版本递增、状态回到 `UNVERIFIED`；随后停止会话，并可调用 `verifyProfile` 重新验证。保存失败（版本冲突）时按 M2 提示只重发 PUT，不要重新导出。
- 硬规则（M2 侧约束，前端已按此实现）：
  - 只有 `control.holder = HUMAN` 的会话能导出，AGENT 持有控制权时导出会被 M2 以 409 拒绝；
  - 同一会话只准导出一次；
  - 空登录态（未登录任何站点）也会导出成功；M2 不判断“是否真的登录”，判定由 M6 verify 负责；
  - 登录页在导出完成后即可保存，不强制等 verify 通过；保存会生成新版本并回到 `UNVERIFIED`，必须 verify 得到 `VALID` 后才能用于任务。
- 页面安全处理：卸载时自动释放会话；`stopSessionQuietly` / `discardSession` 清理；`canStop` 在“已导出未保存”时禁用；验证期间禁用停止。

## 6. 改动清单

### 6.1 PR #62 原始改动（10 个文件 +1195 / -40）

| 文件 | 变更 |
|---|---|
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileProbe.java` | 新增探测接口与 `Outcome`（+26） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/M2ProfileProbe.java` | 新增 M2 会话探测实现（+300） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileVerifier.java` | 接入真实探测、跳过规则、耗时统计（+42） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileStorageService.java` | 快照读取、版本校验写回（+46/-31） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileController.java` | 依赖注入/调用调整（+4/-1） |
| `apps/web/src/views/M6/ProfilesPage.vue` | verify 相关提示文案去占位（+7/-7，无逻辑改动） |
| `apps/server/src/test/java/com/minibrowser/server/m6/profile/M2ProfileProbeTest.java` | 新增探测单测（+245，13 个用例；后续扩展至 21 个） |
| `apps/server/src/test/java/com/minibrowser/server/m6/profile/ProfileVerifierTest.java` | 新增编排与跳过规则测试（+82，4 个用例） |
| `apps/server/src/test/java/com/minibrowser/server/m6/profile/ProfileC5ControllerTest.java` | 更新 verify 控制器测试（+64/-1） |
| `m6/design/M6-Week2-自测记录-v0.1.md` | 自测记录更新（+379） |

后续合入修正：`4c0a4d2` 在 `M2ProfileProbeTest.java:232-238` 把 `Observation` 测试构造从 13 参补齐到 #63 引入的 16 参（新增 `visibleText`、`visibleTextTruncated`、`visibleTextLength`），业务代码未改。

### 6.2 12-26 后续合入（在 `c7c06a2` 之后）

| 提交/PR | 文件与变更 |
|---|---|
| `ecfab04`（PR #65） | `M2ProfileProbe.java`（+46 行附近）加入 `visibleText` 判定与稳定签名；`M2ProfileProbeTest.java` +114，新增正文/空串/null/截断/变化重置稳定等用例；`LOGOUT_WORDS` 去掉裸“退出”；最终探测用例 21 个 |
| `e026e15`（PR #67） | 新增 `ProfileLoginPage.vue`（731 行）、`api.ts` 4 个函数、路由 `/profiles/:profileId/login`、`ProfilesPage.vue` 入口（4 文件 +766/-3） |
| `aecedc4`（PR #67 修正） | `ProfileLoginPage.vue` +13/-11：第 3/4 步上移，修正 UNVERIFIED 提示文案 |
| `fe6698e` | `M2ProfileProbe.java` 兜底改 `UNKNOWN`（原 5 个单测中 2 个改名改断言：`pageWithoutLoginSignalsReturnsUnknownAndStopsSession`、`nullVisibleTextWithoutLoginSignalsReturnsUnknown`）；`M2ProfileProbeTest.java` +26/-4 |
| `9422113`（PR #64） | Week3 文档与证据归档（`67a842a`） |

## 7. 测试与验证

### 7.1 全量回归（2026-12-26，main `8980a78`）

命令：`.\mvnw.cmd test`

- server：**364 tests（47 suites），0 failures，0 errors，0 skipped**
- browser-worker：**26 tests，0 failures，0 errors，0 skipped**
- Reactor `BUILD SUCCESS`，总耗时约 1:10
- 日志：`evidence/week3/mvn-test-full-20261226.log`

M6 profile 包相关用例 51 个：
- `M2ProfileProbeTest`：21
- `ProfileC5ControllerTest`：14
- `ProfileVerifierTest`：4
- `ProfileObservationServiceTest`：2
- `ProfileControllerTest`：4
- `ProfileObservationConcurrencyTest`：1
- `ProfileRepositoryTest`：1
- `RedisProfileRefBackendTest`：4

其中 verify 判定/编排核心用例 41 个（前四项合计 21+14+4+2）；M6 eval 另 8 个（不在上述 profile 包 51 内）。老的 12-25 基线 `c7c06a2` 日志（server 331、worker 26、verify 核心 33）仍保留在 `evidence/week3/` 作为历史对照。

### 7.2 前端检查（2026-12-26）

命令：`npm run check`（TMP/TEMP 指向仓库 `.tmp/esbuild`）

- 契约检查通过：6 契约 / **54** 操作 / **95** schema / 34 错误码；`TaskEvent.errorCode` 覆盖 21 码；
- `vue-tsc` 与 `vite build` 成功（**1733** modules；仅既有 index chunk **1,289.69 kB** 体积告警）；
- 日志：`evidence/week3/npm-check-20261226.log`。
- 注意：登录页只有类型检查/构建检查，**没有自动化浏览器端到端测试**；真实登录态四步流程尚待人工实机验证。

### 7.3 测试覆盖点

- 断言 `VERIFY` 探测结果：已登录页面（含正文注销词）→ `LOGGED_IN`；登录路径、登录标题、密码框、正文登录词 → `LOGIN_REQUIRED`；无标题无节点无正文、无登录信号 → `UNKNOWN`。
- visibleText 三种状态：`null` 与空串分开参与签名；空串/截断；正文变化重置稳定；`null` 不阻断退出词/登录词在节点上的判断。
- 稳定性：页面稳定两次才判定；超时未稳定 → `UNKNOWN`。
- 异常与清理：创建会话失败、observe 失败、导航阻塞等返回 `UNKNOWN` 并停止会话。
- 兼容边界：`www.` 站点同时允许裸域；hash 登录路由（如 `/#/login?next=/home`）能识别；强登录信号优先于退出词；正文出现“退出全屏”不掩盖登录信号。
- 编排：`EXPIRED`/`LOGGED_OUT` 跳过探测直接 `LOGIN_REQUIRED`；缺密文/空站点 → `UNKNOWN`；探测期间版本变化不覆盖；`UNKNOWN` 不刷新 `lastVerifiedAt`。

## 8. 已知边界与真实代价

1. **启发式判定仍可能误判**：加入 `visibleText` 后覆盖更多正文信号，但仍不是可靠的登录态判断器；无任何登录/注销信号时现在返回 `UNKNOWN`（不再假报 `LOGGED_IN`），因此公开页（如 `example.com`）验证会保持 `UNVERIFIED`，不会被当成已登录。
2. **退出词已收紧但非绝对**：仍有 `sign out`/`logout` 等短词可能出现在非登录语境；强信号（登录路径/标题/密码框）优先于退出词；后续可继续按真实站点误判样本调整。
3. **`EXPIRED`/`LOGGED_OUT` 直接返回 `LOGIN_REQUIRED`**：verify 不启动探测会话；登录页则用匿名会话打开登录页重新登录并保存新版本，这是两个不同入口的预期差异。
4. **跨域登录/SSO 边界**：verify 探测的 `allowedDomains` 仍只放站点 host（以及 `www.` 对应裸域），登录跳转到其他域会被 M2 拦截，verify 返回 `UNKNOWN`；登录页（PR #67）为支持 SSO 不传 `allowedDomains`，可跨域登录，但 verify 侧的跨域边界仍未解决。
5. **会话名额与耗时**：默认 `app.m2.max-sessions=4`；每次 verify 占 1 个会话名额，耗时约 5–15 秒（最长 12 秒探测等待 + 会话开销），满载时创建会话直接返回 429。
6. **观察帧与存储代价**：12 秒最长等待、400ms 轮询最多约 30 帧观察；每帧截图约落盘 `deploy/data/objects`（单次约 3MB 级别），且同步 HTTP 请求会阻塞至探测结束。
7. **并发入口未限流**：前端仅用单行 `verifyingId` 控制 loading，没有全局防重复；并发 verify 会抢占会话名额并放大截图/SQL 压力，后续可按项目或 Profile 增加防抖/互斥。
8. **尚未团队环境复测**：2026-12-23 的 M3+M6 联调是朱涛本机隔离环境（独立 H2、Redis 6854、无头 Chrome、测试页模拟登录、脚本模型），当时部署的是 `58d1be2`；12-26 虽在 M2 侧真机验证了 `example.com → UNKNOWN` / bilibili 登录页 → `LOGIN_REQUIRED`，但那不是团队共享环境，也不是 M6 登录页四步流程；团队 PostgreSQL/Redis、真实账号、真实站点登录过期/重新登录、真实模型均未验证，且原始 stdout/HTTP 响应码未单独留档。
9. **登录页未实机 E2E**：PR #67 合并后只有 `npm run check`（类型/构建）通过；没有在真实 Server/Worker/Chrome 环境中完整走通“页面登录→导出→保存→verify→新任务”。
10. **登录页保存不强制 verify 通过**：导出成功后即可 PUT 保存，生成新版本后状态回到 `UNVERIFIED`；必须 verify 得到 `VALID` 后才能被任务使用。若用户保存后直接离开而不 verify，Profile 会停在 `UNVERIFIED`。
11. **未完成工程项**：M6 load 仍走现有 `ProfileStorageService` 签发路径，尚未统一到 `StorageRefService.issue()`；M1 的 project scope/`SERVICE_TOKEN_PROJECT_ID` 归属仍需对齐。

## 9. 后续计划

- 团队环境配置四项对齐后，用**新 runId** 重新执行联调并归档证据（不要复用 2026-12-23 本地 H2 的旧 runId）。
- 用最新 main 在真实 Server/Worker/无头 Chrome 环境完成登录页四步流程与真实登录态闭环（登录→导出→保存→verify VALID→新任务；以及过期→重新登录），并把真实站点过期/重新登录列为 Week4 待验项。
- M6 load 收口到 `StorageRefService.issue()`，与 M2 统一 profileRef/storageRef TTL 与签发方式（先与胡梅对齐）。
- 可选增强：verify 并发互斥/限流、登录页导航白名单配置、登录页保存前强制 verify 确认（产品确认后）、更多真实站点误判样本回归。
- R2/R3/R4/R6/R8/R11 及本次新增“登录页未实机 E2E”转入 Week4 计划；R1/R5/R9 已在 12-26 关闭。

## 10. 证据索引

- `evidence/week3/M3-M6-观测上报联调-交接-20261224.md`：M3 朱涛交接单（2026-12-23 本机隔离联调）
- `evidence/week3/mvn-test-full-20261225.log`：2026-12-25 main `c7c06a2` 全量 Maven 回归（历史）
- `evidence/week3/npm-check-20261225.log`：2026-12-25 前端检查（历史）
- `evidence/week3/mvn-test-full-20261226.log`：2026-12-26 main `8980a78` 全量 Maven 回归（server 364、worker 26）
- `evidence/week3/npm-check-20261226.log`：2026-12-26 前端契约/类型/构建检查
- `evidence/week3/pr62-merge-20261225.json` / `pr62-body-after-20261225.md`：PR #62 元数据与更新后的正文
- `evidence/week3/README.md`：Week3 证据索引与口径提醒
- `m6/design/M6-Week3-联调结果与遗留问题清单-v0.1.md`：联调结论与遗留项
