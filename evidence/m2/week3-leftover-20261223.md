# Week 3 联调结果与遗留问题清单（M2 侧）

- 日期：2026-12-23 初稿；2026-12-24 补入 M3 当日汇报与采信结论、L5 表注释，并完成 L3 实跑（5/5 通过）；
  **2026-12-26 补入 C2 在 `901e977` 上的复跑、C3 根因的代码级定位、C5 假通过对照实验，新增 L12 / L13，并撤回误判的 L10**；
  **同日 `fe6698e` 修掉 L12 并做真机端到端验证（正例 + 反例），L12 由「待拍板」变为「已完成」**；
  **19:28 收到 C4 对时结论，第 5 条改判 PASS（据 C4 自测）；同时更正 L2 里「代码没有写入路径」这一**错判**——写入路径一直存在，是我按变量名 grep 漏了**
- 口径：以飞书契约文档 rev 24 为准，Week 3 = 12.21–12.27
- 范围：本清单只对 M2 负责的部分下结论；他人模块的结论一律写「未收到」，不代填

## 一、出门条件逐条对照

方案 §6.1 对 Week 3 定了 5 条，原文附「未达标项记入清单，Week 4 补齐」。本周要的是「串一遍并记录」，不是全绿。

| # | 出门条件 | 现状 | 判定 | 依据 / 缺口 |
|---|---|---|---|---|
| 1 | 主链 3 步首次跑通 | 各模块自测报告已出，尚无一份统一的「3 步连贯跑通」结论 | **待汇总** | 需组长收各模块结论后统一判定 |
| 2 | 接管切换 ≤2s | M3 于 12-24 报单次 448ms；此前一批 24 次实测为 18 次成功、P50 696ms / P95 1335ms / 最大 1547ms，其中 6 次等满 `PARK_TIMEOUT_MS=3000` 被杀 | **未达标（待重跑）** | 单值不能代表一批。按 ≤2s 口径，那 6 次属「没做到」不是「超时」。见 L1 |
| 3 | 控制权冲突 0 次 | 已实测，两个入口都覆盖；**12-26 在 `901e977` 上原样复跑，仍 PASS** | **PASS** | ① `/control` 入口：16 并发 × 20 轮 = 320 请求，冲突轮次 0，见 `control-conflict-20261223.md`；② `/act` 入口：12-24 补测 5/5 通过，被抢控制权/旧版本/过期帧三类在途请求全部 409 且页面未被操作，见 L3；③ 12-26 换基线复跑（`c2-c3-c5-复测-20261226.md`）：320 次请求、200×149 / 409×171、版本增量 ≥2 的轮次 **0**、无赢家 0、版本序列 0→20 无跳号，说明后续合并没把 CAS 语义改坏 |
| 4 | Profile 复用成功 | 未收到 M6 的联调结论。但**已知的假通过已修掉**：`fe6698e` 把 `judge()` 兜底改成 `UNKNOWN`，12-26 真机复验通过（公开页判 `UNKNOWN`、状态与 `lastVerifiedAt` 均未被改；真登录页仍判 `LOGIN_REQUIRED`） | **待汇总（假通过已修，复用仍未联调）** | C5（`M6 → M2/M3`，Profile 只传引用）由 M6 提供。修的是「判定」这一层，不是「复用」这一层——**两者别混**：前者是「这个 Profile 到底登没登录」，后者是「同一个 Profile 能不能被第二次会话接着用」。见 L12 |
| 5 | 回放时间轴误差 ≤1s | **12-26 19:28 收到 C4（刘双根）结论：已对齐，实测最大偏差 534ms（页面回放 426ms），满足 ≤1s**。机制是他给的三段：M2 `Recording.startedAt` 取 `browser_session.ready_at` 的服务器 UTC 毫秒 → 关键帧 `offsetMs` 相对 `startedAt` 算 → M3 事件 `ts` 也是服务器 UTC 毫秒 → M4 按 `event.ts - recording.startedAt` 取前一帧 | **PASS（据 C4 自测，M2 未独立复核）** | 两点必须分开看，别混成一条：**① 录像回放这条链路**（M2 录像帧 → M4 回放）C4 说 534ms，成立；**② 永久证据帧这条链路**（`agent_run_artifact`）仍是 0 行，见 L2。C4 自己也把这两条点开了，原话是「`agent_run_artifact=0` 是 C3 永久证据帧登记问题，和 M2 录像时间轴对齐是两条链路」 | M2 可在 Week 4 用一次录像回放抽验；证据帧链路归 M3 |

