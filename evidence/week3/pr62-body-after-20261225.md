## 变更
- verify 从“密文存在性检查”接入真实登录态探测：`ProfileVerifier` 读取快照后由 `M2ProfileProbe` 创建一次性 M2 会话（UNVERIFIED 用 `purpose=verify`，VALID 重新验证用 `purpose=run`），导航站点并轮询 observe，按登录路径/标题/密码框/登录与退出文案判定 `LOGGED_IN`/`LOGIN_REQUIRED`/`UNKNOWN`，最后带版本校验写回（旧版本结果不覆盖新版本；UNKNOWN 不改状态、不刷新 `lastVerifiedAt`）。
- 判定收紧：强信号（登录路径/标题、密码框）优先于“退出”文案；支持 `/login.html`、`/user/login.aspx`、`/#/login`、带 query 的 `/#/login?next=...` 等常见登录路由；站点为 `www.` 前缀时同时放行裸域，避免同站跳转被 allowedDomains 误拦；页面在超时内未稳定或中断时返回 UNKNOWN；稳定签名去掉首节点名减少抖动；探测失败/异常时停止临时会话并兜底 UNKNOWN。
- 补齐单测并更新 `m6/design/M6-Week2-自测记录-v0.1.md`（Week3 更新说明与启发式边界）；同时补回 README 引用的该自测记录。前端仅更新 `apps/web/src/views/M6/ProfilesPage.vue` 的 verify 相关提示文案（+7/-7），无逻辑改动。

## 验证（最终 main `c7c06a2`）
- 全量 `.\mvnw.cmd test`：server 331 tests + browser-worker 26 tests，0 failures / 0 errors / 0 skipped，BUILD SUCCESS。
- 目标测试：`M2ProfileProbeTest` 13、`ProfileVerifierTest` 4、`ProfileC5ControllerTest` 14、`ProfileObservationServiceTest` 2，合计 33 个 M6 用例全通过。
- `npm run check`：契约检查（6 契约 / 53 操作 / 94 schema / 34 错误码）、vue-tsc、vite build 全部通过（仅既有 index chunk 大小告警）。
- 证据归档：`evidence/week3/mvn-test-full-20261225.log`、`evidence/week3/npm-check-20261225.log`。

## 合并与联调更新（2026-12-25）
- 合并情况：`4c0a4d2` 仅将 `M2ProfileProbeTest.java` 中 `Observation` 测试构造由 13 参补齐为 16 参（#63 新增 `visibleText`/`visibleTextTruncated`/`visibleTextLength`），业务代码未改动；PR #62 已合并到 main（merge commit `c7c06a2`）。
- 本机隔离联调（M3 朱涛，2026-12-23）：真实 Server/Worker/无头 Chrome、M6 verify 与 observations、独立 H2、测试页模拟登录、脚本模型。正常任务 2 步 `SUCCEEDED`，M6 `profile_observation` 0 条（当前实现正常成功任务不上报 `LOGGED_IN`）；登录失效后 verify 返回 `LOGIN_REQUIRED`、Profile 变 `EXPIRED`，排队任务以 `STOPPED / stop_reason=config`、0 步结束，落库恰好 1 条 `LOGIN_REQUIRED`（`profile_version=2`，`step_index=0`）。**团队共享环境尚未复测**；当次使用临时 Redis 6854（本机 6380 处于 Windows 保留端口 6288–6387），未使用团队账号/数据库/模型；原始 stdout 与 HTTP 响应码未单独留档，旧 runId 仅该次 H2 可查、不可复用。详见 `evidence/week3/M3-M6-观测上报联调-交接-20261224.md`。

## 已知边界与真实代价
- verify 仍是启发式探测，公开首页/错误页可能被误判为 `LOGGED_IN`；当前只看标题与可交互节点，尚未使用 observation 的 `visibleText`（后续建议处理 `null`/空串/截断、纳入稳定签名，并收紧包含裸“退出”的退出词）。
- `EXPIRED`/`LOGGED_OUT` 状态当前直接返回 `LOGIN_REQUIRED`，不启动探测会话；`allowedDomains` 只放站点 host 与 `www.` 裸域，跨域 SSO/登录子域会返回 `UNKNOWN`。
- 每次 verify 的真实代价：占 1 个 M2 会话名额（默认上限 4，满载创建会话直接返回 429），约 5–15 秒（最长探测等待 12 秒），12 秒内最多约 30 帧观察、截图约 3MB 落盘 `deploy/data/objects`，且同步阻塞直到探测结束。
- 团队环境复测前需对齐：`SERVICE_TOKEN`（`mbs_`+32 字节 base64url 共 47 字符，同值注入 M3 server/M2 Worker/M6 server，不在文档/聊天传明文）、`SERVICE_TOKEN_PROJECT_ID`（共享测试 Profile 的 `project_id`，不是 Profile ID）、Redis host/port、`M3_CONTRACT_BASE_URL`（含 `/api`）；团队环境请用新 runId，且部署包含 `c7c06a2` 或更新 main。
- 下一步：M2 提供 login-load 页面后对接；M6 load 收口到 `StorageRefService.issue()`；与 M1 对齐项目 scope；团队环境复测。
