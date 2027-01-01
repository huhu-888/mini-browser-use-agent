# M3 凭据脱敏与任务控制回归

2027 年 1 月 1 日 · 基于 `26fbadd` 的本地工作区 · 朱涛负责模块

沿用 [12 月 30 日隐私验收](../audit-fixes-20261230/README.md) 的验收条件，本次增加任务文本、页面正文、历史记录、终态结果和下载文件的检查。测试使用本地合成页面和账号。运行实际的 Server、Worker、Chrome、临时 Redis 及 H2，模型由本机脚本替代。

## 涉及的处理环节

| 环节 | 防护与验证 |
|---|---|
| 模型文本 | 任务目标、页面观测、动作历史、提取结果、驳回备注、反馈合并后统一遮蔽可识别的凭据。测试检查公开文本仍在，并校验长度预算 |
| 视觉输入 | 在原有敏感输入框检查基础上，对正文被标为截断或观测文本带有凭据标记的页面停用该帧的模型图片输入。正常页面仍可传图 |
| 运行与事件 | 对模型结果和事件的副本按字段递归处理，先脱敏再写入或生成截断预览。确认原始浏览器动作仍能执行，公开价格、布尔值、键名和业务参数仍可读 |
| 历史及文件 | 查询任务、结果和事件时再次过滤。无法解析的历史内容不回传原文。下载使用查询接口的同一份数据，历史数据库未做批量改写 |

## 实测

- Java 共 **569 项**通过，Server 543 项（含 M3 25 个测试类、313 项）、Worker 26 项。Web 72 项通过。失败、错误、跳过均为 0。契约检查、类型检查和 Web 构建通过。Vite 仍提示分块大于 500 kB。
- [人工接管和 JSON 导出](privacy.json)覆盖运行中和等待确认两条路径。两次均成功接管、输入、归还且读回输入值，控制版本从 1 变为 2。点击到画布可操作分别为 396 和 423 毫秒。两份实际下载的 JSON 解析后均与页面及接口一致，合成敏感字段已遮蔽，普通字段保留。
- 两种测试页面均包含公开对照段落及合成敏感标记。模型替身共收到 6 次包含对照段落的请求，密码页和验证码页各 3 次。敏感标记和私密页图片均为 0。
- [普通页面对照](normal.json)中模型收到 8 次 JPEG 输入。普通任务和人工审批任务均成功。普通任务有 3 张步骤图、9 个回放帧，回放状态 READY。
- [任务控制、工作流和 C5](compatibility.json)中三个常规任务均成功并有回放。未登录和跨项目请求按预期被拒绝，并发接管只有一次获准。合成登录失效用例执行两步后按预期返回 `FAILED / LOGIN_REQUIRED`，测试档案转为 `EXPIRED`，保留 3 张步骤及终态截图。

## 复跑

从仓库根目录执行。使用 Java 17、Node、redis-server、与 Worker 版本匹配的 Chromium 及可解析的 playwright-core。请使用本地独立测试环境，保持 M3_SMOKE_PG_SCHEMA 未设置。Windows 环境可参考 [浏览器准备方式](../takeover-timing-20261227/README.md)。本机使用现有 Maven 缓存中的 Byte Buddy 1.14.19 预加载运行。

```powershell
.\mvnw.cmd -B -ntp -o "-DargLine=-javaagent:$HOME/.m2/repository/net/bytebuddy/byte-buddy-agent/1.14.19/byte-buddy-agent-1.14.19.jar" package
npm.cmd --prefix apps/web test
npm.cmd --prefix apps/web run build
$env:M3_HANDOFF_ROUNDS = '1'
node evidence/m3/scripts/replay-smoke.mjs --handoff --privacy
node evidence/m3/scripts/replay-smoke.mjs --ui --vision --pending-replay
node evidence/m3/scripts/replay-smoke.mjs --week3 --c5
```

## 使用边界

规则覆盖特定字段名、带标签的凭据、请求头和部分 URL 参数。未标注的自由文本、图片像素中的信息仍需人工检查。原始任务定义、本地证据截图与录像的保存策略未变。建议使用登录档案或人工接管处理登录，避免把真实凭据填到任务目标或链接里。本次没有使用团队数据库、真实账号或外部模型，也没有替换正在运行的 Docker 预览。
