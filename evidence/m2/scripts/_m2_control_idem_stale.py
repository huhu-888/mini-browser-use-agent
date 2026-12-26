# -*- coding: utf-8 -*-
"""复现：`transferControl` 的幂等短路分支返回「读时刻」的旧快照（遗留清单 L13）。

## 被测代码（`SessionService.transferControl`）

    BrowserSessionEntity e = load(projectId, sessionId);      // 时刻 T1 读到 {holder, version}
    requireReady(e, "转让控制权");
    if (req.holder().equals(e.getControlHolder())) {
        return controlOf(e);                                  // 直接返回 T1 的快照，不重读库
    }
    int updated = repo.casControl(sessionId, req.expectedVersion(), req.holder(), now);
    ...

方法注释写的是「把真实版本如实告诉对方」，契约写的是「响应体就是会话上的 control 字段本身，
调用方拿到就能直接覆盖本地副本」。若在 T1 之后、`return` 之前另一个请求 CAS 成功，
幂等请求的返回体就已经不是库里的值了。

## 怎么构造

两个请求**同刻出发**（`threading.Barrier(2)`），对同一个 session：

- `idem`：目标 holder = 当前 holder → 必然走幂等短路，不递增版本
- `flip`：目标 holder = **另一侧** → 走真 CAS

两者用 `expectedVersion = v0`。判据只比一件事：`idem` 的返回体里的
`{holder, version}` 是否等于**跑完之后**库里的实际值。

## 这不是缺陷报告，是边界记录

- 它**不破坏**「控制权冲突 0 次」这条一票否决项：版本仍只 +1、仍只有一个赢家，
  且调用方下一次 `act` 会拿到 409 `session-version-conflict`，不会静默改坏页面。
- 它**不是幂等分支独有**：CAS 赢家路径里 `fresh = load()` 之后同样有窗口，
  任何「读后即返回」的端点都有。之所以这里能稳定复现，是因为幂等路径最快、必然先读到。
- 所以本脚本的用途是**把窗口量化出来**，不是证明有 bug。判据里不出现「应该改成什么」。

## 跑法

    export M2_BASE='http://localhost:8080/api'
    export M2_EMAIL='<账号 A>'      # 造幂等请求
    export M2_PASSWORD='<口令 A>'
    export M2_EMAIL2='<账号 B>'     # 造对冲 CAS 请求（同项目成员）
    export M2_PASSWORD2='<口令 B>'
    export M2_PROJECT_ID='<projects.id>'
    export M2_PG_CONTAINER='m2-humei-postgres-1'   # 可选，要能 docker exec 查库

    python _m2_control_idem_stale.py 10          # 跑 10 轮，结果写 JSON

脚本自己建会话、跑完停掉。退出码：`2` = 环境不通没测到（缺变量、连不上、登录失败），
`1` = 一轮都没能判定，`0` = 跑完（**注意 0 不代表窗口是闭合的，看 JSON 里的 stale 计数**）。
"""
import json
import os
import subprocess
import sys
import threading
import urllib.error
import urllib.request
from datetime import datetime, timezone

BASE = os.environ.get("M2_BASE", "http://localhost:8080/api")
PG = os.environ.get("M2_PG_CONTAINER", "m2-humei-postgres-1")
DB = os.environ.get("M2_PG_DB", "minibrowser")
USER = os.environ.get("M2_PG_USER", "minibrowser")


def need(name):
    v = os.environ.get(name)
    if not v:
        print(f"缺环境变量 {name}", file=sys.stderr)
        sys.exit(2)
    return v


