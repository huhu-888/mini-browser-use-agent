# 协作与合并规则（Code Review 必读）

> 骨架已按模块划好"自留地"。每人只在自己的目录里写代码，跨模块一律走契约。
> 不遵守这些规则，PR 会被打回——不是形式主义，是六个人同时改一个仓库真的会合不上。

## 1. 你的自留地在哪

| 模块 | 前端页面目录 | 后端代码包 | 页面路由（不要改） |
|---|---|---|---|
| M1 账户·项目·权限 | `apps/web/src/views/M1/` | `com.minibrowser.server.m1` | `/login`、`/settings` |
| M2 云浏览器基础设施 | `apps/web/src/views/M2/` | `com.minibrowser.server.m2` + `apps/browser-worker` | `/browsers` |
| M3 任务主链路 | `apps/web/src/views/M3/` | `com.minibrowser.server.m3` | `/`、`/tasks`、`/tasks/new`、`/tasks/:id`、`/tasks/:id/approval` |
| M4 录制回放与产物 | `apps/web/src/views/M4/` | `com.minibrowser.server.m4` | `/tasks/:id/replay` |
| M5 工作流 | `apps/web/src/views/M5/` | `com.minibrowser.server.m5` | `/workflows` |
| M6 评测中心 + Profile | `apps/web/src/views/M6/` | `com.minibrowser.server.m6` | `/evaluation`、`/profiles` |

前端 12 个路由已全部建好在 `apps/web/src/router/index.ts`，每个都标了 `meta.module` 和负责人。
后端六个包已建好，每个包的 `package-info.java` 写了模块边界。

## 2. 前端怎么改（最容易撞车）

1. **只建自己的页面组件**：放进 `views/M{你的模块}/`，比如 M3 在 `views/M3/TaskList.vue`。
2. **不要改 `router/index.ts`**：这是全局文件，六个人一起改必然冲突。
   组件写好后私信组长：组件路径 + 对应哪条路由，由组长统一替换 `component`。
   **例外**：登录守卫由 M1 统一加（见第 4 条），其他模块不要动这个文件。
3. **不要改公共文件**：`App.vue`、`main.ts`、`api/client.ts`、`components/PagePlaceholder.vue`
   是全体共用的，要改先提 issue 说明，别直接动手。
4. **鉴权三件套由 M1 维护，其他人只读**（2026-12-09 组长授权）：
   - `apps/web/src/api/auth.ts`（新建）：token 存取，导出 `getToken / setToken / clearToken / isTokenExpired`；
   - `apps/web/src/api/client.ts`：统一注入 `Authorization`；`X-Project-Id` **有当前项目才带**，不要一律硬加；
   - `apps/web/src/router/index.ts`：登录守卫。
   三处合并成一个 PR 提交、组长 review。其他模块**不要另写 fetch 客户端或 token 存储**，直接用 `request()`。
5. 页面里要调后端接口，用 `api/client.ts` 的 `request()`；不要自己 new 一个 fetch 客户端。

## 3. 后端怎么改

