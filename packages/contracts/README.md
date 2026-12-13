# 共享契约包

**唯一真源**：`openapi/v0.1.json`。C1~C6 六条契约的字段定义都在这里。

## 规则

1. 前端 TS 类型、后端 Java DTO 都由本文件生成，**禁止手写副本**。
2. Week 1 冻结后，改字段必须改本文件 + 提 PR + 全员 review，不允许在各自分支私改。
3. 改完真源后运行 `npm run gen:types` 重新生成前端类型。

## 错误码规则（2026-12-07 冻结）

错误码**不占 C1~C6 中任何一条**，它是 `components.schemas` 下的公共结构，由维护真源的人冻结「容器 + 规则」，各模块在自己的前缀下追加具体码。

### 六条硬规则

1. **只追加，不删除、不改名。** `ErrorCode` 会生成为前端字面量联合类型，删一个值等于删掉接口的破坏性变更。
2. **kebab-case + 域前缀。** 格式 `^[a-z][a-z0-9]*(-[a-z0-9]+)*$`，通用码不带前缀。
3. **`code` 必填，`type` 与 `code` 严格一致**：`type === 'urn:minibrowser:error:' + code`。两处各写各的等于没有约束。
4. **每个码必须在本 README 的码表里有一行**，写清「什么情况下出现 + 客户端该做什么」。`npm run check:contracts` 会断言枚举值与码表一一对得上。
5. **通用码锁死，不许自造同义词。** 参数错误用 `invalid-argument`，缺 token 用 `unauthenticated`，未预期异常用 `internal`。不许出现 `bad-request` / `param-error` / `unauthorized` / `server-error`。
6. **一个码固定一个 HTTP status**，不同客户端动作才允许拆成两个码（例：`profile-not-verified` 与 `profile-login-required` 都是 409，但前者是"去验证"、后者是"去重登"，动作不同所以分开）。

废弃码不删值，在码表里标 `DEPRECATED since x.y`。

### 前缀分配

前缀决定「这个码归谁定」，**一个码只能落在自己的前缀下**。表里列出了全部在用和已预留的前缀，新增前缀要在这里加一行，别自己发明。

| 前缀 | 归属 | 现有码 / 预留 |
|---|---|---|
| `invalid-` | 组长（通用，锁死） | `invalid-argument` |
| 无前缀 | 组长（通用，锁死） | 只有 2 个：`unauthenticated`、`internal` |
| `project-` | M1 | `project-mismatch` |
| `auth-` | M1 | `auth-email-taken`、`auth-invalid-credentials`、`auth-too-many-attempts` |
| `session-` | M2 | `session-not-found`、`session-state-conflict`、`session-version-conflict` |
| `observation-` | M2 | `observation-stale` |
| `worker-` | M2 | `worker-capacity-exhausted`、`worker-unavailable` |
| `media-` | M2 | `media-url-invalid`、`media-not-found` |
| `control-` | M2 | 预留（控制权转移的专用码），暂无 |
| `run-` | M3 | `run-not-found` |
| `queue-` | M3 | `queue-full` |
| `task-` | M3 | `task-not-found` |
| `event-` | M3 | 预留（事件校验类），暂无 |
| `artifact-` | M4 | `artifact-not-found` |
| `recording-` | M4 | `recording-not-found` |
| `profile-` | M6 产出；其中 409 的三个码由 **C2 真源**定义 | `profile-version-invalid`、`profile-not-found`、`profile-deleted`、`profile-version-conflict`、`profile-login-required`、`profile-not-verified`、`profile-ref-invalid`、`profile-storage-invalid` |
| `storage-` | M6 | `storage-ref-expired`、`storage-ref-consumed`、`storage-ref-invalid` |
| `eval-` | M6 | `eval-run-not-finished`、`eval-run-state-conflict` |
| `workflow-` | M5 | `workflow-not-found` |

**已知错位（待 M1 网关上线后迁移）**：`unauthenticated` 与 `project-mismatch` 语义上属 M1，目前由 M2 的接口输出。M1 网关接入后由 M1 统一产，M2 不再自产 401/403 的这两个码。

### 码表

