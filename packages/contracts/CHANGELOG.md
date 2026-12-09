# 契约变更记录

> **每次合入改了 `openapi/v0.1.json` 的 PR，在这里加一行。**
> 不写代码细节，只写三件事：**改了什么、影响了谁、对方要动什么手**。
> 目的只有一个：别人 pull 之前看一眼，就知道自己那份 patch / 文档还成不成立。

**计数以 `npm run check:contracts` 的输出为准，不要在文档里手抄。**

当前：`6 条契约，31 个操作，66 个 schema，26 个错误码`

---

| 日期 | 合并 | 改了什么 | 影响谁 / 对方要做什么 |
|---|---|---|---|
| 12-08 23:04 | #4 `2c8bf7b` | `check.mjs` 放宽错误体规则：接受 `allOf[0]=ErrorBody` 的扩展体（≥2 项），不再只认 `$ref ErrorBody` | **全员**：C5 的 `ProfileConflictError` 属于合规写法；自己的 4xx 仍只允许这两种写法，仍禁止 inline |
| 12-09 11:22 | #5 `60c483d` | C3 事后审计 4 条必改：补 3 个 404/409 码、`profile-version-invalid` 改 kebab、3 处 409 统一 `session-version-conflict`、`TaskEvent` 去三态（`payload` 进 required + `nullable`） | **M3**：`TaskEvent.payload` 现在必填，可空要显式 `null`；**M4**：读事件时 `payload` 不再可能是「字段缺失」 |
| 12-09 11:40 | #6 `1b441f7` | 新增 3 个 path：`POST /profiles/load`、`GET /sessions/{id}/recording`、`GET /sessions/{id}/recording/frames`；新增 4 个 schema：`LoadProfileRequest`、`ProfileConflictError`、`RecordingFrame`、`RecordingFramesPage`；新增 4 个码：`profile-version-conflict`、`profile-login-required`、`profile-not-verified`、`recording-not-found`；`listRecordingFrames` 分页 `default=200 / max=500` | **M6**：`ProfileConflictError` 由 C2 真源持有，C5 的同名列必须逐键一致；**M4**：录像接口就绪，分页参数按 200/500 |
| 12-09 13:23 | #7 `7dd185c` | **删掉 `POST /profiles/load`**（归 C5 overlay，base 不留重复定义）；`ProfileConflictError` 的 `code` 收成三值枚举、`requestedVersion` 移出 required；`CreateSessionRequest` 加 `purpose`（`run`/`verify`，默认 `run`）与 404 `profile-not-found` / 410 `profile-deleted`；新增 2 个码 | **M6 强影响**：① base 已无 `/profiles/load`，overlay 里的 `get: x-remove` 变 no-op；② `profile-not-found`/`profile-deleted` 已在码表，别重复补；③ 你的 patch 若整段覆盖 `CreateSessionRequest` 会删掉 `purpose`，重生成时只写要改的键；**M3**：枚举多了 2 个与你无关的码 |
| 12-09 13:57 | #8 `7ca065f` | 纯文档：新增 `CONTRIBUTING.md`（契约维护手册），`COLLABORATION.md` §4 加指针 | 无契约变更 |
| 12-09 14:07 | #9 `cddb721` | 纯文档：`README.md` 前缀归属表补成 16 行完整版 | 无契约变更；补码前先查前缀归属 |
| 12-09 14:25 | #10 | `check.mjs` 输出补 schema 计数；新增本文件；`CONTRIBUTING.md` 写明「计数不手抄」；`README.md` 去掉手抄的合计行 | 无契约变更；此后的文档一律引用 check 输出 |
| 12-09 14:35 | #11 | `ProfileConflictError`：`profileId` 加 `maxLength: 64`，`requestedVersion` / `currentVersion` 加 `format: int64` | **M6**：与 C5 侧现在逐键一致，overlay 覆盖不再产生差异；**无调用方改动**——`format`/`maxLength` 不进 TS 类型，`src/types.ts` 无 diff |
| 12-09 15:47 | #13 | **纯 description，无结构调整**：`idleTimeoutSeconds` 写清「什么算活跃」——只有 act / WS input / control / snapshot 续期，GET 类一律不续期；`lastActiveAt` 写明它是唯一计时锚点且不能用 `lastFrameAt` 代替；`observeSession` 标注不续期 | **M6 / M4**：轮询 `observation` 或 `getSession` **不能保活**，想留住会话必须发 act 或 input；顺带写明它与「WS 断开 30s 交还控制权」是两套独立计时器，别混为一谈；**代码无需改**——`src/types.ts` 无 diff |
| 12-09 16:05 | #14 | **新增 `ws/v0.1.md`（250 行，WebSocket 帧协议真源）**：13 字节头 + JPEG 的二进制帧、6 种下行 / 3 种上行文本帧、背压四条、`44xx` close code 映射、重连语义、什么算活跃。OpenAPI 不动，`src/types.ts` 无 diff | **M5 / M4（前端）**：① 断开后**必须重新换 ticket** 才能重连，旧票已随上次握手作废；② `4401`＝换票重连、`4404`＝会话没了别重连，两个不能混；③ **WS 连着不保活**，`ack`/`pong` 都不续期空闲计时；④ `ack` 要在**渲染完成后**回，收到就回会让背压失效；**M3**：`input` 字段仍以 OpenAPI `InputEvent` 为准，别照 WS 文档抄，那份不重复定义 |
| 12-09 15:57 | #15 | 新增可选字段 `correlationId`（`CreateSessionRequest` 写入，`SessionResponse` / `SessionListItem` 回显，`maxLength: 64`）；DDL 加 `correlation_id VARCHAR(64)` + `idx_bs_correlation`，`browser_session` 由 30 列变 31 列。顺带把 #13 的 `description` 重新生成进 `src/types.ts`——**上次漏跑了 `gen:types`，注释是旧的**（`description` 确实会进 `types.ts`，只是不进类型结构） | **M3**：`createSession` 时把 `runId` 传进来，M4/M6 才能反查「这个会话是哪个任务跑的」；不传也完全正常。**M2 不保证唯一**，别指望拿它做幂等键；**M5 / M4**：`SessionListItem.correlationId` 可以直接用来把会话挂回任务。**建表脚本变了一列，谁的本地库是持久化的要重建或手工 `ALTER TABLE ADD COLUMN correlation_id VARCHAR(64)`** |
| 12-09 17:10 | #17 | 新增 path `GET /media/{key}`（`getMediaObject`，`security: []`，签名即凭证）。一期没有可用对象存储服务，`Screenshot.url` 由 M2 自己签发带 `exp`+`sig` 的地址指到这里；Week2 切 MinIO 后 url 变预签名直连，本路径保留但不再被引用 | **M3 / M4 / M5**：**不需要写任何代码**——`Screenshot.url` 的语义完全没变（5 分钟有效、过期重新观察），照旧塞进 `<img src>` 即可。**唯一要记住的一条：不要硬编码 `/media/` 这个路径**，一律用响应里的 `url` 字段；硬编码的后果是 Week2 换存储那天图全裂，而且错误只在生产才出现 |
| 12-09 18:05 | #17（补） | **修一处契约自相矛盾**：`/media/{key}` 的 403/404 实际吐的是 `media-url-invalid` / `media-not-found`，两个码却不在 `ErrorCode` 里（`ErrorBody.code` 是 `$ref ErrorCode`，封闭枚举）——`src/types.ts` 的 `code` 因此是 24 项字面量联合，前端 `switch` 必掉 `default`。现已把这两个码追加进枚举 + README 码表。同时把 `observeSession` 非 READY 时**自造**的 `session-not-ready` 改回复用已有的 `session-state-conflict`（§4 文档本来就是这么写的） | **M4 / M5 前端**：`ErrorCode` 多 2 个字面量，重跑 `gen:types` 后 TS 会提示 `switch` 未覆盖——补上两个分支即可，行为无变化。**M3 / M6**：观察一个非 READY 会话，409 的 `code` 从 `session-not-ready` 变成 `session-state-conflict`；如果你已经按旧码写了分支，改一处即可（旧码从未进过契约，属于我方 bug） |

