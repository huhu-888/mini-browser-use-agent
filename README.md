# Mini Browser Use Agent · monorepo 骨架

> 状态：Week 1 骨架。前端 12 页占位路由齐全，Java 服务可启动，契约单一真源已建。
> 详细分工与边界见 `../01-调研与方案/Mini Browser Use Agent 调研与实施方案.md`。

## 目录

| 路径 | 内容 | 负责人 |
|---|---|---|
| `apps/web` | Vue 3 + Vite + Element Plus 前端（12 页占位路由） | 各模块前端部分 |
| `apps/server` | Spring Boot 3 主服务（任务控制面） | 各模块后端部分 |
| `apps/browser-worker` | Playwright Java 浏览器 Worker | M2 认领人 |
| `packages/contracts` | C1~C6 契约单一真源 + 生成脚本 | 全员，Week 1 冻结 |
| `deploy` | docker-compose 基础设施 | 全员共用 |
| `.github/workflows` | GitHub Actions CI | 组长维护 |

## 环境准备

```bash
git clone https://github.com/huhu-888/mini-browser-use-agent.git
cd mini-browser-use-agent
node -v          # >=18
java -version    # 必须是 17 或 21（Spring Boot 3 要求 17+）
docker -v        # 可选；起基础设施或 Worker 时才需要，且 Docker 守护进程要开着
```

> ⚠️ **JDK 必须自己装，Maven 不用装**（仓库自带 Wrapper）。
> 若 `java -version` 显示 `1.8.x`，说明 JDK 没配好：把 `JAVA_HOME` 指向 JDK 17/21，
> 并把 `%JAVA_HOME%\bin` 放到 PATH 前面，否则 `./mvnw` 会失败。
> Windows 用户用 Git Bash 执行 `./mvnw`；CMD/PowerShell 用 `mvnw.cmd`。
>
> ⚠️ **不用装 Browser Use SDK**。本项目只用 Playwright Java（Maven 自动下载依赖）
> + 模型 API Key（放本地 `.env`）。要在本机跑 browser-worker，需先装一次 Chromium：
> ```bash
> ./mvnw -pl apps/browser-worker exec:java \
>   -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"
> ```
> 用 Docker 起 Worker 时镜像已内置浏览器，不需要手动装。首次构建镜像前，建议在
> `deploy/.env` 写一行 `M2_REPO=<本机 ~/.m2/repository 绝对路径>`（原因见文末「已知边界」）。

### 模型 Key 怎么申请（要跑真实任务时才需要）

统一用**阿里云百炼**，POC 实测走的就是这条，新用户有免费额度：

1. 打开阿里云百炼控制台，开通服务；
2. 左侧「API-Key 管理」→ 创建 Key，复制保存（只显示一次）；
3. 复制 `.env.example` 为 `.env`，把 Key 填进 `DEEPSEEK_API_KEY`。

`.env.example` 里其余两项已配好实测值：`DEEPSEEK_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1`、
`DEEPSEEK_MODEL=deepseek-v4.1-flash`。变量名虽叫 `DEEPSEEK_*` 但走的是百炼接口，这是历史命名，别改。
**Key 只放本地 `.env`，绝不提交、不发群里。** 只想起前后端看骨架的话，不需要 Key。

## 三步跑起来

```bash
# 1. 契约自检（零依赖）
npm run check:contracts

# 2. 前端
npm --prefix apps/web install
npm run dev:web          # http://localhost:5173

# 3. 后端（默认 H2 内存库，零外部依赖）
./mvnw -q -DskipTests package
java -jar apps/server/target/server-0.1.0-SNAPSHOT.jar
# 探活：curl http://localhost:8080/api/health
```

起完整基础设施（PostgreSQL + Redis + MinIO）：`npm run dev:infra`
（在仓库根目录执行；首次会拉镜像，需联网且 Docker 已启动）。

## 前端 E2E（M5 工作流）

