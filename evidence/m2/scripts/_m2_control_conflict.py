#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""C2「控制权冲突 0 次」并发实测。

只测一件事：**同一个 expectedVersion 被 N 个调用方同时拿去抢，服务端会不会让
两个以上的人同时拿到控制权。**

为什么必须这么测
----------------
`SessionService.transferControl` 的写操作是 `casControl`：
    UPDATE browser_session SET control_version = control_version + 1
     WHERE id = ? AND control_version = ?
单条 UPDATE 靠数据库行锁天然原子，**这条 SQL 本身不可能让两个人同时成功**。
所以真正要验的不是 SQL，而是 SQL 外面那层：`@Transactional` 的事务边界、
连接池复用、以及 `load()` 读出 holder 之后到 `casControl` 之间那个 TOCTOU 窗口。
把 SQL 写成对的、把事务写错，一样会出现「两个都成功」。

测量口径（必须先讲清，否则数据会被误读）
----------------------------------------
**判冲突只能看版本增量，不能看 200 的数量。** 这是第一版脚本踩过的坑，记录在此。

`transferControl` 里 CAS 成功之后会 `load()` 一次拿到 fresh 再返回，于是同一轮
并发里会出现两种都返回 200 的请求：
  a) 真抢到的那个：CAS 把 version 从 v 推到 v+1，返回 v+1；
  b) 晚到一步的那个：执行到开头 `if (req.holder().equals(e.getControlHolder()))`
     时库里 holder 已经被 a) 改成自己要的值，直接短路 `return controlOf(e)`，
     返回的也是 v+1，**但版本是它读到的，不是它推的**。
两者的响应体一模一样，光凭 200 分不出谁真抢到。唯一分得出来的是库里的版本：
  - 版本恰好 +1 → 只有一个 CAS 成功 → **无冲突**
  - 版本 +2 或更多 → 多个 CAS 成功 → **冲突**
  - 版本 +0 → 一个都没成功（全被拒）→ 异常，单独计数别混进冲突

所以：
1. **冲突判据**：单轮 `versionAfter != versionBefore + 1`（其中 >1 记冲突，==0 记无赢家）。
2. **200 数量只作观测指标**：它说明「N 个并发方里有 k 个在 CAS 之后读到了新状态」，
   反映的是响应一致性，不是冲突。
3. **一致性附加判据**：同一轮里所有 200 返回的版本必须彼此相同、且等于
   `versionAfter`。出现不一致说明有请求读到了转让前的旧值却回了 200，另算缺陷。
4. **幂等单测**：用与当前 holder 相同的值再打一次，必须 200 且版本不变，单独记
   `idempotentCheck`，不混进冲突统计。

