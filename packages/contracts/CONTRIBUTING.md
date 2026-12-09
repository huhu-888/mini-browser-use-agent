# 契约维护手册

> **范围**：只讲 `packages/contracts/` 内部这几个文件的纪律。
> 分支怎么切、PR 怎么提、自留地怎么划 → 看仓库根目录的 [`../../COLLABORATION.md`](../../COLLABORATION.md)，本文不重复。
> 本文所有行号、报错文案、计数都来自 M4 冻结 PR 分支（基于 `main@7dd185c`，2026-12-09 实测）。脚本改了要同步改本文。

---

## 0. 三十秒版

改契约 = 改 1 个文件 + 跑 2 条命令 + 提 1 个 PR。

```bash
# 1. 只改这一个文件（唯一真源）
vim packages/contracts/openapi/v0.1.json

# 2. 重新生成 TS 类型（生成物，勿手改）
npm run gen:types

# 3. 自检：12 条断言，全绿才算改完
npm run check:contracts
```

三条判断标准，缺一条就别提 PR：

1. `check:contracts` 输出 `[contracts] OK — 6 条契约，N 个操作，M 个错误码`；
2. `git diff packages/contracts/src/types.ts` 你看得懂每一行（**这才是 review 的真正材料**）；
3. 你顺手说清了「谁提供这个字段、谁消费、缺了会怎样」。

**只改 `v0.1.json` 不跑 `gen:types`** 是最常见的坑：CI 查不出来，但前端拿到的还是旧类型，编译不报错、运行时字段对不上。

---

## 1. 七个文件各是什么

| 文件 | 角色 | 能手改吗 |
|---|---|---|
| `openapi/v0.1.json` | **唯一真源**。六条契约的字段全在这里 | ✅ 只改这里 |
| `ws/v0.1.md` | WS 帧协议真源（二进制帧 / 文本帧 / 背压 / close code）。OpenAPI 表达不了帧 | ✅ 改帧格式改这里；**改 `InputEvent` 字段改 OpenAPI** |
| `src/types.ts` | 由真源生成的 TS 类型 | ❌ 改真源后重新生成 |
| `scripts/generate.mjs` | 生成器（零依赖，Node 18+） | ⚠️ 改它等于改全员类型，单独提 PR |
| `scripts/check.mjs` | 自检脚本（零依赖） | ⚠️ 同上，且要同步改本文 |
| `README.md` | 码表 + 规则说明。**`check.mjs` 会来读它** | ✅ 加错误码时必须改 |
| `CHANGELOG.md` | 每次改动一行：改了什么 / 影响谁 / 对方动什么手 | ✅ 每个改契约的 PR 都要加一行 |

当前规模：**跑一次 `npm run check:contracts` 就有**——它会打 `6 条契约，31 个操作，66 个 schema，26 个错误码`。

> ⚠️ **不要在文档、汇报、PR 正文里手抄这几个数。** base 一动就过期。2026-12-09 一天内 base 变了两轮（`1b441f7` → `7dd185c`），对外的 `28/30/64/22`、`schema + 12`、`README 补 7 行` 全部作废，靠口头补了两轮。要写数字就写「以 `check:contracts` 输出为准」。

> ✅ `ws/v0.1.md` 已落库（2026-12-09）：WebSocket 的二进制帧、文本帧、背压、close code 都在那份。**上行输入消息的字段定义仍在 OpenAPI 的 `InputEvent`**，`ws/v0.1.md` 不重复抄——两份定义同一件事必分叉。改帧格式改 `ws/v0.1.md`，改输入字段改 OpenAPI。

---

## 2. 一次改动要走完的六步

1. **改真源**。加 path、加 schema 字段、加错误码，都在 `openapi/v0.1.json`。
2. **跑 `npm run gen:types`**。产出 `src/types.ts`。
3. **跑 `npm run check:contracts`**。红了就按报错改，别 `--force` 绕。
4. **读 diff**。`git diff packages/contracts/` 只有两个文件该变：`v0.1.json` 和 `src/types.ts`。
5. **在 `CHANGELOG.md` 加一行**。写清「改了什么 / 影响谁 / 对方要动什么手」。这一行是给别人看的，不是给你自己看的。
6. **提 PR**。标题写清模块与影响面，正文里 @ 到会被影响的人。

### 一个 operation 只能有一个定义方

同一个 `path + method` 不允许在两个地方各写一份。两份定义会变成静默覆盖源——谁后合谁生效，而且没有任何报错。

**已有教训**：2026-12-09 PR #6 曾把 `POST /profiles/load` 放进 M2 真源，而它本来归 C5 overlay。结果是同一接口两条定义，M2 那份一旦过时就会静默把 C5 的实现覆盖掉。PR #7 已删除。

