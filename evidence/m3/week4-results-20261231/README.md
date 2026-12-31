# M3 第四周修复与真实链路复验

2026 年 12 月 31 日 · 朱涛负责模块 · 本机验收

**三条任务全部成功。** 三份导出 JSON 均已逐项核对，和页面、运行接口、PostgreSQL 保存的结果一致。两个指定字段任务均返回 `docLabel`、`headingText`、`landingAddress` 三个字符串，无缺漏或额外字段。三个任务的最终步骤列表均与实际执行动作数一致。

## 实际运行结果

| 场景 | 服务端耗时 | 已执行 / 展示 | 事件 | 截图 | 回放帧 | JSON 导出 |
|---|---:|---:|---:|---:|---:|---:|
| 首页案例改参 | 4.295 秒 | 1 / 1 | 7 | 1 | 5 | [56 字节](case-result.json) |
| 指定字段 · 无主标题 | 3.844 秒 | 1 / 1 | 7 | 1 | 5 | [99 字节](fields-result.json) |
| 指定字段 · 有主标题 | 3.835 秒 | 2 / 2 | 11 | 2 | 6 | [126 字节](heading-result.json) |

- 登录后的新用户从首页案例进入，修改读取内容后至结果面板出现耗时 6.383 秒。计时为自动化操作，不含注册和人工阅读。
- 三条任务均显示实时画面。合计 25 条事件、4 张截图、16 个回放帧，记录用量 9,877 tokens。所有截图均加载成功，回放均为 READY 并能进入、加载首帧。未测回放定位误差。
- 已读取 [真实浏览器测试记录](evidence.json) 和 [数据库只读核对结果](database.json)。事件仅保留序号、类型、动作、步骤和状态，不含身份凭据或完整模型对话。记录时间使用 UTC。

- 首页案例 `0383332f-76e9-486f-bd54-38669e2ce2e0` · [运行画面](case-live.png) · [详情与时间线](case-detail.png) · [窄屏结果](case-mobile.png)
- 缺少主标题 `5d512ea7-1b08-455f-9904-be7d5eac45a2` · [运行画面](fields-live.png) · [详情与时间线](fields-detail.png) · [窄屏结果](fields-mobile.png)
- 有主标题 `fdc9c446-1565-4562-87eb-bbd3dfaa3557` · [运行画面](heading-live.png) · [详情与时间线](heading-detail.png) · [窄屏结果](heading-mobile.png)

## 修复前后

| 问题 | 修复前 | 修复与验收 |
|---|---|---|
| #10 结果导出 | 只有截图下载，点击得到 JPG | 在结果标题旁新增「导出 JSON」，与「下载截图」分开。实际点击后解析文件，核对名称、键名、类型和原值。截图下载仍为 JPEG。空结果和已截断结果不提供完整导出 |
| 页面标题误填为正文主标题 | example.com 的网页标题被重复填到正文主标题 | Worker 在同一帧读取可见一级标题，优先正文 main，独立于网页 title。没有可见一级标题时导出空字符串，界面显示「未提取到内容」。旧 Worker 未提供观测时也不猜测 |
| 任务完成后多一行「步骤开始」 | 执行 2、12 步时显示了第 3、13 步开始 | 成功终态的步骤列表只去除末轮没有动作、观测和截图的决策占位。实际动作、失败、等待确认、停止及原始诊断事件保留。桌面检查步骤列表，390 像素宽度另查结果区和导出按钮 |

### 输入和对照

1. 首页选择「读取网页标题」，改成「正文主标题」。检查案例标识、网址和预览目标带入创建表单。[案例表单](case-form.png)
2. 对 https://example.com/ 提交下面的任务。浏览器读到网页标题 Example Domain，没有可见一级标题。结果保留完整网址，正文标题为空。[指定字段表单](fields-form.png)
3. 用同样的字段要求访问临时静态对照页。网页标题是 Garden Guide，页头另有 Garden Club，正文隐藏标题为 Invisible，正文可见一级标题为 Spring Calendar。实际返回 Garden Guide 和 Spring Calendar，排除了照抄网页标题、取隐藏内容和始终返回空值。[对照表单](heading-form.png)

> 打开 https://example.com/ 并读取页面，最终结果只返回三个顶层字符串字段，键名严格为 docLabel（页面标题）、headingText（正文主标题）、landingAddress（浏览器最终完整网址），不得增加或改名。

两条 example.com 任务访问公网。图书站预检曾返回 503，故第三条使用本机临时页面，复跑时会重新生成，端口可能不同。三条任务都使用真实 Chrome、Worker、模型服务和 PostgreSQL，未模拟模型响应。使用独立测试用户和项目，未写入个人项目。团队部署环境未复测。

### 校验边界

- 当用户按示例使用「键名严格为」或「字段名严格为」声明可完整识别的扁平清单时，服务端检查键集合。明确要求「字符串字段」时同时核验类型。校验失败沿用已有模型纠正次数。正文主标题按当前帧观测取值。自由文本、跨页面摘要和任意嵌套 JSON 不承诺通用 schema 校验。
- 正文主标题支持可见 h1 或 role=heading 且 aria-level=1 的元素。C2 观测新增可选 mainHeading。超过 500 字符或无法观测时不传该值。新代码需要 Server、Worker 一起更新才能读到真实标题。
- 导出的内容为已保存的完整结果对象。未改变历史数据、结果持久化上限或回放原始事件。截图是页面证据，不是 JSON 的替代品。

## 自动化与复跑

基于 main `de9630a` 的本地修复工作区。前端 72 项、Server 538 项、Worker 26 项通过，零失败、零跳过。Server 包含 M3 模块 308 项。契约自检、TypeScript 检查和 Vite 构建通过。构建仍提示主包大于 500 kB。关键用例覆盖字段缺失、多余字段、类型错误、纠错后落库、标题为空、统计类目标、长列表导出、截断数据保护和终态步骤过滤。

较早一轮的脚本误将独立 pageTitle 键中的网页标题判为主标题误填。修订后只检查首页案例的主标题字段，指定字段任务仍严格比对整个对象。两轮历史下载文件均通过新断言复核。本表只统计最终脚本的最新一次实跑。

运行目录为仓库根目录。先启动更新后的服务和前端，准备 Chrome、playwright-core、模型配置和允许注册的测试环境。脚本会创建本地账号和项目，提交三个真实任务并消耗模型额度。脚本默认连接 localhost:5173 和 127.0.0.1:8081，Docker Desktop 的 Worker 通过 host.docker.internal 访问临时页。若 Worker 直跑在本机，可设置 M3_LOCAL_WORKER=1。

```powershell
npm.cmd run check
npm.cmd --prefix apps/web test
.\mvnw.cmd -B -ntp package
$env:M3_WEEK4_LIVE = '1'
node --test evidence/m3/scripts/week4-results.test.mjs
```

如仅核对已保存的验收数据，无需网络和模型。执行以下命令可对比结果 JSON、接口与界面记录、时间线、截图和回放状态。

```powershell
$env:M3_WEEK4_LIVE = '0'
$env:M3_WEEK4_EVIDENCE = 'evidence/m3/week4-results-20261231'
node --test --test-name-pattern "M3 stored runs" evidence/m3/scripts/week4-results.test.mjs
```

复跑脚本见 [week4-results.test.mjs](../scripts/week4-results.test.mjs)。本机首次全量 Java 测试卡在 Mockito 动态挂载，改用 Maven 缓存中的 Byte Buddy 1.14.19 作为测试 JVM 启动参数后完整通过。没有跳过失败用例。