```bash
./mvnw -q -DskipTests package   # E2E 的 webServer 要起这个 jar
npm ci                          # 仓库根：装 @playwright/test
npm --prefix apps/web ci
npx playwright install chromium
npm run test:e2e
```

用例从真实页面点一遍「登录 → 建项目 → 建模板 → 运行 → 换参数再运行 → 历史两条」。后端由
`playwright.config.ts` 以 `M5_M3_MODE=mock` 拉起：**不花模型 tokens、不需要 Key 和 browser-worker**，
只把「调 M3」那一跳换掉，登录、鉴权、参数渲染、历史落库都是真逻辑。CI 的 `m5-e2e` job 跑的就是它；
真链路的回归见 `evidence/m5/scripts/m5-demo.ps1`。

`e2e/m5-profile-and-jump-real.spec.ts` 是两条只有真链路能验的用例（Profile 版本失效的引导文案、
「去 M3 查看」跳转），默认跳过。本地先起真实后端与 worker，再：

```bash
M5_E2E_REAL=1 npx playwright test e2e/m5-profile-and-jump-real.spec.ts   # Windows: $env:M5_E2E_REAL='1'
```

## 协作规则

**动手前先读 `COLLABORATION.md`**——那里写清了每个模块的自留地在哪、哪些文件绝对不要改、契约怎么改、撞车了怎么处理。

1. 从 `main` 切 `feature/v0.1/你的名字` 分支，**禁止直推 main**。
2. 改契约先改 `packages/contracts/openapi/v0.1.json`，跑 `npm run gen:types`，提 PR 全员 review。
3. 密钥只放 `.env`（已被 `.gitignore` 排除），**绝不提交**。
4. 每个 PR 必须过 CI（`npm run check` + `./mvnw test`）。

## 已验证（2026-12-02 重新干净克隆复验，JDK 21）

- `git clone https://github.com/huhu-888/mini-browser-use-agent.git` ✅ HTTPS 直接可拉（Public），41 个文件
- `npm run check:contracts` ✅ 6 条契约齐全
- `npm run gen:types` ✅ TS 类型生成正常
- `npm run build:web` ✅ vue-tsc + vite 构建通过（有 1MB chunk 警告，见下方风险）
- `./mvnw test` ✅ 1 个冒烟测试通过（Spring 上下文加载）
- `java -jar server.jar` ✅ 启动后 `/api/health` 返回 UP

## M2 已接上的操作（2026-12-10 端到端实测）

`create` / `get` / `list` / `stop` / `observation` / `control` / `act` / `snapshots` 八个动作
全部在真 Chromium 上跑通过一次完整回路：建会话 → 观察 → `act(navigate)` 进 example.com →
再观察 → `act(click)` 点 "Learn more" 真的跳到 iana.org → 白名单外的导航返
`200 + error.code=NAVIGATION_BLOCKED`（页面没被碰）→ `snapshots` 落一张 85KB 永久存证帧
并回读 200 → `control` 转 HUMAN 后 agent 的 `act` 返 409 → 用旧版本号转让返 409
`session-version-conflict` → 正确版本转回 AGENT。

## M2 实时画面通道（2026-12-10 端到端实测）

`POST /sessions/{id}/ws-ticket`（一次性票据，300s）+
`GET /ws/sessions/{id}/frames?ticket=...`（原生 WebSocket，契约 `packages/contracts/ws/v0.1.md`）
已接上，真 Chromium 实测：

- 换票 → 握手 → 第一帧 `hello{protocolVersion:"0.1",fps:10,control,status,serverTime}`；
  之后是**二进制帧**（13 字节头 `uint8 type + uint32BE frameId + int64BE ts` + JPEG），
  实测 1280×720 空白页约 **11 fps / 6KB 每帧**（目标 10fps，节拍 100ms）。
