# Week3 Evidence（M6）

- 归档日期：2026-12-25 初稿；2026-12-26 更新
- 代码基线：`main` `8980a78`（含 PR #62、#64、#65、#67 与 `fe6698e`）
- 归属：M6（Profile 与登录态存储）

## 文件清单

| 文件 | 内容 |
|---|---|
| `mvn-test-full-20261225.log` | 12-25 历史全量日志：main `c7c06a2`，server **331 tests**、browser-worker **26 tests**，0 failures / 0 errors / 0 skipped，BUILD SUCCESS |
| `npm-check-20261225.log` | 12-25 历史前端日志：6 契约 / 53 操作 / 94 schema / 34 错误码，1730 modules |
| `mvn-test-full-20261226.log` | 12-26 最新 main 全量测试日志：server **364 tests / 47 suites**、browser-worker **26 tests**，0 failures / 0 errors / 0 skipped，BUILD SUCCESS |
| `npm-check-20261226.log` | 12-26 最新前端 `npm run check` 日志：契约检查通过（6 契约 / **54 操作** / **95 schema** / 34 错误码，TaskEvent.errorCode 覆盖 21 码），vue-tsc 与 vite build 通过（**1733 modules**，仅既有 chunk 体积警告：index 1,289.69 kB） |
| `M3-M6-观测上报联调-交接-20261224.md` | M3 朱涛交接单原件复制：2026-12-23 本机隔离联调（独立 H2、Redis 6854、无头 Chrome 159、测试页模拟登录、脚本模型） |
| `pr62-merge-20261225.json` | PR #62 GitHub 元数据：state=closed、merged=true、merge_commit_sha=`c7c06a2c7f1dc67d44b359180324159aab90bedc`、head_sha=`4c0a4d232c169fc656383635f3fd39b45ac1cb45`、commits=5、changed_files=10 |
| `pr62-body-after-20261225.md` | PR #62 合并后更新的正文快照（最终测试数据、本机隔离联调结论、已知边界与真实代价） |

## 回归摘要（2026-12-26，main `8980a78`）

- 命令 1（仓库根目录）：`.\mvnw.cmd test`
  - server：364 tests / 47 suites pass（0 failures / 0 errors / 0 skipped）
  - browser-worker：26 tests pass
  - 总日志：`mvn-test-full-20261226.log`；Reactor BUILD SUCCESS，耗时约 1:10
  - M6 profile 包 51 个用例：
    - `M2ProfileProbeTest` 21
    - `ProfileC5ControllerTest` 14
    - `ProfileVerifierTest` 4
    - `ProfileObservationServiceTest` 2
    - `ProfileControllerTest` 4
    - `ProfileObservationConcurrencyTest` 1
    - `ProfileRepositoryTest` 1
    - `RedisProfileRefBackendTest` 4
  - 其中 verify 判定/编排核心用例 41 个（前四项）；M6 eval 另 8 个
- 命令 2（前端）：`npm run check`（TMP/TEMP 指向仓库 `.tmp/esbuild`）
  - contracts OK：6 contracts / 54 operations / 95 schemas / 34 error codes；TaskEvent.errorCode 覆盖 21 个事件码
  - vue-tsc + vite build OK（1733 modules；index chunk 1,289.69 kB，既有体积告警）
  - 日志：`npm-check-20261226.log`

## 12-26 M6 后续合入

- PR #65（`ecfab04`）：`M2ProfileProbe` 加入 `visibleText` 正文判断并收紧 `LOGOUT_WORDS`（去掉裸“退出”），`M2ProfileProbeTest` 扩到 21 个用例。
- PR #67（`e026e15` + `aecedc4`）：新增 `/profiles/:profileId/login` 登录页四步流程（创建会话/页面登录/HUMAN 控制权导出 storage-state/保存新版本并 verify）；`ProfilesPage.vue` 增加“页面登录”入口。
- `fe6698e`：`M2ProfileProbe.judge()` 兜底改 `UNKNOWN`，不再把公开页当成已登录；两个旧单测改名并改断言（`pageWithoutLoginSignalsReturnsUnknownAndStopsSession`、`nullVisibleTextWithoutLoginSignalsReturnsUnknown`）。UNKNOWN 落库口径为 **A**：不改状态、不刷新 `lastVerifiedAt`。

## 口径提醒

1. 2026-12-23 的 M3↔M6 联调是本机隔离环境验证，**不是团队共享环境验证**；未用团队 PostgreSQL/Redis、真实账号、真实站点登录态、真实模型。
2. 正常成功任务在 M3 当前实现中不上报 `LOGGED_IN` 观测，因此 `profile_observation` 为 0 条是预期；只有 Profile 非 `VALID`/版本变化/创建会话失效信号时上报 `LOGIN_REQUIRED`（`stepIndex=0`）。
3. 交接单中的两个 runId 仅存在于该次独立 H2，团队环境无法查询，也**不可复用**；团队复测必须产生新 runId。
4. 团队环境复测前需对齐 `SERVICE_TOKEN`、`SERVICE_TOKEN_PROJECT_ID`、Redis host/port、`M3_CONTRACT_BASE_URL`（含 `/api`），令牌只在部署环境核对，不在文档或聊天传明文。
5. 公开页 `example.com` 在 `fe6698e` 后验证返回 `UNKNOWN`，Profile 状态保持 `UNVERIFIED`（不刷新 `lastVerifiedAt`）；M3 只认 `VALID`，用 `example.com` 演示会卡在 `profile-login-required`，演示/联调请使用真实登录站点。
6. 登录页四步流程目前只有类型/构建检查（`npm-check-20261226.log`），没有自动化浏览器端到端测试；真实环境闭环（登录→导出→保存→verify→新任务）及真实站点过期/重新登录仍待 Week4/团队环境验证。
7. 相关说明见：
   - `m6/design/M6-Week3-开发文档-v0.1.md`
   - `m6/design/M6-Week3-联调结果与遗留问题清单-v0.1.md`