不碰别人的东西
--------------
只操作探针项目下自己新建的会话，测完 stop 掉。不动用户账号下任何已有会话。
"""
import http.client
import json
import os
import statistics
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

BASE = os.environ.get("M2_BASE", "http://localhost:8080/api")
PID = os.environ.get("M2_PROJECT_ID", "")
EMAIL = os.environ.get("M2_EMAIL", "")
PASSWORD = os.environ.get("M2_PASSWORD", "")

CONCURRENCY = 8
ROUNDS = 20


def _parse_base():
    u = urllib.parse.urlparse(BASE)
    host = u.hostname or "localhost"
    port = u.port or (443 if u.scheme == "https" else 80)
    prefix = u.path.rstrip("/")
    return host, port, prefix


HOST, PORT, PREFIX = _parse_base()


def call(method, path, body=None, token=None, timeout=180):
    """主线程用的普通调用（读会话、建会话、停止会话）。"""
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    req.add_header("X-Project-Id", PID)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode()
            return r.status, (json.loads(txt) if txt.strip() else None)
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, json.loads(txt)
        except Exception:
            return e.code, txt


def fire_one(path, payload, token, barrier, out, idx):
    """一个并发单元：先建好 TCP 连接，barrier 一放就同时写 socket。

    为什么不直接 urllib.post：每次新建连接要握手，8 个线程的握手完成时间会散开
    几十毫秒，撞不上 CAS 那个微秒级窗口。先 connect 再等 barrier，能把发出时间
    压到同一毫秒内，这才是真并发。
    """
    conn = http.client.HTTPConnection(HOST, PORT, timeout=120)
    try:
        conn.connect()
        barrier.wait(timeout=30)
        t0 = time.time()
        conn.request("POST", path, body=json.dumps(payload), headers={
            "Content-Type": "application/json",
            "X-Project-Id": PID,
            "Authorization": "Bearer " + token,
        })
        resp = conn.getresponse()
        raw = resp.read().decode()
        dt = (time.time() - t0) * 1000
        try:
            parsed = json.loads(raw) if raw.strip() else None
        except Exception:
            parsed = raw
        out[idx] = {"status": resp.status, "body": parsed, "ms": dt}
    except Exception as e:  # 连接层失败也要记下来，不能静默当成 409
        out[idx] = {"status": -1, "body": str(e), "ms": None}
    finally:
        try:
            conn.close()
        except Exception:
            pass


def run_round(session_id, holder_before, version_before, token, concurrency):
    """一轮：N 个请求带同一个 expectedVersion 同时抢。"""
    target = "HUMAN" if holder_before == "AGENT" else "AGENT"
    reason = "user_takeover" if target == "HUMAN" else "agent_handover"
    payload = {"holder": target, "expectedVersion": version_before, "reason": reason}

    path = "%s/sessions/%s/control" % (PREFIX, session_id)
    barrier = threading.Barrier(concurrency)
    out = [None] * concurrency
    threads = [
        threading.Thread(target=fire_one, args=(path, payload, token, barrier, out, i))
        for i in range(concurrency)
    ]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=150)

    counts = {}
    latencies = []
    winners = []
    for r in out:
        if r is None:
            counts["<no-response>"] = counts.get("<no-response>", 0) + 1
            continue
        counts[str(r["status"])] = counts.get(str(r["status"]), 0) + 1
        if r["ms"] is not None:
            latencies.append(r["ms"])
        if r["status"] == 200:
            winners.append((r["body"] or {}).get("version"))

    return {
        "targetHolder": target,
        "expectedVersion": version_before,
        "statusCounts": counts,
        "winnerVersions": winners,
        "latencyMs": latencies,
    }


def main():
    global CONCURRENCY, ROUNDS
    missing = [k for k, v in (("M2_EMAIL", EMAIL), ("M2_PASSWORD", PASSWORD),
                              ("M2_PROJECT_ID", PID)) if not v]
    if missing:
        sys.exit("缺少环境变量：%s（见文件头用法）" % ", ".join(missing))

    args = sys.argv[1:]
    if "--concurrency" in args:
        CONCURRENCY = int(args[args.index("--concurrency") + 1])
    if "--rounds" in args:
        ROUNDS = int(args[args.index("--rounds") + 1])
    keep = "--keep" in args

    st, body = call("POST", "/auth/login", {"email": EMAIL, "password": PASSWORD})
    if st != 200:
        sys.exit("登录失败 %s：%s" % (st, body))
    token = body["token"]

    # 独立新建会话，不碰任何已有会话
    st, sess = call("POST", "/sessions", {
        "viewport": {"width": 1280, "height": 900},
        "idleTimeoutSeconds": 600,
        "recording": {"enabled": False},
    }, token)
    if st not in (200, 201):
        sys.exit("建会话失败 %s：%s" % (st, sess))
    sid = sess["sessionId"]
    print("会话 %s 已建，status=%s" % (sid, sess.get("status")))

    # 等 READY（requireReady 会把非 READY 直接拒掉）
    deadline = time.time() + 90
    while time.time() < deadline:
        st, cur = call("GET", "/sessions/" + sid, token=token)
        if st == 200 and cur.get("status") == "READY":
            break
        time.sleep(0.5)
    else:
        call("POST", "/sessions/%s/stop" % sid, {}, token)
        sys.exit("会话 90 秒内没到 READY，放弃")

    detail = []
    conflict_rounds = 0
    no_winner_rounds = 0
    inconsistent_rounds = 0
    all_lat = []
    total_status = {}

    for i in range(ROUNDS):
        st, cur = call("GET", "/sessions/" + sid, token=token)
        if st != 200:
            sys.exit("读会话失败 %s：%s" % (st, cur))
        ctl = cur.get("control") or {}
        hb, vb = ctl.get("holder"), ctl.get("version")
        if hb is None or vb is None:
            sys.exit("会话响应里没有 control 字段，契约对不上：%s" % cur)

        r = run_round(sid, hb, vb, token, CONCURRENCY)

        st2, after = call("GET", "/sessions/" + sid, token=token)
        va = ((after or {}).get("control") or {}).get("version")

        # 硬判据只看版本增量：+1 = 恰好一个 CAS 成功；>=2 = 冲突；0 = 全被拒
        delta = None if (va is None or vb is None) else va - vb
        conflict = delta is not None and delta >= 2
        no_winner = delta == 0

        # 附加判据：200 的响应体版本必须彼此一致且等于最终版本
        winners = [v for v in r["winnerVersions"] if v is not None]
        inconsistent = bool(winners) and (len(set(winners)) > 1 or winners[0] != va)

        # 200 里有多少是幂等短路返回的：总数减去真正推进版本的那几个
        ok_count = r["statusCounts"].get("200", 0)
        cas_winners = delta if (delta is not None and delta > 0) else 0
        noop_returns = ok_count - cas_winners if ok_count >= cas_winners else 0

        if conflict:
            conflict_rounds += 1
        if no_winner:
            no_winner_rounds += 1
        if inconsistent:
            inconsistent_rounds += 1
        all_lat.extend(r["latencyMs"])
        for k, v in r["statusCounts"].items():
            total_status[k] = total_status.get(k, 0) + v

        detail.append({
            "round": i + 1,
            "holderBefore": hb,
            "versionBefore": vb,
            "versionAfter": va,
            "versionDelta": delta,
            "targetHolder": r["targetHolder"],
            "statusCounts": r["statusCounts"],
            "status200": ok_count,
            "casWinners": cas_winners,
            "noopReturns": noop_returns,
            "winnerVersions": winners,
            "latencyMs": [round(x, 1) for x in r["latencyMs"]],
            "conflict": conflict,
            "noWinner": no_winner,
            "inconsistent": inconsistent,
        })
        flag = "冲突!" if conflict else ("无赢家" if no_winner else "ok")
        if inconsistent:
            flag += "+响应版本不一致"
        print("  第 %2d 轮 %s v%s -> %s  v%s  Δ=%s  200×%d(真抢%d/短路%d)  %s" %
              (i + 1, hb, vb, r["targetHolder"], va, delta,
               ok_count, cas_winners, noop_returns, flag))

    # 幂等旁证：用与当前 holder 相同的值再打一次，必须 200 且版本不变
    st, cur = call("GET", "/sessions/" + sid, token=token)
    ctl = cur.get("control") or {}
    idem = {"holder": ctl.get("holder"), "versionBefore": ctl.get("version")}
    st_i, body_i = call("POST", "/sessions/%s/control" % sid,
                        {"holder": ctl.get("holder"),
                         "expectedVersion": ctl.get("version"),
                         "reason": "agent_handover"}, token)
    st, cur2 = call("GET", "/sessions/" + sid, token=token)
    idem["status"] = st_i
    idem["versionAfter"] = ((cur2 or {}).get("control") or {}).get("version")
    idem["noOpOk"] = (st_i == 200 and idem["versionAfter"] == idem["versionBefore"])

    if not keep:
        call("POST", "/sessions/%s/stop" % sid, {}, token)

    all_lat.sort()
    p50 = round(statistics.median(all_lat), 1) if all_lat else None
    p95 = round(all_lat[int(len(all_lat) * 0.95) - 1], 1) if all_lat else None

    verdict = "PASS" if (conflict_rounds == 0 and no_winner_rounds == 0
                         and inconsistent_rounds == 0) else "FAIL"
    report = {
        "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "base": BASE,
        "sessionId": sid,
        "concurrency": CONCURRENCY,
        "rounds": ROUNDS,
        "judgementNote": (
            "冲突判据是「单轮版本增量 > 1」，不是「200 数量 >= 2」。"
            "同一持有者的重复请求会在 transferControl 开头短路返回 200 且版本不变，"
            "与真正抢到的响应体无法区分；版本只 +1 就说明只有一个 CAS 成功。"
        ),
        "summary": {
            "totalRequests": CONCURRENCY * ROUNDS,
            "statusCounts": total_status,
            "conflictRounds": conflict_rounds,
            "noWinnerRounds": no_winner_rounds,
            "inconsistentResponseRounds": inconsistent_rounds,
            "latencyP50Ms": p50,
            "latencyP95Ms": p95,
            "latencyMaxMs": round(max(all_lat), 1) if all_lat else None,
        },
        "idempotentCheck": idem,
        "verdict": verdict,
        "detail": detail,
    }

    out_path = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                            "_m2_control_conflict-%s.json" % time.strftime("%Y%m%d-%H%M%S"))
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=1)

    print("\n=== 结论 ===")
    print("并发 %d × %d 轮 = %d 次请求" % (CONCURRENCY, ROUNDS, CONCURRENCY * ROUNDS))
    print("状态码分布：%s" % total_status)
    print("冲突轮次（版本增量 >= 2）：%d" % conflict_rounds)
    print("无赢家轮次（版本增量 == 0）：%d" % no_winner_rounds)
    print("响应版本不一致轮次：%d" % inconsistent_rounds)
    print("延迟 P50 %sms / P95 %sms / max %sms" % (p50, p95, report["summary"]["latencyMaxMs"]))
    print("同 holder 幂等（200 且版本不变）：%s" % idem["noOpOk"])
    print("判定：%s" % verdict)
    print("原始数据：%s" % out_path)


if __name__ == "__main__":
    main()