- 一次性：同一张票第二次握手、不带票、票不是这个会话的 —— 全部 `close(4401)`；
  会话不存在 `4404`、越权 `4403`、连接数超 8 `4429`、终态会话 `1000`。
  **握手先升级再关闭**，否则浏览器只会看到 1006，前端"4401 才重试"的分支永远走不到。
- 背压：每连接最多 1 帧在途；500ms 没 `ack` 就丢帧；5 秒没 ack 降到 5fps 并推
  `status{fps:5}`；慢连接不影响快连接（实测一条不 ack 的连接掉到 1.7fps，另一条仍 10fps）。
- 上行 `input`（人工键鼠）：`version` 不符或 `holder != HUMAN` 回
  `error{session-version-conflict}` **并紧跟一条 `control` 帧**；坐标越界回
  `invalid-argument` 且不碰页面；合法输入真的落到 Playwright（move/wheel/press/insert）。
- 心跳 10 秒一条 `ping`，30 秒没 `pong` 就 `close(1000)`；`ping/pong/ack` **不续期**空闲计时。
- 人接管后掉线：最后一条连接断开 30 秒后控制权自动交还 AGENT（走 CAS，version+1，
  reason=`timeout_auto_release`），实测 1.5 秒时仍归人、31 秒后回 AGENT/2。
- `stop` 先广播 `status{STOPPED}` 再 `close(1000)`——先关前端就只会看到"莫名断线"并去重连。

还差录像链路的两个读接口（`/recording`、`/recording/frames`）：worker 侧采帧逻辑还没有，
`SessionDtos.Recording` 也还缺 manifest/startedAt/durationMs 等字段，M4 的回放页要等这条链。

## M2 录像与回放（2026-12-10 端到端实测）

`GET /sessions/{id}/recording` + `GET /sessions/{id}/recording/frames` 已接上，
采帧由 server 侧的 `RecordingPump` 按会话的 `recording.fps`（默认 2）从 worker 拉，

**不新增任何列、不改契约**。真 Chromium 实测（2fps、录 5 秒）：

- 建会话即 `recording{status:"RECORDING", startedAt, retentionUntil}`；
  `startedAt` **恒等于 `readyAt`**——时间轴零点复用库里已有的那一列，所以它能扛住进程重启。
- 收尾：`frameCount=9`、`durationMs=5223`、`manifestKey=rec-<sid>-manifest.json`、
  `manifestUrl` 是 **1 小时**签名地址（截图那档是 5 分钟）。
- 清单 `{version:1, startedAt, durationMs, frames:[{offsetMs, frameKey}]}` 与接口字段**同源**：
  `frames.length == frameCount`、`offsetMs` 严格递增且 ≤ `durationMs`、第一帧 571ms。
- 分页：`limit=3` → `nextAfterOffsetMs` = 本页末条 offsetMs **原值不 +1**，第二页严格大于、
  两页无重复；默认 `afterOffsetMs=-1` 能取到第一帧；`hasMore=false` 时游标字段**整个消失**。
- 错误码：越权 `403 project-mismatch`；不存在的会话是 **`404 recording-not-found`**
  （不是 `session-not-found`，否则 M4 会去重建一个本来能读的录像）；`limit=501` / `afterOffsetMs=-2` /
  `limit=abc` 都是 `400 invalid-argument`（**不静默截断**，非整数也不是 500）。
- 并发：录像 2fps 与 WS 帧通道同时跑，实测 **WS 9.3fps + 录像 1.8fps**（目标 10 / 2），
  两条都是"排在会话线程上的截图"，没有互相拖垮。
- 留存：`ObjectStoreJanitor` 改成两档——24h 档保留 `snap-` 与 `rec-`/`recf-`，
  30 天档只保留 `snap-`。**不改这一条，录像会在第 24 小时被静默删掉。**