判断口径：**这个接口的实体归谁，定义就归谁。** 我只是调用方 → 我只留我作为调用方需要的 request/response schema，不留 path。

---

## 3. `check.mjs` 的 12 条断言

脚本只有一种输出：全过打一行 OK，任一失败 `exit 1` + 一条 `[contracts] ...` 报错。CI 的 `Check contracts` 步骤跑的就是它。

| # | 行号 | 查什么 | 报错原文（节选） |
|---|---|---|---|
| 1 | L20–24 | `x-contracts` 里 C1~C6 六条都在 | `缺失契约声明: C5` |
| 2 | L26–31 | 所有 `operationId` 唯一 | `operationId 重复: createSession` |
| 3 | L36 | `ErrorBody` schema 存在 | `缺少 ErrorBody schema` |
| 4 | L37 | `ErrorCode` schema 存在 | `缺少 ErrorCode schema（错误码封闭枚举）` |
| 5 | L40–43 | `ErrorBody.required` 里必须有 `code` | `ErrorBody.required 必须包含 code，否则生成的 TS 是 code?: ErrorCode，调用方只能按 HTTP 状态猜` |
| 6 | L45–97 | 所有 4xx/5xx 用 `application/problem+json`，且 body 是 `ErrorBody` 或其 `allOf` 扩展体 | `createSession 409 未使用 application/problem+json` / `createSession 409 的 schema 既不是 $ref ErrorBody，也不是 allOf[0]=ErrorBody 的扩展体（禁止 inline）` |
| 7 | L100–101 | `ErrorCode.enum` 非空 | `ErrorCode.enum 为空` |
| 8 | L102–104 | 每个码匹配 kebab-case | `ErrorCode 不合命名规则（要求 kebab-case）: badCode` |
| 9 | L105–106 | 码不重复 | `ErrorCode 重复: internal` |
| 10 | L110–111 | `README.md` 有 `### 码表` 小节 | `README.md 缺少「### 码表」小节` |
| 11 | L116–117 | 枚举里的每个码在码表里有行 | `ErrorCode 有码但 README 码表无说明: foo-bar` |
| 12 | L118–119 | 码表里的每行在枚举里有值 | `README 码表写了但 ErrorCode 枚举里没有: old-code` |

**第 6 条是唯一有分支的**，只认两种写法：

```jsonc
// 写法一：普通错误，绝大多数接口用这个
"409": {
  "content": { "application/problem+json": {
    "schema": { "$ref": "#/components/schemas/ErrorBody" } } }
}

// 写法二：扩展错误体，allOf[0] 必须是 ErrorBody，且 allOf 至少 2 项
"ProfileConflictError": {
  "allOf": [
    { "$ref": "#/components/schemas/ErrorBody" },
    { "type": "object", "properties": { /* profileId / currentStatus ... */ } }
  ]
}
```

`allOf` 为什么必须 ≥2 项：只有一项就是纯包装，应该直接 `$ref`；这一条是挡住「包一层 allOf 绕过检查」的写法。又因为 `allOf` 是**交集**，`ErrorBody.required = [type, title, status, code]` 在任何情况下仍然生效，所以放宽到 allOf 不会让「code 可选」混进来。

**禁止 inline**：不许在 `responses` 里直接写 `{type: object, properties: {code: ...}}`。一旦 inline，前端拿不到 `ErrorCode` 的联合类型，按码分支就变成字符串比较。

---

## 4. `ErrorCode`：六条硬规则，谁在兜底

| # | 规则 | 谁兜底 |
|---|---|---|
| 1 | **只追加，不删除、不改名。** `ErrorCode` 会生成为前端字面量联合，删一个值等于删接口 | ❌ 只能靠 review 看 diff |
| 2 | **kebab-case + 域前缀**，正则 `^[a-z][a-z0-9]*(-[a-z0-9]+)*$` | ⚠️ 大小写/下划线由脚本拒（#8）；**「该用哪个前缀」脚本管不了** |
| 3 | **`code` 必填，`type` 与 `code` 严格一致**：`type === 'urn:minibrowser:error:' + code` | ⚠️ 「code 必填」由脚本查（#5）；**「type 与 code 一致」脚本查不了**，靠 review |
| 4 | **每个码必须在 README 码表里有一行**，写清「什么情况下出现 + 客户端该做什么」 | ✅ 脚本双向断言（#11 / #12） |
| 5 | **通用码锁死，不许自造同义词**。参数错用 `invalid-argument`，缺 token 用 `unauthenticated`，未预期异常用 `internal`。不许出现 `bad-request` / `param-error` / `unauthorized` / `server-error` | ❌ 只能靠 review |
| 6 | **一个码固定一个 HTTP status**；只有「客户端动作不同」才允许拆成两个码 | ❌ 只能靠 review |