一句话结论：**5 条里 2 条可判 PASS（第 3 条 M2 自己实测，第 5 条据 C4 自测 534ms、M2 未独立复核）、1 条待汇总（第 1 条）、1 条半通（第 4 条的假通过已修，复用仍待 M6 联调）、1 条未达标（第 2 条）**。本周内 M2 能独立判定的只有第 3 条。

> **12-26 补一句**：第 3 条这次是**换基线重跑的**，不是把 12-23 的结论再抄一遍。
> 12-23 之后 main 上又合了 #65 #67 #69 #70，`transferControl` / `casControl` 属于全项目最热的一段代码，
> 不复跑就没法说它还成立。复跑用的是同一份脚本原样，没改判据。

## 二、M2 侧本周完成的（有证据可查）

| 产出 | 证据 |
|---|---|
| C2 控制权冲突并发实测 | `evidence/m2/control-conflict-20261223.md` + `_m2_control_conflict-20261223-161152.json`（正式数据）+ 脚本 `_m2_control_conflict.py` |
| P95 测量脚本与对照 | `evidence/m2/scripts/` 下对应脚本与 4 份对照结果 |
| L3 三道路闸实测 | `evidence/m2/scripts/_m2_act_version_conflict.py` + `_m2_act_version_conflict-20261224-111920.json`（5/5 通过，会话 `05ff2e7c`） |
| L5 死表结论 | 全仓 grep 确认 `browser_session_event` 只有 DDL、0 条 Java 引用，判定为死表；**本周不动 `schema.sql`**（曾加注释后又撤回，见 L5 行）。撤回后该文件与 `origin/main` 逐字节一致 |
| 联调分工表 | 已写入飞书文档，含总表 + 按人速查 |
| **12-26 C2 复跑（换基线）** | `evidence/m2/c2-c3-c5-复测-20261226.md` + `scripts/_m2_control_conflict-20261226-132012.json`。原样用 12-23 的脚本在 `901e977` 上重跑，仍 PASS |
| **12-26 C3 根因定位** | 同上文档 §2。库内 `agent_run_artifact` 0 行 / `agent_run_event` 600 行。~~代码侧 `artifactRepo` 无任何 `save`，`createSnapshot` 业务代码从未调用~~ → **这两句 19:28 后已撤回，是错的**：写入路径 `RunExecutor:791 → RunFinisher:82 → RunEventWriter:65/89` 一直存在（`fa95d6b`，12-22 14:28 入库），我按变量名 `artifactRepo` 去 grep，`RunEventWriter` 里那个变量叫 `artifacts`、方法叫 `saveAndFlush`，于是整条路径被漏掉。0 行的原因仍未定，见 L2 |
| **12-26 C5 假通过对照实验** | 同上文档 §3。同一套 `judge()` 判 `example.com` → `LOGGED_IN`（错），判 `passport.bilibili.com/login` → `LOGIN_REQUIRED`（对） |
| **12-26 撤回 L10** | 全历史核查确认「明文口令入库」是误判，详见 L10 行 |

## 三、遗留问题清单

