# M3 接管、登录态与证据截图回归

朱涛 · 2026-12-26 · Windows，Java 17，Node 24，Chrome 159，Redis，PostgreSQL 16 / H2。

## 测试范围

- 在隔离目录以 `origin/main@8980a78` 为基线，覆盖 `feature/v0.1/zhutao-m3-confirm-takeover@7a6139c` 相对共同祖先的 10 个文件，并加入本轮 M3 修复。前端用工作分支的打包结果，浏览器为无头模式，页面、账号和模型决策使用本地测试数据。未替换常驻服务。
- 先用旧实现跑 19 个证据测试，4 个新断言复现问题，分别为版本变化误报、首屏登录漏报、运行两步后掉线漏报和取帧 503 未重试。修复后证据测试 22 项通过。组合版 Java 全量 `mvnw.cmd -B -ntp package` 通过 414 项，Server 388 项（含 M3 174 项），Worker 26 项，失败、错误、跳过均为 0。测试 JVM 显式使用 Maven 缓存中的 byte-buddy-agent 1.14.19。
- 前端 `npm run check`、`npm --prefix apps/web run test:errors` 均通过。契约计数见同次检查输出，错误消息测试 8 项。Vite 仍提示分块较大。
- 真实登录、外部网站、生产模型和跨机压力未测。本机既有 Docker 联调库与 M2 报告的 56 个任务、0 条产物的环境不同，未据此推断旧环境的根因。

- 当前工作分支另跑 M3RunEvidenceTest、ConfirmGateTakeoverFlowTest、HttpObservationReporterTest、ControlServiceTest，通过 60 项。它们与组合版有重叠，不累加。见 [构建与测试摘录](checks.txt)。

## 1. 人工接管

详情页仅在 WAITING_HUMAN 挂载 M2 SessionStage，暂停原 M3 帧流。隐藏 M2 交权按钮，接管和归还统一经 M3。测试页收到随机键入的完整标记后回调，归还后脚本模型必须从新观察中读回该值，旧决策不能覆盖结果。

| 入口 | runId | 操作结果 | 控制版本 |
|---|---|---|---|
| [运行中接管](handoff-running.png) | 33190d7d-6922-4e8a-a216-ad2ae608d840 | 远端收到点击与输入，归还后读回，SUCCEEDED | 1 → 2 |
| [确认页“我来操作”](handoff-confirmation.png) | d76c9532-faa2-4dd4-8e61-6d651d2ce7ef | 远端收到点击与输入，归还后读回，SUCCEEDED | 1 → 2 |

[浏览器实测结果](handoff.json) 中每个任务均只有一次 human.takeover 和一次 human.return。两次输入均为随机英数字符，未单测中文输入法。首轮脚本等待默认折叠的 JSON 可见而超时，改为先展开再比对后复跑通过。本轮 UI 测试中第一次建会话曾因 Worker 超时返回 503，自动重试成功，冷启动仍需跟踪。

## 2. C5 登录态失效

- 只对已绑定 Profile 的任务检查同源页面。组合 URL 路径、标题、密码框、登录按钮和过期提示，忽略普通登录链接及其他来源的页面。检测结果依赖站点信号，跨域单点登录需单独验证。
- 运行前版本冲突或未验证走重新配置，不报告掉线。已确认的排队期失效记录步数 0。运行中明确要求登录时停止调用模型，以 FAILED / LOGIN_REQUIRED 结束，按实际已执行动作数上报。用户停止、登记失败、服务拒绝等情况由测试分别覆盖。详情页根据 run.waiting_config 恢复重选入口。
- 原公开页验证为 UNKNOWN。测试页仅在恢复指定偏好后显示 Log out，verify 结果 VALID。工作流正常执行后另起任务，在第 2 步跳到同源登录页，M6 收到 1 条 LOGIN_REQUIRED，profile_version=2，step_index=2，状态变为 EXPIRED。另 3 个任务没有观测记录。运行首屏步数 0、版本冲突、403 和普通页的边界由 Java 测试覆盖。

## 3. PostgreSQL 与截图

[接口原始结果](pg-api.json) · [SQL 输出](pg-evidence.txt) · [手动第 3 步原图](manual-step3.jpg)

本机 Docker 容器 deploy-postgres-1 中 public 原有 6 个任务，只读复核 18 对截图事件和产物，全部匹配。新测试使用同库独立 schema `m3_smoke_1226_2232`。下表列出新任务。完整 ID 见 SQL 输出。