def call(method, path, token=None, body=None, project=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    if project:
        req.add_header("X-Project-Id", project)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, {"raw": raw[:200]}


def psql(sql):
    r = subprocess.run(["docker", "exec", PG, "psql", "-U", USER, "-d", DB,
                        "-t", "-A", "-c", sql], capture_output=True, text=True)
    if r.returncode != 0:
        print("查库失败，判不了：\n" + r.stderr[:300], file=sys.stderr)
        sys.exit(2)
    return r.stdout.strip()


def login(email, pw):
    st, tok = call("POST", "/auth/login", body={"email": email, "password": pw})
    if st != 200 or "token" not in tok:
        print(f"登录失败 {email} -> {st} {tok}", file=sys.stderr)
        sys.exit(2)
    return tok["token"]


def main():
    rounds = int(sys.argv[1]) if len(sys.argv) > 1 else 10
    email_a, pw_a = need("M2_EMAIL"), need("M2_PASSWORD")
    email_b, pw_b = need("M2_EMAIL2"), need("M2_PASSWORD2")
    pid = need("M2_PROJECT_ID")

    ta, tb = login(email_a, pw_a), login(email_b, pw_b)

    st, sess = call("POST", "/sessions", token=ta, project=pid,
                    body={"purpose": "run", "idleTimeoutSeconds": 3600})
    if st not in (200, 201):
        print(f"建会话失败 {st} {sess}", file=sys.stderr)
        sys.exit(2)
    sid = sess.get("sessionId")
    print("会话", sid)

    detail, stale, undecided = [], 0, 0
    try:
        for i in range(1, rounds + 1):
            st, s = call("GET", f"/sessions/{sid}", token=ta, project=pid)
            if st != 200:
                print(f"第{i}轮 读会话失败 {st}", file=sys.stderr)
                undecided += 1
                continue
            holder, v0 = s["control"]["holder"], s["control"]["version"]
            other = "HUMAN" if holder == "AGENT" else "AGENT"

            barrier = threading.Barrier(2)
            res = {}

            def idem():
                barrier.wait()
                res["idem"] = call("POST", f"/sessions/{sid}/control", token=tb, project=pid,
                                   body={"holder": holder, "expectedVersion": v0,
                                         "reason": "agent_handover"})

            def flip():
                barrier.wait()
                res["flip"] = call("POST", f"/sessions/{sid}/control", token=ta, project=pid,
                                   body={"holder": other, "expectedVersion": v0,
                                         "reason": "user_takeover"})

            ts = [threading.Thread(target=idem), threading.Thread(target=flip)]
            for t in ts:
                t.start()
            for t in ts:
                t.join()

            icode, ibody = res["idem"]
            fcode, _ = res["flip"]
            raw = psql(f"select control_holder||'/'||control_version "
                       f"from browser_session where id='{sid}';")
            if "/" not in raw:
                print(f"第{i}轮 查不到库内值，跳过", file=sys.stderr)
                undecided += 1
                continue
            db_holder, db_ver = raw.split("/")

            row = {"round": i, "from": f"{holder}/v{v0}", "idemCode": icode,
                   "flipCode": fcode,
                   "idemSaid": f"{ibody.get('holder')}/v{ibody.get('version')}",
                   "dbAfter": f"{db_holder}/v{db_ver}"}
            if icode != 200:
                row["verdict"] = "idem-rejected"
            elif ibody.get("holder") == db_holder and str(ibody.get("version")) == db_ver:
                row["verdict"] = "consistent"
            else:
                row["verdict"] = "stale"
                stale += 1
            detail.append(row)
            print(f"  第{i}轮 {row['verdict']:12s} idem 说 {row['idemSaid']}，库内 {row['dbAfter']}")

            # 停会话前把控制权摆回 AGENT，避免下一轮起点不确定
            call("POST", f"/sessions/{sid}/control", token=ta, project=pid,
                 body={"holder": "AGENT", "expectedVersion": int(db_ver),
                       "reason": "agent_handover"})
    finally:
        call("POST", f"/sessions/{sid}/stop", token=ta, project=pid)

    decided = len(detail)
    print()
    print(f"=== {decided} 轮可判定：stale {stale} 次，未判定 {undecided} 次 ===")

    out = {
        "verdict": "DONE" if decided else "NO-DATA",
        "note": "stale = 幂等请求的返回体与跑完后库内实际值不一致。这是已知窗口（L13），不是数据完整性缺陷",
        "rounds": decided,
        "stale": stale,
        "undecided": undecided,
        "sessionId": sid,
        "at": datetime.now(timezone.utc).isoformat(),
        "detail": detail,
    }
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                        f"_m2_control_idem_stale-{stamp}.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("结果写入", path)
    sys.exit(0 if decided else 1)


if __name__ == "__main__":
    main()