| 编号 | 问题 | 影响 | 根因 | 补齐动作 | 认领 | 计划 |
|---|---|---|---|---|---|---|
| L1 | 接管切换 ≤2s 未达标 | 出门条件第 2 条无法判 PASS | ① 需人机同场：Agent 正在 act、同时人点接管，M2 侧只能造单侧请求；② M3 12-24 报的 448ms 是单值，未附全样本分布 | 约 M3 起一个可控 Run，两边掐表重跑，给出全样本 P50/P95/最大/失败数 | M2 + M3 | Week 4 |
| L2 | 回放白板：产物清单为空 | 出门条件第 5 条的「证据帧」一半无法判定 | **12-26 晚更正：库内 0 行是事实，但我先前写的「代码里没有写入路径」是错的，已撤回。** ① 库内 `agent_run_artifact` **0 行**、`agent_run_event` **600 行 / 56 个 run / 8 种事件类型、无一条 `ARTIFACT_SCREENSHOT`**，即事件一直在写，产物登记一条都没有；② ~~全仓 `artifactRepo` 无任何 `save`~~ → **错**：写入路径是存在的，`RunExecutor:791 sessionClient.createSnapshot(...)` → `RunFinisher:82 saveScreenshotIfRunning` → `RunEventWriter:65 appendScreenshot` → **`RunEventWriter:89 artifacts.saveAndFlush(frame)`**。我 12-26 下午按变量名 `artifactRepo` 去 grep，而这里的变量叫 `artifacts`、方法叫 `saveAndFlush`，于是整条路径被漏掉；③ ~~`createSnapshot` 业务代码从未调用~~ → **错**，`RunExecutor` 里有 8 处 `screenshots.capture(...)` 调用点（333/351/365/388/415/506/555/712） | **0 行的原因仍未定，但已排除「代码没写」**：写入路径 `fa95d6b`（12-22 14:28）就已进 main，早于库里最后一次 run（12-23 01:44）。另一条可能的拦截也排除了——`appendScreenshot` 要求 key 以 `snap-` 开头且不含 `/`，而 M2 返回的 `snap/<sessionId>/<label>` 会经 `LocalFileObjectStore.normalizePrefix:310` 把 `/` 换成 `-`，变成 `snap-…-<uuid>.jpg`，三项校验都过。剩下两种可能：**那次 run 部署的镜像早于 `fa95d6b`**，或 **`createSnapshot` 运行时抛异常被 `RunExecutor:796` 的 catch 吞成一条 `m3 screenshot skipped` warn**（日志已随容器重建丢失，查不到了）。**要定论只能跑一次新 run 并盯这条 warn** | 需要 M3 跑一次新 run 复现；M2 侧 `POST /sessions/{id}/snapshots` 本身是用例覆盖过的通路径 | M3（朱涛） | Week 4 前 |
| L3 | `act` 带版本被 control 打断时是否 409 | C2「冲突直接拒」的两个入口现在都验过了 | ~~未测~~ → **12-24 实测 5/5 通过**，三道路闸均在 `worker.act` 之前拦住，被拒时页面与 `control.version` 都没变 | 无（脚本 `scripts/_m2_act_version_conflict.py` 可复跑） | M2 | **已完成** |
| L4 | 多副本部署下 CAS 未测 | 当前只有单实例 `docker compose` | CAS 靠数据库行锁（`control_version = control_version + 1`），多副本理论成立但未实测 | 起两副本复跑一次冲突脚本 | M2 | Week 4 |
| L5 | `browser_session_event` 表 0 行，全仓无写入方、无读取方 | 无功能影响 | M2 早期设计残留，回放与审计已统一走 M3 的 `agent_run_event` | **决定：不补数据，也不此时改注释**。原本在 `schema.sql` 表头加过废弃声明（已实测 18 表 58 索引可正常建出），**已于 12-24 撤回**，理由：`schema.sql` 是六人共写且每次启动都执行的文件，本周剩余三天收益（防人误用一张空表）小于风险；Week 4 还要为 M3 补产物登记表、M6 可能加字段，那时一并改，冲突成本最低。撤回后该文件与 `origin/main` 逐字节一致 | M2 | **撤回，改到 Week 4** |
| L6 | 镜像未打 commit label | 验收证据无法从镜像反查提交，只能靠文件级 git log 推断 | Dockerfile 未写 `org.opencontainers.image.revision` | 构建时注入 commit 号 | M2 | Week 4 |
| L7 | 延迟数据全部来自本机回环 | P50 12ms 是零网络延迟下的数，不能代表跨机 | 测试脚本与 server 同机 | 跨机复测一次，单列一份数据 | M2 | Week 4 |
| L8 | 稳定性测试（10 浏览器 × 2 小时）未做 | 出门条件不含，但属 Week 4 演示的前置 | 排期让位给联调 | 独占机器跑一次 | M2 | Week 4 |
| L9 | 契约文档两版并存 | 已导致一次实质错误：分工表把 C5 写成 `M5 → M2/M3`（旧稿口径），实际 C5 是 `M6 → M2/M3` | 本地 `01-调研与方案/` 下的方案 md 是**旧稿**（M5 含 Profile、C5 归 M5、Week 3 区间 12.19–12.25），飞书 rev 24 是新稿（M5 只含工作流、C5 归 M6、区间 12.21–12.27），两份都标 v0.6 | 本地旧稿加「已废弃」抬头并指向飞书 rev 24；后续只认飞书 | M2（组长） | 本周 |
| L10 | ~~`evidence/m3/m3-e2e-rerun-main-20261220.md` 含明文密码~~ | — | **12-26 核查后撤回本条：这是误判。** 全历史核查结果：① `git log --all -- evidence/m3/m3-e2e-rerun-main-20261220.md` 无任何提交，该文件**从未入库**；② `git grep 'humei@test.local'` 扫全部提交，**0 命中**；③ 全历史里 `Passw0rd!` 只出现在 5 个 Java 单测的 fixture 常量（`Passw0rd!2026` / 早期 `Passw0rd!123`），那是测试固定值，不是可用凭据。当时是在 `code` worktree 里 `sed` 到这个文件，而它在该 worktree 的 `git status` 里是 `??`（未跟踪），被当成仓库内容了 | **撤回，不需要修任何文件。** 教训：判定「仓库里有明文口令」必须先 `git log --all -- <path>` 确认入库，光看工作区文件存在不算 | M2 | **已撤回** |
| L11 | M4 回放、M6 Profile 的联调结论尚未汇总归档 | 组长要交的「独立模块自测结论」缺两块 | 各模块自测完未交结论 | 各模块交一份结论，组长汇总 | 各模块负责人 | 本周内 |
| L12 | **C5 假通过：`example.com` 这类不需要登录的公开页，被判成 `LOGGED_IN`** | 出门条件第 4 条「Profile 复用成功」的**前提**——「这个 Profile 真的登着」——原先不成立：`M2ProfileProbe.judge()` 把「看不到登录痕迹」当成「登录着」。**12-26 已修复并真机验证**（见右栏） | `judge()` 第 4 条兜底原本是 `title 非空 / nodes 非空 / 正文非空 → LOGGED_IN`，方向反了。对照实验：`example.com`（从未登录任何账号，`title=Example Domain`、1 个节点、正文 911 字）→ `LOGGED_IN`；`passport.bilibili.com/login`（真登录页）→ `LOGIN_REQUIRED`。**PR #65 没修这条**，它只把第 2、3 条的文本源扩到 `visibleText`，反而把 `meaningful` 的命中面加宽了。复现脚本 `scripts/_m2_profile_judge_contrast.py`（`judge()` 的逐行复刻，词表与分支顺序照抄 `main@278f752`，因为原方法是 `private static` 调不到；**引用时要写明是复刻**）与结果 `scripts/_m2_profile_judge_contrast-20261226-133905.json` 已入库 | **已修：`fe6698e`**（直接推 main，未走 PR）。M6 定 `UNKNOWN` 落库口径为「不改状态、不刷新 `lastVerifiedAt`」——这本来就是 `ProfileStorageService.applyVerifyResult` 的现状，所以落库逻辑一个字没动，只改了兜底那一行的返回值。另改 2 个单测：原 `loggedInPageReturnsLoggedInAndStopsSession` / `nullVisibleTextFallsBackToTitleAndNodes` 断言的正是假通过，已改名并改断言为 `UNKNOWN` | M6（胡轩齐）定性 + 拍板，M2 复核 | **12-26 已完成** |
| L13 | 幂等短路的 `/control` 返回「读时刻」的 control 快照，并发下可能已过期 | 调用方被告诉「你还持有控制权 v」而库里已经是别人的 `v+1`。**不影响一票否决项**：版本仍只 +1、仍只有一个赢家，且下一次 `act` 会拿到 409，不会静默改坏页面 | `transferControl` 在 `req.holder() == e.getControlHolder()` 时直接 `return controlOf(e)`，`e` 来自方法开头那一次 `load()`，不重读。**但这不是幂等分支独有的问题**：CAS 赢家路径里 `fresh = load()` 之后同样有窗口，任何「读后即返回」的端点都有。12-26 复现 12 轮：**11 轮 stale**（第 1 轮幂等请求自己落了 409，属正常时序）。复现脚本 `scripts/_m2_control_idem_stale.py` 与结果 `scripts/_m2_control_idem_stale-20261226-133511.json` 已入库，可复跑。窗口成因是幂等路径最快、必然先读到 | **12-26 判断：不改代码，记为已知窗口。** 理由：① 加一次重读只能收窄窗口、关不掉（真正的原子确认只能靠 CAS）；② 幂等分支存在的意义就是「重复请求不递增版本」，改成 CAS 会推翻这个语义；③ 收益小于在联调尾声动最热代码的风险。Week 4 若要收，做法是新增一条 `set control_version = control_version where id=? and control_version=? and control_holder=?` 的确认语句，返回 0 则改返 409 | M2 | Week 4 评估 |

