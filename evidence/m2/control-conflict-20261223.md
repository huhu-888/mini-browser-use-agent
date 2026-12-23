# C2「控制权冲突 0 次」实测（2026-12-23）

## 结论

**PASS。16 并发 × 20 轮 = 320 次请求，冲突 0 次。**

| 指标 | 数值 |
|---|---|
| 并发数 | 16 |
| 轮次 | 20 |
| 总请求 | 320 |
| 状态码分布 | 200 × 140 / 409 × 180 |
| **冲突轮次（版本增量 ≥ 2）** | **0** |
| 无赢家轮次（版本增量 == 0） | 0 |
| 响应版本不一致轮次 | 0 |
| 每轮真抢到的人数 | 恒为 1 |
| 版本增量 | 每轮恰好 +1，20 轮连续 0→20 无跳号 |
| 延迟 | P50 12.0ms / P95 22.5ms / max 27.0ms |
| 同 holder 幂等（200 且版本不变） | 通过 |

原始数据：`_m2_control_conflict-20261223-161152.json`

## 怎么测的

每轮流程：

1. `GET /sessions/{id}` 读当前 `control.holder` 与 `control.version`
2. 目标 holder 取**当前值的反面**（AGENT 就发 HUMAN，反之亦然），保证所有请求都走 CAS 分支
3. 16 个线程各自**先建好 TCP 连接**，`threading.Barrier` 同步后才同时写 socket
4. 16 个请求带**同一个 expectedVersion** 同时打 `POST /sessions/{id}/control`
5. 再 `GET` 一次读最终 `version`，看增量

第 3 步为什么要预连接：`urllib` 每次新建连接要握手，16 个线程的握手完成时间会散开几十毫秒，撞不上 CAS 那个微秒级窗口，测出来必然是「假通过」。先 connect 再等 barrier，才能把发出时间压到同一毫秒内。

## 判定口径（这里踩过坑，记下来）

**不能拿「200 的数量 ≥ 2」当冲突判据。** 第一版脚本就是这么写的，结果 20 轮全报「冲突」，看起来像重大缺陷，其实是尺子错了。

原因在 `transferControl` 的结构：

```java
if (req.holder().equals(e.getControlHolder())) {
    return controlOf(e);          // ← 短路：幂等，不递增版本
}
int updated = repo.casControl(sessionId, req.expectedVersion(), req.holder(), Instant.now());
if (updated == 0) { throw new ApiException(409, "session-version-conflict", ...); }
```

16 个请求同时进来时：

- **一个真抢到**：CAS 把 version 从 v 推到 v+1，返回 v+1
- **晚到几步的**：执行到开头时库里 holder 已经被改成自己要的值 → 短路 `return controlOf(e)` → 返回的**也是 v+1**，但版本是它读到的，不是它推的
- 两者响应体一模一样，光看状态码分不出谁真抢到

**唯一分得出来的是库里的版本增量：**

| 版本增量 | 含义 | 判定 |
|---|---|---|
| +1 | 恰好一个 CAS 成功 | 无冲突 |
| ≥2 | 多个 CAS 成功 | **冲突** |
| 0 | 一个都没成功 | 异常，单独计 |

所以本脚本的硬判据是「单轮版本增量」，200 的数量只作观测指标（它反映的是「有多少并发方在 CAS 之后读到了新状态」）。

**附加判据**：同一轮里所有 200 返回的版本必须彼此一致、且等于最终版本。不一致说明有请求读到转让前旧值却回了 200。本次 20 轮全一致。

## 顺带验证到的东西

- **CAS 是原子的**：`control_version = control_version + 1` 是自增而不是写常量，并发下不可能两个都推进。20 轮版本严格 0→1→…→20，无跳号、无重复。
- **短路是正确且必要的**：同 holder 重复请求返回 200 且版本不变。这条不能删——M3 网络抖动重发 AGENT→AGENT 时如果推走版本，在途的 act 会一起 409，一个步骤窗口就毁了。
- **409 是明确的拒绝，不是排队**：180 次拒绝全部是 `session-version-conflict`，没有出现阻塞等待后成功的情况。

## 这个结论覆盖不到什么

- **只测了 `/control` 这一个入口的并发。** M3 的 `act` 请求带 version 做 CAS，被 control 转让打断时应该 409——那是另一个入口，本次没测。
- **只测了单实例。** 服务是 `deploy-server-1` 单副本。多副本部署时 CAS 仍由数据库行锁兜住，但这条没实测。
- **没有同时跑 Agent。** 本次会话没有真实 Run 在跑，是纯 HTTP 层并发。人机真抢的场景（Agent 正在 act，同时人点接管）需要 M3 配合，属于接管测试的范围，不是这一条。
- **16 并发是上限，不是压测。** 验收要求是「冲突 0 次」，不是「16 并发下 0 次」；本结果说明的是这条路径在 16 并发下未被抢穿。

## 文件

| 文件 | 说明 |
|---|---|
| `_m2_control_conflict.py` | 测试脚本，凭据走 `M2_EMAIL` / `M2_PASSWORD` / `M2_PROJECT_ID` |
| `_m2_control_conflict-20261223-161152.json` | **正式结果，用于验收引用** |
| `_m2_control_conflict-20261223-161101.json` | 4 并发 × 3 轮冒烟，数据有效但规模小 |
| `_m2_control_conflict-20261223-161107-VOID-wrong-judgement.json` | 旧判据产物，报告写 FAIL 是判据错误所致，**不可用于验收**，仅留痕 |

重跑命令：

```bash
export M2_EMAIL=... M2_PASSWORD=... M2_PROJECT_ID=...
python evidence/m2/scripts/_m2_control_conflict.py --rounds 20 --concurrency 16
```