| code | HTTP | 什么时候出现 | 客户端该做什么 |
|---|---|---|---|
| `invalid-argument` | 400 | 参数校验失败：长度、格式、范围、必填缺失 | 修参数，不重试 |
| `unauthenticated` | 401 | JWT 缺失 / 过期 / 签名错误 / 主体不可解析 | 刷新 token 或跳登录，重试一次；仍失败则放弃 |
| `project-mismatch` | 403 | `X-Project-Id` 与 token 主体不一致，或访问了不属于本项目的资源 | 放弃，不打重试；记安全日志 |
| `session-not-found` | 404 | sessionId 不存在，或已被 GC 回收 | 重新建会话，不要拿旧 id 重试 |
| `run-not-found` | 404 | runId 在本项目内不存在，或已过保留期被清理。**不用 `session-not-found` 代替**——run 是 C3 的实体，与会话不是一回事 | 回任务列表重新进入；不要拿旧 runId 重试 |
| `task-not-found` | 404 | taskId 在本项目内不存在，或已过保留期被清理 | 回任务列表刷新；不要用旧 taskId 重试 |
| `artifact-not-found` | 404 | 该 seq 在**该 run 内**没有产物（run 本身存在） | 显示占位图并跳过该帧；**不要**当成 run 消失而退出回放 |
| `recording-not-found` | 404 | 录像未启用 / 记录不存在 / 已过 30 天留存期。**与 session 是否存在无关**——会话回收后 30 天内仍应能查到 | 不显示播放器，展示 `detail` 文案；**不要**因此去重建会话 |
| `session-state-conflict` | 409 | 当前状态不允许该动作（如对 STOPPED 会话 act） | 重新拉 `GET /sessions/{id}` 再用新状态决定 |
| `session-version-conflict` | 409 | 控制权 CAS 的 `expectedVersion` 与实际不符 | 重新拉状态，让用户或调度器重新决定；**禁止**盲目用新版本重放动作 |
| `observation-stale` | 409 | 上报的 observation 基于已过期的快照（`staleRef`） | 重新拉一次 `GET /observation` 再上报，重试上限 2 次 |
| `profile-version-conflict` | 409 | `createSession` 时 `profileRef` 里的版本已不是最新（入口预检通过后、建会话前的 TOCTOU 窗口） | 用响应体的 `currentVersion` 重新拼 `profileRef` 再建会话；**不要**拿旧 ref 重试，会再冲突一次 |
| `profile-login-required` | 409 | Profile 存档里的登录态已失效，必须人工重新登录 | 跳 Profile 登录流程，**不要**自动重试；提示用户重新登录该 Profile |
| `profile-not-verified` | 409 | 登录态存在但未通过可用性校验，当前不允许拿去跑任务 | 让用户在 Profile 页完成校验后再建会话；**不要**绕过校验直接重试 |
| `profile-version-invalid` | 400 | `profileVersion` 指向的 Profile 版本不存在（版本号本身合法、成对参数也齐，只是该版本查不到）。**与 `invalid-argument` 分开**：成对校验缺失属参数结构错，改参数重提即可；版本不存在要用户重新选 Profile，客户端动作不同 | 提示「该版本不存在，请重新选择 Profile」并重开选择器；**不要**当作参数错误自动重试 |
| `profile-ref-invalid` | 400 | `profileRef` 本身坏了：不符合 `^prf_[A-Za-z0-9_]+@v[1-9][0-9]*$`、解析不出版本号，或与路径里的 `profileId` 对不上。**与 `invalid-argument` 分开**：请求结构没问题，坏的是这个不透明引用 | 让用户重选 Profile 重新拿 ref；**不要**当成参数错重提同一个 ref，也**不要**降级成匿名会话 |
| `profile-storage-invalid` | 422 | 写入新版本时密文侧不合法：`storageStateCipher` 解不开、`sha256` 对不上、`keyVersion` 不认识。**不是瞬时错误** | 让上游修数据后重提；**不要**自动重试，重试不会变好 |
| `storage-ref-expired` | 410 | 一次性 `storageRef` 的 TTL（600s）已到，worker 兑换时过期。ref 只在建会话时领一次，**run 中途不会失效** | 向 C5 重领一个 ref 再兑换；不要复用旧值 |
| `storage-ref-consumed` | 410 | ref 已被兑换过（一次性）。常见于兑换成功后重试，或同一 ref 被两个 worker 抢 | 重领新 ref；**不要**把已消费的 ref 重投 |
| `storage-ref-invalid` | 410 | ref 未知或伪造：签发记录里查不到。**与"过期/已用"分开**——那两个是正常生命周期，这个是异常 | 拒绝并记安全日志；**不要**重试，重试也不会签发出来 |
| `eval-run-not-finished` | 409 | 评测批次还在 `QUEUED/RUNNING`，请求报告没有完整数据 | 先查 `EvalRun.status` 或轮询 `getEvalRun`，终态后再取报告；不要把未完成报告当结果缓存 |
| `eval-run-state-conflict` | 409 | 取消时批次已是 `SUCCEEDED/FAILED/CANCELLED`，终态不可再取消 | 刷新批次状态，按终态展示；不要重复调 cancel |
| `profile-not-found` | 404 | `profileRef` 指向的 Profile 从未签发过（不存在）。由 C5 `loadProfile` 产生，C2 建会话时原样透传 | 刷新 `/profiles` 列表后重选；**不要**自动重试，也**不要**降级为匿名会话（否则会拿到「看似成功、其实是新 Profile」的会话） |
| `profile-deleted` | 410 | `profileRef` 指向的 Profile 已删除（墓碑，`profileId` 永不复用）。已 pin 的 in-flight 会话不受影响，只阻止新建 | 回 `/profiles` 重选；不要重建同 id 的 Profile |
| `worker-capacity-exhausted` | 429 | 项目并发会话数已达上限 | 退避重试（指数退避，≥30s）；UI 提示"排队中"，不要当成故障 |
| `worker-unavailable` | 503 | 无可用 worker / 容器池为空 / 调度失败 | 退避重试 3 次；仍失败则告知用户稍后再试 |
| `media-url-invalid` | 403 | 对象地址的 `sig` 不匹配、`exp` 已过、或两者没带齐。**不是给人手敲的地址**，只该用响应里的 `url` 原样去 GET | 分两种：**临时截图**重新调 `GET /observation` 取新地址；**存证帧**（key 永久、只是地址过期）调 `POST /media/{key}/re-sign`。两条都不要自己拼 `exp`/`sig`，也不要重试同一个过期地址 |
| `media-not-found` | 404 | 地址签名有效，但对象不在（超过 24h 已被清理，或会话已重建） | 重新观察该会话；如果会话本身也没了，回列表重建 |
| `queue-full` | 429 | M3 自己的任务队列已满（还没轮到建会话；与 M2 的 `worker-capacity-exhausted` 不是一回事——后者是并发 4 已占满） | 退避重试（≥10s）；UI 提示「排队中，稍后自动开始」，不要重提任务 |
| `workflow-not-found` | 404 | 工作流模板在本项目内不存在，或已被删除 | 回工作流列表刷新；**不要**用旧 workflowId 重试 |
| `internal` | 500 | 未预期异常 | 不重试，上报 `instance` 给后端排查 |
| `auth-email-taken` | 409 | 注册时邮箱已被占用（已注册用户又点了一次注册） | 改邮箱重试，或引导去登录页；不自动重试 |
| `auth-invalid-credentials` | 401 | 登录时邮箱或密码错误（服务端不区分这两者，防账号枚举） | 让用户重填；不要自动重试，连续失败提示找回密码（一期不做找回，仅文案提示） |
| `auth-too-many-attempts` | 429 | 同一来源（IP 或账号）在统计窗口内登录失败次数过多，已被临时限制 | 停止重试，提示用户稍后再试；不要自动重试，也不要用同一账号继续尝试 |