`./mvnw -pl apps/server test` 现有 67 个测试：14 个 control/act/snapshots 规则用例
（版本不符/帧过期/控制权在人手上不得碰页面、业务失败走 200+ok=false、白名单按域名后缀匹配挡掉
evilexample.com、存证帧永不被 24h 清理、worker 起不来时只记日志不假装落库），11 个 WS 握手/上行帧用例（4401/4403/4404/4429/1000 各一条、
hello 字段、降帧与纠偏帧），4 个票据用例（一次性/过期/上限淘汰/空票），16 个录像用例
（key 编 offsetMs、清单同源、0 帧也 READY、游标不 +1、默认不丢第一帧、limit 越界、404/403/留存过期、
重启后「接着录 + 补写清单」），11 个对象存储用例（签名/穿越/清理/三档留存/列前缀），
5 个契约生成物用例（`errorCode` 不是 `JsonNullable`、`ErrorCode` 31 个码保留 kebab 原值、
`required + nullable` 的 `retentionUntil` 是 `Long` 且无 `@NotNull`、`SessionStatus` 五值、生成包与手写包不冲突）。

> 坑已修复：父 POM 用 `spring-boot-dependencies` 导入而非继承 `spring-boot-starter-parent` 时，
> 子模块必须显式绑定 `spring-boot-maven-plugin` 的 `repackage` goal，否则打出的 jar 只有 4KB、
> `java -jar` 起不来。两个子模块 pom 已加 executions。

## 契约 → Java 模型（2026-12-10 接入 openapi-generator）

`apps/server` 的 `generate-sources` 从 `packages/contracts/openapi/v0.1.json` 生成 **75 个 model 类**
到 `target/generated-sources/openapi`，包名 `com.minibrowser.server.contract.model`。
**生成物不入库**，构建时现生成。

### 只生成 model，不生成 api、不替换手写 DTO

一期目的只有一个：让契约里的类型约束在编译期真的落地。生成 api 会逼着 Controller 改成
`implements` 接口再转 DTO，改动面覆盖全部测试；直接换手写 DTO 又是十个文件一起翻。所以现在是
「生成物与手写 DTO 并存、两条路分开走」，将来可以一次只换一个类。

### 四个不能随手改的配置

| 配置 | 值 | 改了会怎样 |
|---|---|---|
| `openApiNullable` | `false` | 默认 `true` 时所有 nullable 字段变 `JsonNullable<T>`，多一个 `jackson-databind-nullable` 运行时依赖，取值要 `x.getX().orElse(null)` |
| `useJakartaEe` + `useSpringBoot3` | `true` | 退回 `javax.*` 注解，Spring Boot 3 下编译不过 |
| `annotationLibrary` / `documentationProvider` | `none` | 否则生成 swagger/springdoc 注解，白背两个依赖 |
| `generateApis` / `generateSupportingFiles` | `false` | 会生成 `ApiClient`/`ApiException`，并且让 66 个 model 都 `import` 它们（第一次用 `java` generator 就是这样编译失败的） |

### 还有一处不在 pom 里，同样不能改：Dockerfile 必须 COPY 契约

`inputSpec` 指向 `${project.basedir}/../../packages/contracts/openapi/v0.1.json`，也就是仓库根下的
`packages/contracts/openapi/`。`apps/server/Dockerfile` 因此显式多了一行
`COPY packages/contracts/openapi ./packages/contracts/openapi`。

这行看起来像"没人用的多余 COPY"，其实删了必挂 —— 2026-12-10 首次提 PR 就这么踩过一次：CI 的
`check` job（跑 `./mvnw -B test`）全绿，只有 `Docker images` 的 server 那个 job 红，原因只是镜像
里没有契约文件，`generate-sources` 直接报
`Could not find /app/packages/contracts/openapi/v0.1.json on the classpath`。
两个构建入口的 context 都是仓库根（`docker-build.yml` 的 `context: .` 与
`deploy/docker-compose.yml` 一致），仓库根也没有 `.dockerignore`，所以路径能取到。

**只拷 `openapi/` 这个子目录、不拷整个 `packages/`**：后者含 `node_modules` 和前端构建产物。

