# M3 代码精简与回归记录

2027-01-01 在 Windows、JDK 17、Node 24 和无头 Chrome 159 上验证。基线为 `26fbadd` 工作树在本次重构前的本机快照，包含尚未提交的脱敏改动。直接与该提交比较会包含之前的工作。

## 代码量

| M3 生产源码 | 重构前 | 重构后 | 减少 |
| --- | ---: | ---: | ---: |
| Java 服务端 | 9,885 | 5,699 | 42.35% |
| Web 页面、API 和组合函数 | 12,472 | 5,447 | 56.33% |
| 合计物理行 | 22,357 | 11,146 | 50.15% |
| 估算非空、非注释行 | 19,184 | 10,688 | 44.29% |

按 [统计脚本](count.mjs) 列出的四个目录计算，含新增的任务监控组合函数，生产文件从 130 个变为 131 个。排除测试、配置、文档和生成文件。服务端 POM 另增 15 行，计入这部分增量后仍减少 50.08%。[逐文件对照](lines.csv) 保留两种口径的明细。

行数变化同时来自逻辑复用、生成样板方法、合并注释和排版。CSS 从 4,959 行变为 1,140 行。样式声明和选择器顺序经 PostCSS 比对，模板重排经过 Vue 编译结果比对。非空行估算通过正则移除注释，无法衡量逻辑复杂度。

## 主要改动

- 停止、成功、失败、驳回达上限和登录配置失效共享终态写入。状态竞争、失败序号、事务提交后的副作用保留原来的分支约束。
- 合并动作构造、观测格式化和事件字段组装。导航和等待继续传递观测 ID，旧观测接口仍使用整段字符预算。
- 详情与审批共用任务读取、过期响应丢弃和轮询。截图查询按场景保留审批命中即停、详情按序号去重、预览过滤视频的行为。
- Lombok 由 Spring Boot BOM 管理，用于属性访问器、构造器和日志字段。JDK 17 构建通过，服务端可执行 JAR 内未包含 Lombok。用 ASM 比对编译产物，公开类及公开、受保护成员的 1,125 项名称与签名一致。

## 测试结果

| 项目 | 结果 |
| --- | --- |
| Maven package | Server 543 项含 M3 313 项，Worker 26 项，失败、错误和跳过均为 0 |
| Web | 75 项通过，含 3 项新增截图分页回归。契约、类型检查、生产构建通过，Vite 仍有主包超过 500 kB 的提示 |
| 任务与回放 | 案例、自由目标、工作流均完成，回放均就绪。视觉链路包含 8 次 JPEG 请求、9 帧录像和 3 次生成中状态检查 |
| 接管、归还与脱敏 | 运行中及等待确认时各验证一轮。键鼠输入、归还后重读、脱敏导出一致性均通过。敏感标记、私密页面图片外发计数均为 0 |
| 登录与隔离 | 登出后任务按预期以 LOGIN_REQUIRED 结束，档案变为 EXPIRED。匿名读取返回 401，缺少项目及跨项目读写返回 403。并发接管得到一次 202 和一次 409 |
| UI 回归 | 390 × 844 和 1280 × 720 两种尺寸。过期确认、切换项目后的写入均为 0，人工接管专用场景无批准按钮。1、9、45、100 步时间线抽测未漏选 |

[链路结果摘要](checks.json) 仅保留测试字段。真实浏览器、临时服务、H2、Redis 和本机脚本模型共同运行。独立 UI 脚本使用拦截的测试响应。未连接团队数据库、外部模型或真实账户。结果覆盖表中场景，未验证线上高并发、外部模型稳定性或所有潜在缺陷。

## 复跑

在仓库根目录执行。浏览器脚本依赖可用的 `redis-server`、`playwright-core` 和 Worker 所需的 Chromium。若使用独立工具目录，设置 `NODE_PATH` 和浏览器路径。运行前确认未启用外部 PostgreSQL 测试配置。

```powershell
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

本轮 Maven 使用已缓存的依赖和 Byte Buddy 代理。没有离线缓存时先执行正常的 Maven 依赖解析。统计脚本接受可选的工作树根目录作为第一个参数，方便对照重构前快照。
