# M6 Week3 开发文档：verify 真实登录态探测（v0.1）

- 日期：2026-12-25
- 归属：M6（Profile 与登录态存储）
- 代码基线：`main` `c7c06a2`（PR #62 合并提交）；PR #62 最终代码提交 `4c0a4d2`（仅补 16 参测试构造），功能提交 `58d1be2`
- 关联文档：`m6/design/M6-Week2-自测记录-v0.1.md`、`evidence/week3/M3-M6-观测上报联调-交接-20261224.md`

## 1. 背景与目标

Week2 的 `POST /api/profiles/{profileId}/verify` 仍是占位实现，不能真实反映 Profile 登录态。Week3 目标是把 verify 改为通过 M2 会话加载 Profile 的登录态、访问目标站点并根据页面观察结果判定登录态，同时收紧判定并保持契约的 `VERIFY` 结果与版本语义不变。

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
- `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileVerifier.java:19-38`：编排、跳过规则与版本写回。
- `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileStorageService.java:199-246`：`snapshotForVerify` / `applyVerifyResult`。
- `apps/server/src/main/java/com/minibrowser/server/m6/profile/M2ProfileProbe.java:39-300`：基于 M2 会话的真实探测实现。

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

- `signature()`：`url | title | 节点数`（`M2ProfileProbe.java:177-180`）。当前不包含 `visibleText`。
- `judge()`（`M2ProfileProbe.java:182-218`）：
  1. 页面不可加载（URL 空、`about:blank`、`chrome-error:`）→ `UNKNOWN`；
  2. 强登录信号：登录路径正则、标题包含登录词、存在密码输入框（`input`/`textbox` 节点名或 value 含 `密码`/`password`/`passcode`）→ `LOGIN_REQUIRED`；
  3. 节点名或 value 命中退出词（`退出登录`、`退出`、`注销`、`sign out`、`log out`、`logout`）→ `LOGGED_IN`；
  4. 命中登录词（`登录`、`登入`、`sign in`、`log in`、`login` 及日韩语词）→ `LOGIN_REQUIRED`；
  5. 页面标题非空或节点非空 → `LOGGED_IN`；
  6. 否则 → `UNKNOWN`。
- 登录路径正则（`M2ProfileProbe.java:43-45`）：
  `/(login|log-in|signin|sign-in|sign_in|auth|sso|passport|account/login|accounts/login|user/login)(/|$|\.|\?|#)`
  路径与 hash 片段均参与匹配，例如 `https://example.com/#/login?next=/home` 会被识别。

## 4. 状态与版本写回语义

- `snapshotForVerify` 读快照，不长期持有事务/行锁，避免探测耗时占用数据库连接。
- `applyVerifyResult(projectId, profileId, probedVersion, result, latencyMs)`：
  - 若 Profile 当前版本与探测版本不一致 → 有效结果强制为 `UNKNOWN`，不覆盖状态与 `lastVerifiedAt`（防止探测期间上传新密文被旧结果覆盖）；
  - `LOGGED_IN` → 状态 `VALID`，更新 `lastVerifiedAt`、`updatedAt`；
  - `LOGIN_REQUIRED` → 状态 `EXPIRED`，更新 `lastVerifiedAt`、`updatedAt`；
  - `UNKNOWN` → 不改变状态、不刷新 `lastVerifiedAt`；
  - 返回最新 `profileId`、`version`、`result`、`status`、`verifiedAt`（epoch millis）与 `latencyMs`。

## 5. 改动清单（PR #62，10 个文件 +1195 / -40）

| 文件 | 变更 |
|---|---|
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileProbe.java` | 新增探测接口与 `Outcome`（+26） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/M2ProfileProbe.java` | 新增 M2 会话探测实现（+300） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileVerifier.java` | 接入真实探测、跳过规则、耗时统计（+42） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileStorageService.java` | 快照读取、版本校验写回（+46/-31） |
| `apps/server/src/main/java/com/minibrowser/server/m6/profile/ProfileController.java` | 依赖注入/调用调整（+4/-1） |
| `apps/web/src/views/M6/ProfilesPage.vue` | verify 相关提示文案去占位（+7/-7，无逻辑改动） |
| `apps/server/src/test/java/com/minibrowser/server/m6/profile/M2ProfileProbeTest.java` | 新增探测单测（+245，13 个用例） |
| `apps/server/src/test/java/com/minibrowser/server/m6/profile/ProfileVerifierTest.java` | 新增编排与跳过规则测试（+82，4 个用例） |
| `apps/server/src/test/java/com/minibrowser/server/m6/profile/ProfileC5ControllerTest.java` | 更新 verify 控制器测试（+64/-1） |
| `m6/design/M6-Week2-自测记录-v0.1.md` | 自测记录更新（+379） |

后续合入修正：`4c0a4d2` 在 `M2ProfileProbeTest.java:232-238` 把 `Observation` 测试构造从 13 参补齐到 #63 引入的 16 参（新增 `visibleText`、`visibleTextTruncated`、`visibleTextLength`），业务代码未改。

## 6. 测试与验证

### 6.1 全量回归（2026-12-25，main c7c06a2）

命令：`.\mvnw.cmd test`

- server：**331 tests，0 failures，0 errors，0 skipped**
- browser-worker：**26 tests，0 failures，0 errors，0 skipped**
- Reactor `BUILD SUCCESS`，总耗时约 1:10
- 日志：`evidence/week3/mvn-test-full-20261225.log`

