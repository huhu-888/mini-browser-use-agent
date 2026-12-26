# Week3 Evidence（M6）

- 归档日期：2026-12-25
- 代码基线：`main` `c7c06a2`（含 PR #62 合并与 `4c0a4d2` 测试构造修正）
- 归属：M6（Profile 与登录态存储）

## 文件清单

| 文件 | 内容 |
|---|---|
| `mvn-test-full-20261225.log` | Maven 全量测试日志：server **331 tests**、browser-worker **26 tests**，0 failures / 0 errors / 0 skipped，BUILD SUCCESS |
| `npm-check-20261225.log` | 前端 `npm run check` 日志：契约检查通过（6 契约 / 53 操作 / 94 schema / 34 错误码），vue-tsc 与 vite build 通过（仅既有 chunk 体积警告） |
| `M3-M6-观测上报联调-交接-20261224.md` | M3 朱涛交接单原件复制：2026-12-23 本机隔离联调（独立 H2、Redis 6854、无头 Chrome 159、测试页模拟登录、脚本模型） |
| `pr62-merge-20261225.json` | PR #62 GitHub 元数据：state=closed、merged=true、merge_commit_sha=`c7c06a2c7f1dc67d44b359180324159aab90bedc`、head_sha=`4c0a4d232c169fc656383635f3fd39b45ac1cb45`、commits=5、changed_files=10 |
| `pr62-body-after-20261225.md` | PR #62 合并后更新的正文快照（最终测试数据、本机隔离联调结论、已知边界与真实代价） |

## 回归摘要

- 命令 1（仓库根目录）：`.\mvnw.cmd test`
  - server：331 tests pass（其中 M6 verify 相关：`M2ProfileProbeTest` 13、`ProfileC5ControllerTest` 14、`ProfileVerifierTest` 4、`ProfileObservationServiceTest` 2，合计 33）
  - browser-worker：26 tests pass
- 命令 2（前端）：`npm run check`（TMP/TEMP 指向仓库 `.tmp/esbuild`）
  - contracts OK：6 contracts / 53 operations / 94 schemas / 34 error codes
  - vue-tsc + vite build OK（1730 modules；index chunk 1,277.47 kB，既有体积告警）

## 口径提醒

1. 2026-12-23 的 M3↔M6 联调是本机隔离环境验证，**不是团队共享环境验证**；未用团队 PostgreSQL/Redis、真实账号、真实站点登录态、真实模型。
2. 正常成功任务在 M3 当前实现中不上报 `LOGGED_IN` 观测，因此 `profile_observation` 为 0 条是预期；只有 Profile 非 `VALID`/版本变化/创建会话失效信号时上报 `LOGIN_REQUIRED`（`stepIndex=0`）。
3. 交接单中的两个 runId 仅存在于该次独立 H2，团队环境无法查询，也**不可复用**；团队复测必须产生新 runId。
4. 团队环境复测前需对齐 `SERVICE_TOKEN`、`SERVICE_TOKEN_PROJECT_ID`、Redis host/port、`M3_CONTRACT_BASE_URL`（含 `/api`），令牌只在部署环境核对，不在文档或聊天传明文。
5. 相关说明见：
   - `m6/design/M6-Week3-开发文档-v0.1.md`
   - `m6/design/M6-Week3-联调结果与遗留问题清单-v0.1.md`