第 6 条的正面例子：`profile-not-verified`（去验证）和 `profile-login-required`（去重登）都是 409，但客户端动作不同，所以是两个码。反面例子：为了「前端好区分」把同一个 `invalid-argument` 拆成 `invalid-name` / `invalid-age`，动作都是「改参数重提」，不该拆。

**废弃码不删值**，在码表里标 `DEPRECATED since x.y`，枚举值留着。

### 前缀归属

| 前缀 | 现有码 | 归属 |
|---|---|---|
| `invalid-` | `invalid-argument` | 组长（通用，锁死） |
| 无前缀 | `unauthenticated`、`internal` | 组长（通用，锁死） |
| `project-` | `project-mismatch` | M1 |
| `auth-` | `auth-email-taken`、`auth-invalid-credentials`、`auth-too-many-attempts` | M1 |
| `session-` | `session-not-found`、`session-state-conflict`、`session-version-conflict` | M2 |
| `observation-` | `observation-stale` | M2 |
| `worker-` | `worker-capacity-exhausted`、`worker-unavailable` | M2 |
| `control-` | （暂无，预留） | M2 |
| `run-` | `run-not-found` | M3 |
| `queue-` | `queue-full` | M3 |
| `task-` | `task-not-found` | M3 |
| `event-` | （暂无，预留） | M3 |
| `artifact-` | `artifact-not-found` | M4 |
| `recording-` | `recording-not-found` | M4 |
| `profile-` | 6 个（`profile-version-*`、`profile-not-found`、`profile-deleted`、`profile-login-required`、`profile-not-verified`） | M6 产，**409 的三个码由 C2 真源定义**（见 §7） |
| `storage-` / `eval-` | （暂无，预留） | M6 |

> 本表是 `README.md`《前缀分配》的镜像，**两边必须逐行一致**——增删前缀时两处同时改。`README.md` 是对外那份（`check:contracts` 读它取码表），本表多了「现有码」一列方便查证；两者冲突时以 `README.md` 为准，并当轮补齐本表。

---

## 5. 可空字段：只允许两种写法

「这个字段可能没有」有三种常见说法，但只有两种是对的：

| 语义 | 写法 | 生成的 TS |
|---|---|---|
| **可能不出现**（服务端可以选择不返回） | 不写进 `required` | `foo?: T` |
| **一定出现，值可能是 null**（例如「失败回 null」） | **写进 `required` + `nullable: true`** | `foo: T \| null` |
| ~~既写进 required，又指望它缺失~~ | — | 生成 `foo: T`，前端会在运行时炸 |
| ~~不写进 required，却指望它一定非空~~ | — | 生成 `foo?: T`，每个调用点都要 `?.` |

**第三条禁令**：不要写「required + 描述里补一句『可能缺省』」。类型系统只认 `required`，描述它看不见。

### `$ref` 旁边写 `nullable` 是无效的

```jsonc
// ❌ 无效：OAS 3.0 下 $ref 的兄弟键被忽略，generate.mjs L59 遇到 $ref 直接 return，L88 的 nullable 处理走不到
"foo": { "$ref": "#/components/schemas/Screenshot", "nullable": true }

// ✅ 把 nullable 写进被引用的 schema 本身
"Screenshot": { "type": "object", "nullable": true, "properties": { ... } }
```

`nullable: true` 的**对象** schema 会被生成为 `export type X = { ... } | null` 而不是 `interface`（`generate.mjs` L116–129）。这是刻意的：`interface` 带不了 `| null`，曾经出现过「契约说失败回 null、生成出来的类型却说不出 null」的 bug。

---

## 6. 加字段前先答三个问题

1. **谁提供？** 哪个模块写，哪个契约条目（C1~C6）负责。
2. **谁消费？** 消费方不改代码会不会挂。会挂 → 这是破坏性变更，要么加默认值，要么进新版本。
3. **缺了会怎样？** 决定进不进 `required`（见 §5）。

再加两个契约特有的：

4. **是不是要新增错误码？** 新增就要改 `ErrorCode.enum` + README 码表两处，否则 `check:contracts` 直接红。
5. **会不会让别人的 4xx 变成 inline？** 如果你给某个接口新加了 4xx，记得用 `$ref ErrorBody`，别顺手写个内联对象。

**加字段不要改别人的 schema 来「顺便对齐」**。看到不一致先提 issue，让对方在自己那支 PR 里改——你改了他的 schema，他 rebase 时会在一个他没预期的文件上解决冲突。

---

## 7. 409 扩展错误体：`ProfileConflictError` 为什么长这样