### L12 修复的真机验证（2026-12-26，`main@fe6698e`）

单测里 `observation` 是 mock 的，证明不了端到端。这里补的是真机：密文用 `PROFILE_KEY_V1` 真加密，worker 真解密、真注入 `storageState`、真打开页面。

| 用例 | Profile / 站点 | 返回 | 复查 | 结论 |
|---|---|---|---|---|
| 公开页兜底 | `prof_3d6b1d49…` / `https://example.com` | `result=UNKNOWN`、`profileStatus=UNVERIFIED`、2940ms | `status` 仍 `UNVERIFIED`、`lastVerifiedAt` 仍 `null` | **PASS** |
| 真登录页强信号 | `prof_730a9a07…` / `https://passport.bilibili.com/login` | `result=LOGIN_REQUIRED`、`profileStatus=EXPIRED`、2817ms | —（这条写库属预期） | **PASS** |

- 走了哪些代码：`POST /profiles/{id}/verify` → `ProfileVerifier.verify`（快照，`cipherPresent=true` 且状态非 `EXPIRED`/`LOGGED_OUT` 才继续）→ `M2ProfileProbe.probe`（`sessions.create` → `observe` → `act navigate` → 轮询到稳 → `judge`）→ `applyVerifyResult`（`UNKNOWN` 不写库）。
- worker 侧对得上：`11:58:24.733 已启动会话 33e39a9e…（已注入登录态）` → `11:58:26.905 已关闭`，2.17s，与 HTTP 的 2.96s 吻合。
- 脚本 `scripts/_m2_c5_live_verify.py`、`scripts/_m2_c5_negative_control.py`、`scripts/_m2_make_cipher.js`（造密文，密钥从 argv 读、不打印），结果 `scripts/_m2_c5_live_verify-20261226-115826.json`。