1. **只写自己包下的类**：`com.minibrowser.server.m{你的模块}`，不要往别的包里塞文件。
2. **不要改启动类和健康检查**：`ServerApplication.java`、`controller/HealthController.java` 是公共的，别动。
3. **新建/改表：只改 `apps/server/src/main/resources/db/schema.sql`，就这一处。**

   - 它是**唯一**会被自动执行的建表脚本：`spring.sql.init.schema-locations: classpath:db/schema.sql` + `mode: always`，每次启动跑一遍；全部是 `CREATE TABLE IF NOT EXISTS`，重复执行无副作用。
   - **不要新建 `V1__xxx.sql` / `V2__xxx.sql` 这类文件。** 项目里没有 Flyway 也没有 Liquibase（`pom.xml` 里 grep 结果为 0），`db/Vn__*.sql` 不会被执行——名字长得像迁移，实际只是文档，改完不生效。
   - **先改 `schema.sql`，再改实体**：`ddl-auto=validate` 会在启动时校验实体与表是否一致，不一致直接报 missing table / wrong column，起不来。
   - 遵守 `schema.sql` 文件头那 5 条 H2 / PostgreSQL 兼容约束：不用 JSONB（JSON 存 `VARCHAR(4000)`）、不用 `AUTO_INCREMENT`、不建物理外键、**枚举不加 CHECK**、时间统一 `TIMESTAMP`。枚举值域写进契约的 `enum`，不要写进 DDL——DB 的 CHECK 只在 PostgreSQL 有，H2 跑不到，本地测试永远测不出来。
   - `schema.sql` 是六个人共写的同一个文件：**只追加自己的块，不改别人已有的表和索引**。顺序 M1 → M6 → M2 补索引（谁后合谁把冲突解在文件尾部）。
4. 跨模块要数据：走契约调接口，**不要直接 new 别人的 Service**。
   比如 M4 要任务事件，调 C3 的读接口，不要 import `m3` 包里的类。

## 4. 契约怎么改（改之前先问）

契约单一真源：`packages/contracts/openapi/v0.1.json`。

```bash
# 1. 改 openapi/v0.1.json，加你的接口和字段
# 2. 重新生成 TS 类型
npm run gen:types
# 3. 自检
npm run check:contracts
# 4. 提交 PR，全员 review 通过后合并
```

规矩：
- **禁止手写类型副本**：TS 类型和 Java DTO 都从真源生成，不要在代码里另写一份一模一样的类。
- **加字段要先说**：你的改动影响别人怎么传参，PR 里写清楚"谁提供、谁消费"。
- WebSocket 帧协议暂时不在 OpenAPI 里（骨架边界），M2 实现时要补 schema。

**细则看 [`packages/contracts/CONTRIBUTING.md`](packages/contracts/CONTRIBUTING.md)**：`check:contracts` 的 12 种报错各是什么意思、错误码该加在哪一行、可空字段只有哪两种写法、409 扩展错误体为什么必须写成 `allOf`。改契约前先看这份，能省掉大部分返工。

## 5. 分支与提交

```bash
git checkout -b feature/v0.1/你的名字   # 从 main 切
# 写代码、提交
git push origin feature/v0.1/你的名字
# 在 GitHub 上发 PR 到 main，等 CI 过 + 组长 review
```

- **禁止直推 main**（main 是保护分支）。
- **Key 永不提交**：密钥只放本地 `.env`（`.gitignore` 已排除），每人自己申请。
- 每个 PR 必须通过 CI：`npm run check` + `./mvnw test`。

## 6. 常见撞车场景与处理

| 场景 | 正确做法 |
|---|---|
| 两人都想改 `router/index.ts` | 都不改，私信组长要加的路由，组长统一改 |
| M3 的事件 M4 也要读 | M4 走 C3 读接口，不 import m3 的类 |
| 你的接口需要别人加字段 | 在契约 PR 里 @ 对方，别自己偷偷改对方代码 |
| 要加表 / 加列 | 改 `apps/server/src/main/resources/db/schema.sql`，**不要新建 `Vn__*.sql`**（没有 Flyway，不会执行）。先改 SQL 再改实体，否则 `ddl-auto=validate` 让你起不来 |
| 加了一个枚举值 | 改契约里的 `enum`，**不要加 DB 的 CHECK 约束**（H2 上不生效，本地测不出来） |
| 拉下来跑不起来 | 先看 README 的"环境准备"和"已验证"；还不行把报错截图发群里 |
| 想改公共文件（App.vue 等） | 先在群里说，组长同意后由组长改；**鉴权三件套是例外**，见第 2 节第 4 条，由 M1 统一改 |
| 要带 token 调接口 | 直接用 `api/client.ts` 的 `request()`，注入已由 M1 统一做，别自己拼 header |