## 服务间鉴权（`serviceAuth`）

`securitySchemes` 现在有两个方案，**不能混用**：

| scheme | 谁用 | 凭据 | 项目上下文 |
|---|---|---|---|
| `bearerAuth` | 用户请求（前端 / M5 / M6 以用户身份调） | 用户 JWT（HS256，`JWT_SECRET` 注入） | 只来自 `X-Project-Id`，JWT 里没有 projectId |
| `serviceAuth` | 内部模块 | 部署期注入的静态服务令牌，走**独立 header `X-Service-Token`**，不与 `Authorization` 混用 | **不读 `X-Project-Id`**，归属由 `profileId` / `storageRef` 自身绑定 |

- 只允许两个接口用 `serviceAuth`：`reportProfileObservation`（M3 回写登录墙观测）、`redeemStorageRef`（M2 worker 兑换一次性密文）。这两个都改得到 Profile 状态或吐登录态密文，**一旦接受用户 JWT，任何登录用户都能冒充内部模块**。
- `serviceAuth` 接口的 `403` 含义是「服务令牌的 project scope 与资源归属不一致」，不是「缺 `X-Project-Id`」——缺头在这些接口上不会 403。写契约时别把两码混着说。
- 服务令牌由部署注入、不许从客户端请求头透传。**走独立 header `X-Service-Token`，不与 `Authorization` 共用**——两个 scheme 都占 `Authorization` 会让生成的客户端代码互相覆盖，服务分支也只能靠令牌前缀猜测分流。令牌字面与环境变量名由 M1 + M3 定稿（2026-12-13），定稿只回写 `serviceAuth.description`，不改结构、不加码。
- `check.mjs` 已焊死三条：① op 的 `security` 点到 `securitySchemes` 里没有的名字直接红；② `SERVICE_ONLY_OPS` 白名单里的接口必须挂 `serviceAuth`、且不许同时挂 `bearerAuth`；③ **反向**——凡挂了 `serviceAuth` 的 op 都必须在 `SERVICE_ONLY_OPS` 里，白名单外误挂直接红。②管「该用的没用」，③管「不该用的用了」，缺一条就只堵了一半。