M6 verify 相关用例合计 33 个：
- `M2ProfileProbeTest`：13
- `ProfileC5ControllerTest`：14
- `ProfileVerifierTest`：4
- `ProfileObservationServiceTest`：2

### 6.2 前端检查

命令：`npm run check`

- 契约检查通过：6 契约 / 53 操作 / 94 schema / 34 错误码；`TaskEvent.errorCode` 覆盖 21 码；
- `vue-tsc` 与 `vite build` 成功（1730 modules；仅既有 index chunk 1,277.47 kB 体积告警）；
- 日志：`evidence/week3/npm-check-20261225.log`。

### 6.3 测试覆盖点

- 断言 `VERIFY` 探测结果：已登录页面 → `LOGGED_IN`；登录路径、登录标题、密码框 → `LOGIN_REQUIRED`；无节点无标题 → `UNKNOWN`。
- 稳定性：页面稳定两次才判定；超时未稳定 → `UNKNOWN`。
- 异常与清理：创建会话失败、observe 失败、导航阻塞等返回 `UNKNOWN` 并停止会话。
- 兼容边界：`www.` 站点同时允许裸域；hash 登录路由（如 `/#/login?next=/home`）能识别。
- 编排：`EXPIRED`/`LOGGED_OUT` 跳过探测直接 `LOGIN_REQUIRED`；缺密文/空站点 → `UNKNOWN`；探测期间版本变化不覆盖；`UNKNOWN` 不刷新 `lastVerifiedAt`。

## 7. 已知边界与真实代价

1. **启发式判定可能误判**：仅有标题和可交互节点的公开首页/错误页也可能被判为 `LOGGED_IN`。`Observation` 已提供 `visibleText`（上限 10000 字符），后续可加入正文判断；需区分 `visibleText=null`（读不到）、空串（读到但没字）与 `visibleTextTruncated`（截断），并把正文纳入稳定签名。
2. **退出词过宽**：`LOGOUT_WORDS` 含裸“退出”，页面正文出现“退出全屏/退出编辑/退出搜索”时可能误判；当前只匹配节点名/value，尚未使用整页正文，接入 visibleText 时应收紧短语并保留强信号优先。
3. **`EXPIRED`/`LOGGED_OUT` 不重新探测**：verify 直接返回 `LOGIN_REQUIRED`，不启动 M2 会话；这是现有行为，需在文档与联调中说明，避免误以为该场景触发了页面探测。
4. **跨域登录/SSO 边界**：`allowedDomains` 只放站点 host（以及 `www.` 对应裸域）；登录跳转到其他域或登录子域会被 M2 拦截，探测返回 `UNKNOWN`。
5. **会话名额与耗时**：默认 `app.m2.max-sessions=4`；每次 verify 占 1 个会话名额，耗时约 5–15 秒（最长 12 秒探测等待 + 会话开销），满载时创建会话直接返回 429。
6. **观察帧与存储代价**：12 秒最长等待、400ms 轮询最多约 30 帧观察；每帧截图约落盘 `deploy/data/objects`（单次约 3MB 级别），且同步 HTTP 请求会阻塞至探测结束。
7. **并发入口未限流**：前端仅用单行 `verifyingId` 控制 loading，没有全局防重复；并发 verify 会抢占会话名额并放大截图/SQL 压力，后续可按项目或 Profile 增加防抖/互斥。
8. **尚未团队环境复测**：2026-12-23 的 M3+M6 联调是朱涛本机隔离环境（独立 H2、Redis 6854、无头 Chrome、测试页模拟登录、脚本模型），当时 M6 部署的是 `58d1be2`；团队共享环境、真实站点失效/重登、真实模型均未验证，且原始 stdout/HTTP 响应码未单独留档。
9. **未完成对接项**：M2 `login-load` 页面 `/profiles/:profileId/login` 尚未实现；M6 load 仍走现有 `ProfileStorageService` 签发路径，尚未收口到 `StorageRefService.issue()`；M1 的 project scope/`SERVICE_TOKEN_PROJECT_ID` 归属仍需对齐。

## 8. 后续计划

- 团队环境配置四项对齐后，用**新 runId** 重新执行联调并归档证据（不要复用 2026-12-23 本地 H2 的旧 runId）。
- M2 提供 login-load 页面/接口后，M6 对齐加载与会话创建类型（`login-load` 使用 `profileRef` 而非 `storageRef`）。
- M6 load 收口到 `StorageRefService.issue()`，与 M2 统一 profileRef/storageRef TTL 与签发方式。
- 可选增强：visibleText 判定、登录/退出词收紧、签名包含正文、verify 并发互斥/限流；新增或调整测试。
- 可选更新 PR #62 正文（合并后仍可编辑），补当前测试数据与三条真实代价；注意 PR 正文此前仍写 251 tests/13 probes，已过时。

## 9. 证据索引

- `evidence/week3/M3-M6-观测上报联调-交接-20261224.md`：M3 朱涛交接单（2026-12-23 本机隔离联调）
- `evidence/week3/mvn-test-full-20261225.log`：2026-12-25 main c7c06a2 全量 Maven 回归
- `evidence/week3/npm-check-20261225.log`：2026-12-25 前端契约/类型/构建检查
- `evidence/week3/pr62-merge-20261225.json`：PR #62 GitHub 元数据（merged=true，merge_commit_sha c7c06a2）
- `m6/design/M6-Week3-联调结果与遗留问题清单-v0.1.md`：联调结论与遗留项