| 12-09 21:27 | #17（补） | **`LoadProfileRequest` 收回 C2 真源**：base 那份只有 `profileRef`/`sessionId`，缺 `purpose`；C5 原本打算在自己的 overlay 里定义同名列去覆盖，但同名 schema 合并是**整份替换、不是字段合并**——这次恰好写全，下次任一方单独改字段就会静默吞掉对方的修改，而 `check.mjs` 不比对同名 schema 的字段差异，CI 全程绿。现已在 base 补 `purpose`（`enum[run,verify]`，`default:run`，不进 `required`），并在 description 里写明本 schema 唯一所有者是 C2 真源 | **M6（C5）**：把 overlay 里的 `LoadProfileRequest` **整段删掉、只引用 base**，不要再输出同名列；同时请复核 patch 里的 `ErrorCode` 是脚本从 base 动态生成还是固化字符串——若是后者，会连带抹掉本月新加的 `media-url-invalid`/`media-not-found`。**M2**：调 `POST /profiles/load` 必须带 `purpose`（verify 场景），C5 的幂等键是 `(sessionId, profileRef, purpose)` 三元组，漏传会让 verify 与 run 复用同一个 ref。**M3 不涉及** |
| 12-09 22:10 | 当前 PR | 新增 C4 `GET /runs/{runId}/replay`，返回 `ReplaySummary`：复用 `RunDetail` 和可选 `Recording`，补 6 值 `ReplayStatus`；不重复事件/artifact 明细，不新增错误码 | **M4**：使用生成类型实现首屏聚合；**M2/M3**：不新增字段，事件和 artifact 继续走现有 C3 分页；**组长**：评审是否接受该 C4 聚合入口及其 6 个状态 |