**这里有个差点记错的坑，写在前面**：第一次验证时塞的是随手 base64 的垃圾字节，worker 解不开 → `sessions.create` 抛 `WorkerUnavailableException` → `probe` 在 catch 里直接 `return UNKNOWN`。那次返回的 `UNKNOWN` 是「探测失败」，**根本没进 `judge()`**，耗时只有 0.82s。同样是「看到 `UNKNOWN` 就记 PASS」，和 L12 本身是同一类错误。判据改成三条：耗时 > 1s、worker 日志有会话、日志无「探测失败」。另注意：**无密文的 Profile 在 `ProfileVerifier` 第一步就 `return UNKNOWN`**，也走不到 `judge()`，要验判定必须先 `PUT /storage-ref` 塞真密文。



### L3 实测结果（`scripts/_m2_act_version_conflict.py`，2026-12-24 已跑）

要回答的是：**M3 在途的 act 撞上控制权被抢走时，是明确拒绝，还是"点了一半再报错"。**

读 `SessionService.act` 得到的顺序是 490 行查 holder → 498 行查 `expectedVersion` → 508 行查 `observationId` → **537 行才调 `worker.act`**。三道路闸全在动页面之前，所以脚本的硬断言不是"返回 409"，而是**每次 409 时页面地址和 `control.version` 都没有变**——返回码对、页面已经动过，是这类测试最典型的假阳性。