### 实测与预期的一处差异（要知道）

预期是 `@Nullable String`，**实际是 `ErrorCodeEnum errorCode = null`** —— inline enum 会生成嵌套
enum，这是 generator 的固有行为、不是配置错。两者都不是 `JsonNullable`，null 都直接表达，所以
验收点（"不要包装类型"）达成，只是类型更严格。

**将来 M2 真要消费 `TaskEvent` 时，必须开 `enumUnknownDefaultCase`**：否则 M3 往契约里加一个新码、
M2 没重生成那天，Jackson 读到未知枚举值会直接抛错。现在 M2 不消费它，所以先不开 —— 开了等于把
"未知值"静默变成 `UNKNOWN`，反而把契约漂移藏起来。

### 怎么验

```bash
./mvnw -pl apps/server generate-sources   # 应产出 75 个 model，BUILD SUCCESS
./mvnw -pl apps/server test               # 67 绿，其中 5 条守生成物
```

首次跑会下载 `openapi-generator-maven-plugin`（约 30MB，本机实测 91 秒）；之后有本地缓存，约 10 秒。

## 已知边界与风险（骨架阶段）

- **前端包体积 1MB**：Element Plus 全量引入导致，骨架阶段不优化；Week 2 各模块做完页面后按需引入再拆包。
- **Java DTO 未自动生成**：~~需 Week 1 补 openapi-generator~~ —— 2026-12-10 已接入，但只生成 model、
  不替换现有手写 DTO（两边并存，见上文「契约 → Java 模型」）。手写 DTO 仍禁止脱离契约自造字段。
- **Worker 会话是内存 Map**：进程重启即丢失，恢复靠 server 侧 READY + worker 失联检测。
- **控制权 CAS 不用 Redis**（2026-12-10）：`control_version` 就在 `browser_session` 表里，
  转让是一条 `UPDATE ... SET version = version + 1 WHERE id = ? AND version = ?`，
  受影响行数为 0 就返 409。加一层 Redis 只会多一个"缓存和库不一致"的失败模式，
  而一期的会话量（单 worker 4 个）根本不需要它。worker 始终是无状态执行手，不做权限判断。
- **WS 帧协议不进 OpenAPI，真源是 `packages/contracts/ws/v0.1.md`**：帧是裸二进制，
  OpenAPI 表达不了。上行 `InputEvent` 的字段仍以 OpenAPI 为准，两边边界写在 ws 文档第 0 节。
- **`status` 帧多了一个 `fps` 字段**（契约外的扩展）：契约 §4 第 4 条要求降帧时"推一条 status 提示"，
  但 §7.1 给 `status` 定义的负载只有 `{status, failReason?}`，没有任何地方能表达"你被降帧了"。
  加一个可选字段是老客户端天然忽略的；**ws/v0.1.md 需要补一行说明**（待组长确认后再动真源）。
- **降帧是单向的**：掉到 5fps 之后不会自己升回去，恢复要重连。契约没给恢复条件，
  凭空造一个"连续 N 帧 ack 就恢复"会让降帧在临界点来回抖。要改这条得先改契约。
- **`ws-ticket` 只做了两道校验里的第二道**：契约要求「① JWT 主体有效 ② 主体+projectId 反查归属」，
  但 server 里 M1 的鉴权一行都还没有（`m1` 包只有 package-info，全仓无 JWT 过滤器），
  ①无处可做。Controller 已经接住 `Authorization` 头、服务层留了参数位，M1 落地只改方法体。
  现状含义：**同项目内任何持有 projectId 的调用方能订阅任意会话画面**（一期可接受，但不是零风险）。