```jsonc
"ProfileConflictError": {
  "allOf": [
    { "$ref": "#/components/schemas/ErrorBody" },
    {
      "type": "object",
      "required": ["profileId", "currentVersion", "profileStatus"],
      "properties": {
        "code": { "enum": ["profile-version-conflict", "profile-not-verified", "profile-login-required"] },
        "requestedVersion": { "type": "integer" },
        "profileStatus": { "enum": ["UNVERIFIED", "VALID", "EXPIRED", "LOGGED_OUT"] }
      }
    }
  ]
}
```

三条容易改错的地方：

1. **`code` 要收窄成三值枚举，不要留裸 `string`。** 写在这里是为了让生成的类型直接是字面量联合、调用方能穷尽 `switch`。留 `string` 等于把 24 个码全放进来。
2. **`requestedVersion` 不能进 `required`。** 它**只在 `code = profile-version-conflict` 时出现**；进了 required，`run.waiting_config` 等其它 409 场景会被迫填一个不存在的字段。
3. **这个 schema 的唯一所有者是 C2 真源。** C5 契约里若也有同名列，必须与真源逐键一致——否则 overlay 整段替换时会静默把 409 的契约改宽或改窄。M2 映射 C5 的 409 时，**只允许改 `status`**，`type` / `title` / `detail` / `code` / `profileId` / `currentVersion` / `profileStatus` 一律原样透传。

---

## 8. 生成器不做的 5 件事（别指望它）

1. **不产 Java DTO**。后端 DTO 由 `openapi-generator-maven-plugin` 另行生成（骨架阶段尚未接入，Week 1 补），**禁止手写副本**。
2. **不做运行时校验**。不生成 Zod 之类，校验在后端做，前端只信类型。
3. **`oneOf` 只做类型联合，不生成 discriminator 判别**。所以 `oneOf` 表达不了「哪个 `type` 对应哪一套 code」这种依赖关系——那需要 `if/then`，OAS 3.0.3 不支持。碰到这类需求，把字段留在 `type: string` + 描述里写清值域，别硬塞 `oneOf`。
4. **内联对象超过 3 层降级为 `Record<string, unknown>`**。要结构就提到 `components.schemas` 里。
5. **`$ref` 旁边的 `nullable` 无效**（见 §5）。

另外：`oneOf` 与 `nullable` 在 OAS 3.0 里语义冲突，多数生成器会忽略 `nullable` 生成非空类型。**不要在 `oneOf` 上再叠 `nullable`。**

---

## 9. 提交前自检清单

```
[ ] npm run gen:types 跑过，git status 里 src/types.ts 是最新的
[ ] npm run check:contracts 输出 OK
[ ] git diff 只动了 v0.1.json / src/types.ts / README.md（没动 scripts/）
[ ] CHANGELOG.md 加了一行，写清了「影响谁 / 对方动什么手」
[ ] 新加的 path 没和别人的重复（同一 path+method 只有一份定义）
[ ] 新增的 4xx/5xx 用了 $ref ErrorBody 或 allOf 扩展体，没有 inline
[ ] 新增的码在 README 码表写了「什么时候出现 + 客户端该做什么」
[ ] 新增的字段想清楚了 required / nullable（没有第三种写法）
[ ] PR 正文写了「谁提供 / 谁消费 / 缺了会怎样」，@ 到了被影响的人
[ ] 对外文档里没手抄计数（写「以 check 输出为准」）
```

---

## 10. 常见报错对照表

| 报错 | 真实原因 | 怎么修 |
|---|---|---|
| `缺失契约声明: CX` | `x-contracts` 里没登记 | 在 `x-contracts` 加一行说明 |
| `operationId 重复: foo` | 复制粘贴改 path 忘了改 operationId | 改成能区分动作的名字 |
| `createSession 409 未使用 application/problem+json` | 写成了 `application/json` | 改成 `application/problem+json` |
| `createSession 409 的 schema ... （禁止 inline）` | 直接在 responses 里写了对象 | 换成 `$ref ErrorBody`，或提成 `allOf` 扩展体 |
| `ErrorCode 有码但 README 码表无说明: foo` | 枚举加了、码表忘了 | README 码表加一行，四列都写 |
| `README 码表写了但 ErrorCode 枚举里没有: foo` | 删了枚举值但留了码表行 | 把行删掉，或把值加回枚举（**别删值**，见 §4 规则 1） |
| `ErrorBody.required 必须包含 code` | 有人把 `code` 从 required 里挪走了 | 加回去，`code` 是全员按码分支的唯一依据 |
| `ErrorCode 不合命名规则（要求 kebab-case）: FooBar` | 用了驼峰/下划线 | 改 kebab-case，且先查 §4 前缀表该用哪个前缀 |

---

**维护人**：M2（当前真源维护方）。本文与 `scripts/*.mjs` 的断言不一致时，以脚本为准，并当轮补齐本文。