**实测结论：5/5 通过，三条闸都在碰页面之前拦住了。** 会话 `05ff2e7c-bd60-4240-b081-1fa30c8e08ce`，结果文件 `scripts/_m2_act_version_conflict-20261224-111920.json`。

| 用例 | 构造 | 实测 | 它证明什么 |
|---|---|---|---|
| A | holder=HUMAN + 当前版本 | 409 `session-state-conflict`，页面仍 `example.com`，version 1→1 | 人接管后，agent 的动作被拒 |
| B | holder=HUMAN + **旧**版本 | 仍是 409 `session-state-conflict`，页面没动，version 1→1 | **顺序证明**：若先比版本，这里会返 `session-version-conflict`。实测返的是 state-conflict，说明 holder 检查确实在前 |
| C | 往返回 AGENT + **旧**版本 | 409 `session-version-conflict`，页面没动，version 2→2 | 版本过期的在途请求被拒，即使 holder 已经还给它 |
| D | AGENT + 当前版本 + 最新帧 | 200 `ok=true`，`url=https://example.org/` | 对照组：没有 D，A~C 全 409 也可能只是"这会话根本动不了" |
| E | 复用 D 用过的帧 | 409 `observation-stale`，页面没动，version 2→2 | 契约"act 后该 ID 即失效"确实生效 |

交叉核对：跑完后查库，该会话最终 `current_url=https://example.org/`、`control_version=2`、`holder=AGENT`，与"基线→A拒→B拒→C往返到 2→D跳转→E拒"这条线完全一致。

三个实现上的坑，写进脚本注释了，避免以后有人照着错误的方式改：

1. **判据不能用 `GET /sessions/{id}` 的 `currentUrl`。** 契约的 `SessionResponse` 里根本没有这个字段（它只在列表接口的 `SessionListItem` 上）。第一次实跑就撞了：act 明明成功、库里 `current_url` 也确实写成了 `https://example.com/`，但详情接口返回 `None`，于是"没变"变成 `None == None`，断言恒真。**这是脚本自己的前置检查拦下来的**，不是服务的问题。现在判据改成 `GET /sessions/{id}/observation` 的 `url`——取自 worker 抓帧时页面的真实地址（`PageAction.safeUrl`），导航成功就会变。
2. **C 用例不能靠重复 `/control` 造。** 同 holder 的重复请求是 no-op、不递增版本，所以"holder 还是 AGENT 但版本是旧的"只能用 HUMAN → AGENT 往返造出来。这恰好也是真实场景：M3 拿着版本 v 去 act，中途用户接管又还回来，版本已经 +2。
3. **基线页与探测页必须是不同 URL**（`example.com` → `example.org`）。一样的话，即使动作偷偷执行了地址也不变，断言永远为真。

退出码约定：`2` = 环境不通没测到（缺变量、连不上、READY 超时），`1` = 前提被破坏或断言失败。**「没测到」不产出通过**，这条写死在脚本里，避免 CI 把没跑起来当绿。