| 场景 | runId 前 8 位 | 预期与实际终态 | 已执行步数 | 截图 seq | 最大回放偏差 |
|---|---|---|---:|---|---:|
| 案例 | f6fad799 | SUCCEEDED | 2 | 8、12 | 146 ms |
| 手动三步 | 5fb0d587 | SUCCEEDED | 3 | 5、11、15 | 505 ms |
| M5 HTTP 工作流 | 6836f3db | SUCCEEDED | 2 | 5、9 | 526 ms |
| 主动触发登录失效 | df4bde7b | FAILED / LOGIN_REQUIRED | 2 | 5、9 | 未测 |

- 9 对事件和产物的 seq、step、对象键、永久标志与内容路径均匹配。逐一检查了 9 个本地 JPEG 文件存在且非空。成功任务的 7 张图另经 content 返回 302、跟随跳转 200 并验证 JPEG 文件头。三条成功任务回放状态均为 READY。
- 模型决策期间接管 / 归还为 577 / 384 ms，导航期间为 611 / 80 ms。同一身份并发接管返回 202 和 409，版本 0 → 1 → 2。仅为单机样本，不能推算 P95。
- 取帧遇到网络错误、429 或 5xx 最多重试一次，保持最小取帧间隔。权限错误、数据校验错误、提交阶段异常不重试。单测验证 503 后成功只写一对记录，403 不重试、重复对象键回滚、停止时丢弃迟到帧。

## 队友复测

### 只读核对任一已部署 PostgreSQL

在仓库根执行。用目标环境的容器名、账号、库名和新 runId 替换示例值。SQL 默认使用 public，其他 schema 可传 `-v schema=实际名称`。无需提供应用令牌。

```powershell
$runId = '替换为刚执行的任务 runId'
Get-Content -Raw -Encoding UTF8 evidence/m3/scripts/check-run-evidence.sql | docker exec -i deploy-postgres-1 psql -X -U minibrowser -d minibrowser -v run_id=$runId
```

[只读 SQL](../scripts/check-run-evidence.sql) 第一行结果依次为 runId、终态、动作数、截图事件数、产物数、不匹配数、匹配步数、判定。第二组为 C5 的 runId、版本、步数和结果。MATCHED 只表示库内数据匹配，仍应点开详情和回放核实可读性。NO_FRAME 要先看是否建过会话，再对照部署版本与同一 runId 的 `m3 screenshot retry/skipped/discarded` 日志。phase=snapshot 查 M2 取帧，phase=persist 查登记事务。PAIR_MISMATCH 查同序字段，CHECK_STEPS 查缺帧或重复步骤，RUN_NOT_FOUND 先核对环境。

### 隔离端到端测试

[默认 H2 复跑记录](h2-api.json) 同样得到 3 个 SUCCEEDED 和 1 个预期的 LOGIN_REQUIRED，掉线步数为 2，Profile 状态 EXPIRED。首轮重启临时进程后读取案例遇到 403 project-mismatch，文件型 H2 改为 WRITE_DELAY=0 后复测通过，此参数只在测试脚本启用。

在包含本轮修复及主干 M6 验证逻辑（fe6698e）的组合版本执行。准备 JDK 17、Node、redis-server、Worker 对应的 Playwright Chromium，UI 测试需能加载 playwright-core。先打包，再从仓库根运行。

```powershell
.\mvnw.cmd -B -ntp package
npm.cmd run check
npm.cmd --prefix apps/web run test:errors
node.exe evidence/m3/scripts/replay-smoke.mjs --week3 --c5
node.exe evidence/m3/scripts/replay-smoke.mjs --handoff
```

默认用临时 H2。若要复查 PostgreSQL 落库，请在本机 127.0.0.1:5432 的 minibrowser 库预建全新的空测试 schema（名如 m3_smoke_20261226a），仅为第一条 Node 命令的进程提供 `M3_SMOKE_PG_SCHEMA` 与 `M3_SMOKE_PG_PASSWORD`。使用本地 minibrowser 账号，不要使用业务 schema。脚本会在测试 schema 初始化表并创建测试账号和项目，重启自己启动的临时服务以绑定测试项目。每轮使用不同的空 schema。不要提交密钥、登录态、H2 文件或未筛选日志。
