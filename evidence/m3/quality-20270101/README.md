# M3 执行与前端轮询回归记录

2027-01-01 在 Windows、JDK 17、Node 24 和 Chrome 159 上验证。本轮基线为 [上一轮精简结束时](../refactor-20270101/README.md) 的本机工作树快照，含未提交改动。直接与 Git 提交 `26fbadd` 比较还会计入此前的重构。

## 可复现的变化

| 指标 | 本轮改动前 | 本轮改动后 | 测量边界 |
| --- | ---: | ---: | --- |
| 事件分页单轮请求数 | 500 | 1 | 持续返回空数组、游标 0 和 `hasMore=true`。用相同的 Vue 测试分别加载两个版本，统计首次轮询的 fetch 次数 |
| 连续控制权冲突时发出的动作数 | 30 | 5 | 业务响应报告冲突，或与 HTTP 409 交替。测试任务步数上限为 30，纯 HTTP 409 原本就在第 5 次停止 |
| 执行器最长方法 | 375 行 | 36 行 | JDK 源码解析，含内部类、构造器和抽出的 `ActionFeedback`，声明到右花括号均计入 |
| 主循环 `runLoop` | 375 行 | 11 行 | 主循环负责启动、等待、调度与退出。状态和决策细节分配给单次执行对象 |
| M3 生产源码 | 11,146 行 | 11,159 行 | 沿用[统计脚本](../refactor-20270101/count.mjs)的四个目录。相较精简前 22,357 行仍少 50.09% |

请求数仅代表指定异常场景。方法长度衡量逻辑拆分的跨度，不能据此推算整体质量或正常请求速度提高了多少倍。

## 行为与测试

| 位置 | 本次覆盖 |
| --- | --- |
| [执行循环](../../../apps/server/src/main/java/com/minibrowser/server/m3/run/RunExecutor.java) | 每个运行独立管理历史、预算和一次性审批。迟到决策只核算用量。创建会话缺少编号时记录失败，避免盲目重发。启动读取失败时清理凭据，绑定失败时释放会话 |
| [冲突处理与审批](../../../apps/server/src/test/java/com/minibrowser/server/m3/run/M3RunEvidenceTest.java) | HTTP 409、带服务前缀的冲突码和业务冲突共享计数，其他动作结果重置计数。在内存 H2 拒绝写入确认事件，检查版本回滚、归还控制权和唯一终态事件 |
| [动作参数](../../../apps/server/src/test/java/com/minibrowser/server/m3/agent/ActionCommandTest.java) | 从模型 JSON 解析到 M2 命令构造，涵盖输入、选择、等待、滚动的别名与优先级，保留空串、零和 false。越界或非整数节点编号应被拒绝 |
| [事件流](../../../apps/web/src/composables/m3/__tests__/runEventsLifecycle.test.mjs) | 整页校验后再更新游标。错误运行、页内混入其他运行、缺页、超前及停滞游标都从原位置恢复。正常增量页只排序新增事件 |
| [任务详情](../../../apps/web/src/views/M3/__tests__/approvalReplay.test.mjs) | 主动刷新取消旧定时器，忽略切换任务后的迟到响应。编号不匹配时保留有效快照，404 时清空快照并停表 |

本轮增加 29 项自动化测试。改动前先跑的执行流程、动作参数、前端轮询三组分别有 4、9、6 项失败。另用相同的持续空页用例对比两个版本。参数化用例各自计数，同一问题可能触发多个用例。

最终 Maven 打包通过，Server 563 项（含 M3 333 项）、Worker 26 项，Web 84 项，共 673 项，失败和跳过均为 0。契约检查、Vue 类型检查、生产构建和 `git diff --check` 均通过。Vite 提示应用主包 1,397.19 kB，超过 500 kB 阈值。用 Spring ASM 比较本轮前后 M3 的公开类以及这些类的 public、protected 字段和方法，两组各 1,125 个条目，签名差集为空。

## 本机链路

使用隔离的 H2、Redis、Server、Worker、无头 Chrome 和脚本模型。另用拦截测试响应的页面验证桌面与手机尺寸下的交互。不使用团队数据库、外部模型或真实账号。结果仅覆盖本机测试场景。

| 场景 | 最终构建的[实测摘要](checks.json) |
| --- | --- |
| 案例、手动和工作流任务 | 三条任务全部成功，回放均为 READY，分别有 7、8、5 帧 |
| 视觉与回放 | 8 次 JPEG 请求，11 帧回放。导航、等待、提取的跳转偏差分别为 414、97、2 毫秒，另检查了 3 次回放生成中的状态 |
| 接管与归还 | 运行中和等待确认时各测一次，点击至可操作分别为 360、418 毫秒。键鼠输入、归还后重读和脱敏导出一致性均通过。并发接管返回一次 202、一次 409 |
| 登录状态 | 退出登录后按预期以 LOGIN_REQUIRED 结束，档案更新为 EXPIRED，保留 3 张截图 |
| 隐私与隔离 | 密码页与验证码页各 3 次请求，检测到的敏感标记和私密页面图片均为 0。匿名读取返回 401，缺少项目和跨项目读写返回 403 |
| 界面 | 宽度 390、1280 像素，过期确认和切换项目后的写入均为 0。人工接管专用场景无批准按钮，1、9、45、100 步时间线抽测未漏选 |

## 复跑

从仓库根目录执行。Maven 命令使用本机离线缓存与已有 Byte Buddy 代理。浏览器脚本需要 redis-server、playwright-core 和 Worker 对应的浏览器，具体前置条件见[上轮复跑说明](../refactor-20270101/README.md#复跑)。前后对照需保留两份独立源码快照。

```powershell
$run = 'apps/server/src/main/java/com/minibrowser/server/m3/run'
java evidence/m3/quality-20270101/MethodSizes.java "$run/RunExecutor.java" "$run/ActionFeedback.java"
node evidence/m3/refactor-20270101/count.mjs
.\mvnw.cmd -B -ntp -o "-DargLine=-javaagent:$HOME/.m2/repository/net/bytebuddy/byte-buddy-agent/1.14.19/byte-buddy-agent-1.14.19.jar" package
npm.cmd --prefix apps/web test
npm.cmd run check
$env:M3_HANDOFF_ROUNDS = '1'
node evidence/m3/scripts/replay-smoke.mjs --handoff --privacy
node evidence/m3/scripts/replay-smoke.mjs --week3 --c5
node evidence/m3/scripts/replay-smoke.mjs --ui --vision --pending-replay
node evidence/m3/scripts/ui-decision-replay.cjs
```