复跑方法：先起 `docker compose up -d`，注册一个测试账号并建项目（`POST /auth/register` → `POST /auth/login` → `POST /projects` 拿 `id`），然后按脚本头部的三行环境变量跑。脚本会自己建会话、跑完停掉。

## 四、M3 于 12-24 的汇报及采信情况

M3 当日口头汇报「飞书安排的 M3 六项联调任务已经逐项完成本地验证」。按可复核程度逐条拆分如下。**记原话不等于认结论**，能采信到什么程度写在这一列。

| M3 原话 | 对应分工表条目 | 采信程度 | 理由 |
|---|---|---|---|
| 六项任务已逐项完成本地验证 | 按人速查表：朱涛 6 项（C1、主链、C2 接管、C2 冲突配合、C3、C5 消费） | 仅记声明 | 未附逐项结论、环境、命令、数据，无法复核 |
| 人工接管实测 448ms | C2 人工接管切换（M2 ↔ M3） | 记声明，不采信为判定依据 | 单值不能代表一批；此前 24 次批次 P95 1335ms、6 次失败等满 3000ms |
| 事件落帧及回放正常 | C3 事件只追加（M3 → M4/M6） | **不采信** | 仓库中 `agent_run_artifact` 无写入方；若指 `agent_run_event` 则本来就正常，与「回放白板」根因不是一件事 |
| 并发接管未出现重复交权 | C2 控制权冲突 0 次（M2 主责、M3 配合） | 采信为 M3 侧配合证据 | 属其 takeover 侧并发结论；出门条件第 3 条归 M2 主责，已独立实测 PASS，两者不互相替代 |
| 与 M2、M6 最新分支组合联调已通过 | 主链 3 步（M2 ↔ M3）＋ C5 Profile（M6 → M2/M3） | 仅记声明 | 未附场景、接口、返回；「组合」所用分支与 commit 号未记录，他人无法复现 |
| 后续配合真实登录态及部署环境验收 | C5 Profile（M6 的 `verify` 待落地）＋ L7 跨机延迟 | 采信为待办确认 | 与 M2 侧 L7 结论一致，双方对「还没做」认知相同 |

补充事实（已核实）：M3 最后一次推送为 **12-19 17:51 `23ec308`**（`feature/v0.1/zhutao-m3-integration`），该提交**已合入 `main`**，故 M3 已推代码对 M4 可见、不构成阻塞。12-19 18:00 之后无任何 M3 提交，其本地是否存在未推改动，需 M3 说明。

## 五、需要协调的事（原「三件事」，第 2 件 12-26 已完成）

1. **和 M3 对齐 L2 的说法**。要讲准：不是「事件没写」（`agent_run_event` 有 600 行），是「产物清单没登记」（`agent_run_artifact` 0 行，且仓库里没有写它的代码）。说错了他会回「我事件一直在写」，问题就推不动。
2. ~~和 M6 对齐 C5 的判定口径~~ → **12-26 已完成，不用再协调**。胡轩齐选了「`UNKNOWN` 不写库」这条口径，而这本来就是 `applyVerifyResult` 的现状，所以落库逻辑没动，只改了 `judge()` 兜底那一个 `return`，`fe6698e` 直接推 main 并已真机验证（见上面「L12 修复的真机验证」）。**留给他的只剩一条副作用要知会**：拿 `example.com` 做演示会卡住——新 Profile 是 `UNVERIFIED`，判 `UNKNOWN` 后状态不变，M3 `RunExecutor:169` 只认 `VALID`，会 `markWaitingConfig("profile-login-required")`。这是正确行为，但演示必须换真登录的站点。
3. **Week 4 演示前约一次人机真抢**。它不在 Week 3 出门条件里，但 Week 4 三项独立演示中的人工接管要真演，得留出排练时间。

## 六、本清单不覆盖什么

- 主链 3 步的实际跑通情况、M4 回放结果、M6 Profile 结果——都在他人模块，本文只记「未收到」，不替他们下结论。
- 契约本身是否需要变更：本周 M2 侧未改动任何契约字段，第 5.1 节要求的「变更后的接口文档」本周为空。