- **前端页面都是占位**：路由与 meta.module 已固定，认领后只替换 component，别改路径。
- **录像帧的 key 是单段的、目录是平铺的**：`recf-<sid>-<offsetMs 九位>.jpg`，没有子目录。
  这是对象存储 key 形状的硬约束（`/media/{key}` 只有一个 path 变量），换来的是"列目录就能重建时间轴"；
  代价是同一目录里对象数会随录像线性增长。`LocalFileObjectStore.list` 每次扫一层目录，
  万级对象时是毫秒级——真到十万级要换 MinIO 或改成按 `rec-<sid>-` 前缀分桶。
- **录像清单在每次分页时读一次盘**：不做缓存。清单可能几百 KB，但一天也没几个读者；
  而缓存引入的失效逻辑会让"回放少最后几秒"变成一个没人能归因的 bug。
- **`recording.fps` 不落库**：建会话时传的 fps 只活在 recorder 里，进程重启后回到默认 2。
  影响只是"重启前后采样密度不同"，时间轴仍然对得上（offsetMs 由绝对时间算）。
  要持久化得加列，而那条"恰好 31 列"的断言就得跟着改——等真有人需要再动。
- **录像与 `browser_session` 是同一行**：契约要求「recording 记录自带 projectId 冗余列」，
  而本实现里两者本来就在同一行、同一个 `project_id`，不可能分叉。代价是**会话行不能删**；
  一期没有任何代码删会话行（契约里会话终止后长期保留，报告要按它统计）。
- **重启续录只在持久库下有意义**：默认 profile 是 H2 内存库，重启之后连会话行都没了
  （`RecordingService.recover` 自然扫不到东西）。验收/长任务用的是 postgres profile。
- **`create` 失败不留记录，这是定案不是待修（2026-12-10 定）**：`SessionService.create` 带
  `@Transactional`，worker 起不来时抛 `ApiException`（`RuntimeException`）→ 连那条刚 save 的
  会话行一起回滚，库里查不到。**这正是契约要的**：create 的 404/409/410/503 都写着「未创建可执行
  会话、不占用并发额度、响应体不含 sessionId、调用方不需要调 stop」。所以 catch 里不再做
  `setStatus("FAILED")` + `repo.save` —— 那些赋值一样会回滚，写着只会让读代码的人以为落了库
  （2026-12-10 之前就是这样，注释在撒谎）。启动失败的抓手改成 503 message 里的会话 id（对 M2 日志）。
  **已否掉 `@Transactional(noRollbackFor = ApiException.class)`**：那等于把 create 的语义从
  「要么成功、要么没有」改成「半成功」，而且留下的行调用方根本没有 id，只能翻库才看得见。
- **`SessionResponse.wsUrl` 一期不返回**：契约里它可选（不在 required），M2 从不填。帧通道地址与票
  统一走 `POST /sessions/{id}/ws-ticket`（同时给 `wsUrl` + 5 分钟一次性 `ticket`）。2026-12-10 已把
  契约里那句自相矛盾的描述（原写「带一次性 ticket 的 WS 地址」，与 `WsTicket.wsUrl` 的「不含 ticket」
  打架）改成实情。
- **Docker 镜像已实测可构建**（2026-12-09）：`deploy-server`（540MB）与 `deploy-browser-worker`（2.05GB）都能在本机构建；worker 镜像内 Chromium 实跑通过（headless 渲染正常、依赖无缺失、应用 2.2s 起在 8081）。
  构建 worker 前**建议**在 `deploy/.env` 写 `M2_REPO=<本机 ~/.m2/repository 绝对路径>`：`driver-bundle` 是 165MB 单文件，容器内直连 Maven Central 会在 13MB 处断流；配了就走宿主缓存，实测 maven 阶段 0 下载。不配也能构建，只是要联网硬拉。
  另：`eclipse-temurin:17-jre` 是浮动 tag，2026-12-09 已指向 Ubuntu 25.10，`libasound2` 改名 `libasound2t64`；Dockerfile 里改成了「固定名先装、改过名的逐个试」，发行版换代不用再动它。
- **docker-compose 密码是开发默认值**：部署到公网前必须换掉。
