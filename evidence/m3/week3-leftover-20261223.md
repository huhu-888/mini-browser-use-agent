# M3 第 3 周联调结果与遗留问题清单

朱涛 · 2026-12-23 · [飞书联调分工表](https://ecnwq7u432hc.feishu.cn/wiki/NYqHwYdf5iitFhk4POjcTUHun1H#doxcnda17yyCONfPsZF3WfupDXc)

后端复测针对 `feature/v0.1/zhutao-m3-week3` 的 `ac8ab41`，基线为 `origin/main@2e564ba`。M3 的永久截图登记从 `fa95d6b` 开始生效。只部署上述主干或查询旧任务，无法复现新任务的落帧结果。

## 朱涛负责的六项

| 事项 | 本次结论 | 对接与证据 |
|---|---|---|
| C1 鉴权与项目隔离 | 无登录凭证返回 401，缺项目头、非成员读产物和发起接管均返回 403 `project-mismatch` | 李东政 · `isolation` |
| 主链 3 步 | 从目标和起始网址发起 `POST /api/runs`，导航、等待、提取 3 步成功，任务最终为 `SUCCEEDED` | 胡梅 · `runs[source=manual]`、页面记录 |
| C2 接管切换 | 模型推理中接管 80 ms、交还 66 ms。导航中接管 448 ms、交还 45 ms，均在 2 秒内 | 胡梅 · `control`、`inFlight` |
| C2 冲突配合 | 同一身份向同一 run 同时发起两次接管，返回 202、409 各一次。控制版本 0 → 1 → 2，未出现重复交权 | 胡梅主责 M2 的多身份争抢。本次只评价 M3 的并发入口和写入顺序 |
| C3 事件与产物 | 三步任务写入 17 条连续事件和 3 张可读截图，序号 5、11、15。前 6 条事件重读一致，3 次动作回放偏差 469、381、530 ms | 刘双根、胡轩齐 · `runs[].images`、`actionLagMs` 和 `usage` |
| C5 Profile 消费 | 未验证的配置被拒绝，返回 400。有效配置 v2 以引用传入会话并恢复本机页面偏好。M3 单测核对传入的 `profileRef` | 胡轩齐、胡梅 · `emptyProfile`、`profile`、`runs[source=workflow]` |

## 如何验证接管与落帧

1. 脚本让本机测试页先接收导航请求，暂不返回页面。确认事件流只有动作发出、尚无本步观察结果，再并发提交两次接管。浏览器仍在导航时，运行应保持 `RUNNING`。
2. 放行页面后，事件依次出现 `agent.observe`、`artifact.screenshot`、`human.takeover`。交还后重新观察，继续等待和提取。完成时重新读取事件，对比接管前与交还前读到的全部字段，检验已发事件保持不变。
3. 通过 `GET /api/runs/{runId}/artifacts?kind=SCREENSHOT` 读取 `agent_run_artifact`。逐项比对事件序号、步骤和对象键，跟随签名跳转读取 JPEG，核对文件头。事件时间为服务器 UTC 毫秒，截图保留 M2 的采集时间。回放偏差按动作时间与前一张录像帧的时间差计算。
4. 另以可控的模型调用复测慢响应。接管后即使立刻交还，旧决策仍作废，已产生的 token 计入总量。停止、超时或版本竞争发生时，状态更新要满足条件更新的状态与版本检查。

## 原始结果和适用范围

| 运行环境 | 主链 runId | 模型中接管 / 交还 | 导航中接管 / 交还 | 主链最大回放偏差 |
|---|---|---:|---:|---:|
| [M3 工作分支](week3-20261223/api.json) | `e89ab46f-3d32-4100-bbf0-8d97d15e4718` | 80 / 66 ms | 448 / 45 ms | 530 ms |
| [M2、M3、M6 组合](week3-20261223/combo.json) | `8bbda8e1-655f-44be-bc70-e37c3d9a1580` | 149 / 90 ms | 429 / 50 ms | 534 ms |

组合测试在隔离目录中使用相同 M3 源码和 Worker，替换为胡梅 `d59c283` 的服务端 M2 包及胡轩齐 `58d1be2` 的 M6 Profile 包，重新构建 Server。未合并同事分支。两轮均使用 Windows、Java 17、无头 Chrome 159、临时 Redis、H2、本机页面和脚本模型。导航请求分别被测试页保留 210、211 毫秒。结果为单次样本，未测 P95，两个本地 runId 无法直接在团队服务器查询。

- [Maven 输出摘录](week3-20261223/maven.txt)显示 Server 253 项、Browser Worker 26 项均通过，其中 M3 91 项。完整构建在 M3 工作分支执行，组合版本单独构建并运行接口联调。前端检查通过，包含 6 条契约、53 个操作及类型检查，Vite 提示部分分块较大。
- [页面结果](week3-20261223/ui.json)覆盖首页选案例、实时画面、三步留证和人工确认。前端提交 `6870903`。首轮真实回放因清单尚未生成而打开空白页，次轮发现自由创建依赖异步案例查询。修复后对第一次清单查询注入“仍在录制”，其后读取真实响应，共查询 3 次。[回放页](week3-20261223/replay.png)定位三个动作，最大偏差 426 ms。自由输入目标无需查询案例库，[人工确认](week3-20261223/approval.png)后任务成功。
- 两轮均保留用量字段供 M6 开发联调。脚本模型只生成模拟 token 计数，不能用其推算正式评测成本。

## 遗留问题与跟进

| 编号 | 尚未验收的内容 | 负责人及下一步 | 建议时间 |
|---|---|---|---|
| M3-01 | 主干仍缺 M3 的步骤截图登记，团队旧环境可能继续看到空产物。旧任务未回填 | 朱涛准备 M3 分支，合入后请刘双根、胡轩齐使用新产生的 runId 复核回放与评测 | 第 3 周内 |
| M3-02 | 接管只测了单实例本地回环。长时间阻塞的动作可能超过 2 秒，等待安全点达 3 秒会拒绝交权。飞书方案 A 仍待确认 | 朱涛与胡梅确认安全点方案，并在共同部署环境实测长动作、两种身份和跨机时延 | 第 3 周对齐，第 4 周复测 |
| M3-03 | 用本机偏好替代登录态，未验证真实登录、过期和重新登录 | 胡轩齐主责，朱涛配合。由测试人员完成首次登录后使用 Profile 引用跑新任务，核对验证结果与过期分支 | 第 4 周 |
| M3-04 | 测试用脚本模型和 H2，未覆盖真实模型、外站及 PostgreSQL | 朱涛在授权环境复测，记录站点、任务编号、成功率和首个失败步骤 | 第 4 周 |
| M3-05 | 当前仓库未找到 M6 官方 v2 submission schema，尚无正式评测提交 | 朱涛已保留各任务状态、步数、耗时、用量和截图序号。待胡轩齐提供版本后按正式字段校验，开发结果与正式成绩分开 | 收到格式后 |
| M3-06 | M2 清单 L10 提到的复跑文件在本地及已抓取历史中未找到，无法确认其脱敏状态 | 朱涛与文件持有人核对来源，原件未核实前不入库，本包不含该文件 | 第 3 周内 |
| M3-07 | 首次页面实测时终态任务显示可回放，录像清单仍为空。[现场截图](week3-20261223/before-replay.png)显示 15 条事件、3 张证据、0 个关键帧 | 朱涛已在 M3 入口增加等待和重试。直达 M4 的路径未改，建议刘双根和胡梅共同确认录像收尾期间的展示 | 第 3 周内 |

## 复测入口

在仓库根目录运行。环境配置见[页面联调记录](M3-第3周页面联调-20261222.md)。需要 Java 17、Node、独立的 Redis 可执行文件、浏览器和前端依赖。脚本为每轮创建本机测试页、随机端口、独立账号与临时服务，Worker 的启动等待上限为 25 秒。

```powershell
npm.cmd run check
.\mvnw.cmd -B -ntp package
node.exe evidence/m3/scripts/replay-smoke.mjs --week3
node.exe evidence/m3/scripts/replay-smoke.mjs --ui --pending-replay
```

本次未改动 OpenAPI、WS 或数据库表结构。M3 控制入口和版本检查见 [ControlService](../../apps/server/src/main/java/com/minibrowser/server/m3/service/ControlService.java)，并发与落帧用例见 [M3RunEvidenceTest](../../apps/server/src/test/java/com/minibrowser/server/m3/run/M3RunEvidenceTest.java) 和 [ControlServiceTest](../../apps/server/src/test/java/com/minibrowser/server/m3/service/ControlServiceTest.java)。