| 12-09 21:45 | #18（待合） | **`TaskEvent.errorCode` 收窄为三套值域并集**：`type:string` + `nullable` + `enum`(20) = `RunFailReason`(12) ∪ `StepErrorCode`(5) ∪ C5 的 profile 三码，三套互不相交；`description` 改成「按 type 分派，同一事件只能取自己那一套」。`check.mjs` 同一个 PR 加 5 条断言（并集覆盖 / 重复值 / 未知值 / 两套互斥 / 必须是 enum 而非裸 `string`），不单独开 PR —— 脚本是共享热点，合一次比解两次冲突便宜 | **M4 / M5 前端**：`errorCode` 从 `string\|null` 变 20 字面量联合 + `null`。拼错（`LOGIN_REQUIREDD`）和照大写那套写 kebab（`PROFILE_LOGIN_REQUIRED`）现在**编译期报 TS2820 并给 Did you mean**；但**用错套拦不住**（`run.finished` 里填 `profile-login-required` 零报错，`TaskEvent` 不是 discriminated union），仍要 `switch(type)` + review。若代码里对 `errorCode` 做过 `as string` 宽化，会把这层保护抹掉，改回直接赋值。**M2（Java）**：重跑 generator，`enum + nullable` 是 OAS 3.0 标准组合，出 `String + @Nullable`，不会像 `oneOf` 那样被包成 `JsonNullable`。**M3 自己**：`RunFailReason`/`StepErrorCode` 加码必须同步并集，否则 `check:contracts` 直接红。**⚠️ 时序：C5 冻结在前、本收窄在后 —— C5 冻结快照（`c5.patch.json`/`v0.2.json`）里 `TaskEvent.errorCode` 仍是裸 `string`，不要拿冻结快照去验收 C3 的 `TaskEvent`，以合入后的 main 真源为准** |

---

## 加一行的判断标准

改了 `openapi/v0.1.json` 才写，纯文档 / 纯脚本改动写「无契约变更」但不留空行——**留空行比漏记更糟**。

「影响谁」这一列不要写「全体」，写具体：谁要重生成 patch、谁要改调用、谁什么都不用做。

## 为什么要这个文件

2026-12-09 一天内 base 变了两轮（`1b441f7` → `7dd185c`），两份对外文档里的 `28/30/64/22`、`schema + 12`、`README 补 7 行` 全部过期，靠口头通知补了两轮。数字会漂，**记录不会**。

---

## 被否方案记录

放这里是为了后面再有人提时，不用重跑一遍实测。

### `TaskEvent.errorCode` 用 `oneOf` 表达三套值域（2026-12-09 否）

| 写法 | 实测结果（tsc 5.6.3 + 真源 `generate.mjs`） | 判定 |
|---|---|---|
| `oneOf: [RunFailReason, StepErrorCode]` + `nullable` | `RunFailReason \| StepErrorCode \| null` | **禁止。** 丢第三套：`run.waiting_config` 的三个 profile 码不在值域内，消费方 switch 到这条链会拿到未定义值 |
| `oneOf` 三支 + `nullable` | 完整 20 值 + `null`（`nullable` 没被吞） | 能用但不选：Java 侧 `openapi-generator` 对 3.0.3 `oneOf` 支持弱，容器上的 `nullable` 常被忽略或包 `JsonNullable`；且不比 enum 多表达「type ↔ 值域」（3.0 无 `if/then`） |
| `type:string` + `nullable` + `enum`(20) | 20 字面量联合 + `null` | **采纳** |

三条探针实际输出（同一文件、同一份 `types.ts`）：

| 探针 | 裸 `string` | 并集 `enum` |
|---|---|---|
| 拼错 `LOGIN_REQUIREDD` | 通过（静默） | TS2820 + `Did you mean 'LOGIN_REQUIRED'` |
| `run.finished` 里填 `'profile-login-required'`（用错套） | 通过 | **通过（拦不住）** |
| `run.waiting_config` 里填 `'PROFILE_LOGIN_REQUIRED'`（照着大写那套写） | 通过 | TS2820 + `Did you mean 'profile-login-required'` |

所以对外只说「**编译期拼写检查**」，不说「编译期约束」——跨套用错只能靠 `switch(type)` 分流 + code review。