## 当前状态

- ✅ 契约自检脚本（零依赖）：`npm run check:contracts` —— 6 条契约声明齐全，operationId 唯一，全部 4xx/5xx 使用 `application/problem+json` 且 schema 为 `$ref ErrorBody` 或其 `allOf` 扩展体（如 `ProfileConflictError`，`allOf[0]=ErrorBody` 且 ≥2 项），`ErrorCode` 与本文码表一致，`security` 引用的 scheme 全部有定义
- ✅ TS 类型生成：`npm run gen:types` —— 支持 `$ref` / `enum`（生成字面量联合）/ `array` / `nullable` / `oneOf` / `allOf`
- ✅ C2（会话生命周期 8 个操作）+ C4（证据帧 / 回放清单）已合入真源，2026-12-07
- ✅ C3 事件模型（`RunStatus`/`RunEventType`/`RunFailReason`/`StepErrorCode`/`ActionType`/`TaskEvent`/`RunTaskResponse`）已合入真源，2026-12-08
- ✅ C3 读取侧 11 个 path（`getRun`/`listRunEvents`/`stopRun`/`takeoverRun`/`returnRun`/`confirmRun`/`listCases`/`listTasks`/`getTask`/`listRunArtifacts`/`getRunArtifactContent`）已合入真源，2026-12-08
- ✅ C4 录像读取侧 2 个 path（`getRecording` / `listRecordingFrames`）已合入真源，2026-12-08：**录像与 session 解耦**——会话 GC 后 30 天内仍可查，故这两个接口只返 `recording-not-found`，永不返 `session-not-found`
- ✅ C5 Profile 对接面：**`/profiles/*` 与 `/storage-refs/*` 已收进 base 真源（2026-12-10），C5 不再单独发 overlay**。演进过程记一笔，免得后面有人照着旧结论改回去：① PR #6 曾把 `POST /profiles/load` 放进真源，但那会儿 C5 的 overlay 也定义同一个 operation，**两份定义 = 静默覆盖源**，谁后合谁生效，所以当天移除了；② 之后 C5 走 overlay 交付，base 只留 `LoadProfileRequest` 与 `ProfileConflictError` 两个共用 schema；③ 到 2026-12-09 C5 冻结，overlay 路线暴露两个坑——`ErrorCode` 与 `LoadProfileRequest` 都是「同名 schema 整份替换」，C5 那份是固化字符串，会吞掉 base 新加的码，而 `check.mjs` 不比对同名 schema 字段差异、全程 CI 绿；④ 所以 2026-12-10 按 `x-merge-semantics` 把 7 条 path / 9 个 operation / 10 个 schema **增量并入 base**，C5 侧改为「只交还没进 base 的部分」。**这跟 C3（M3 实现）、C4（M4 实现）的 path 一样：真源统一在 base，实现方各管各的服务**——「不在 base」从来不是所有权表达方式，「只有一份定义」才是
- 📊 规模：**以 `npm run check:contracts` 的输出为准**。**不要在文档里手抄这几个数**——2026-12-09 一天内 base 变了两轮，手抄的旧计数、`schema = base + 12` 全部作废；要基线看 `CHANGELOG.md` 对应行。
- 📋 变更记录：`CHANGELOG.md`——每次改契约加一行「改了什么 / 影响谁 / 对方动什么手」。别人 pull 之前看这个就知道自己那份 patch 还成不成立。
- ✅ 与 M3 的对接结论已落库：`observationId` / `ref`（下标语义）/ `staleRef` / `wait` / `InputEvent`（WS 上行）/ `ErrorCode`
- ⚠️ Java DTO 生成：骨架阶段未接入，Week 1 由 M2/M3 认领人补 `openapi-generator-maven-plugin`
- ✅ WebSocket 帧协议（C2 的 screencast 部分）无法用 OpenAPI 表达，真源另立 [`ws/v0.1.md`](ws/v0.1.md)，本文件只留指针。2026-12-09 已落库：13 字节头 + JPEG 的二进制帧、6 种下行文本帧、背压四条、`44xx` close code 映射、以及「WS 连着不等于会话活着」

## 生成器边界（别指望它做更多）

- 只产 TS，不产 Java DTO，不产运行时校验（Zod 之类）；校验在后端做，前端只信类型。
- `oneOf` 只做类型联合，不生成 discriminator 判别。
- 内联对象超过 3 层降级为 `Record<string, unknown>`，要结构就提到 `components.schemas`。
- `$ref` 旁边的 `nullable` 在 OAS 3.0 语义上无效，脚本不会补 `| null`；要可空请把 `nullable` 写进被引用 schema 本身。

