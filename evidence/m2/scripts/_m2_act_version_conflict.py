#!/usr/bin/env python3
"""L3：POST /sessions/{id}/act 的三道路闸，是不是都在「碰页面之前」就拦住。

要回答的问题
------------
M3 在途的 act 撞上「控制权被抢走」时，服务端是明确拒绝，还是点了一半再报错？
`SessionService.act` 里三道检查的顺序是：

    490 行  holder != AGENT        -> 409 session-state-conflict
    498 行  expectedVersion 不符   -> 409 session-version-conflict
    508 行  observationId 不是最新 -> 409 observation-stale
    537 行  worker.act(...)        <- 到这一行才真的动页面

**三道路闸全在 worker.act 之前**，所以任何 409 都必须满足两个「没动过」：
`current_url` 没变、`control.version` 没变。这两个就是本脚本的硬断言。

为什么不用「返回码对」当唯一判据
------------------------------
返回码对、但动作已经发到页面上，是这类测试最典型的假阳性：日志写着 409，
浏览器上那一下已经点下去了。act 成功时服务端会写 `current_url`
（`repo.updateCurrentUrl`，只在执行之后），所以拿它当基线是有效的——
不是摆设，真执行了就会变。

五个用例
--------
A  holder=HUMAN + 当前版本 + 最新帧   -> 409 session-state-conflict
B  holder=HUMAN + 旧版本              -> 409 session-state-conflict
   B 是**顺序证明**：如果先查版本，这里会返 version-conflict。返 state-conflict
   说明 holder 检查确实在前面，旧版本的在途请求不会走到版本比对。
C  holder=AGENT + 旧版本（往返后）     -> 409 session-version-conflict
   注意 /control 同 holder 重复请求是 no-op、不递增版本，所以「holder 还是 AGENT
   但版本是旧的」只能靠 HUMAN -> AGENT 往返造出来，这也正是真实场景：
   M3 拿了版本 v 去 act，中途用户在页面上接管又还回来，版本已经 +2 了。
D  holder=AGENT + 当前版本 + 最新帧    -> 200 且 ok=true（对照组）
   没有 D，A~C 全部 409 也可能只是「这个会话根本动不了」。
E  holder=AGENT + 当前版本 + 用过的帧  -> 409 observation-stale
   D 成功后那一帧立即作废（契约原文），再拿同一个 id 必须被拒。

跑法
----
    export M2_BASE=http://localhost:8080/api
    export M2_EMAIL=... M2_PASSWORD=... M2_PROJECT_ID=...
    python evidence/m2/scripts/_m2_act_version_conflict.py

退出码：0 全部通过 / 1 有断言失败 / 2 环境不通没跑起来（不算通过）
"""

from __future__ import annotations

import json
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

BASE = os.environ.get("M2_BASE", "http://localhost:8080/api").rstrip("/")
PID = os.environ.get("M2_PROJECT_ID", "")
EMAIL = os.environ.get("M2_EMAIL", "")
PASSWORD = os.environ.get("M2_PASSWORD", "")

# 基线页与「想去的页」必须不同：一样的话，即使动作偷偷执行了，current_url 也不变，
# 断言就永远为真——这正是要避免的那种「测了等于没测」。
URL_BASE = "https://example.com/"
URL_PROBE = "https://example.org/"

READY_DEADLINE_S = 90


class Result:
    def __init__(self) -> None:
        self.cases: list[dict] = []

    def add(self, name: str, passed: bool, detail: str, **extra) -> None:
        row = {"case": name, "passed": passed, "detail": detail}
        row.update(extra)
        self.cases.append(row)
        print(("  PASS  " if passed else "  FAIL  ") + name + " — " + detail)

    @property
    def failed(self) -> list[dict]:
        return [c for c in self.cases if not c["passed"]]


def bail(msg: str, code: int = 2) -> "NoReturn":  # noqa: F821
    """退出码要能区分「没测到」和「测出来有问题」，两者都不能当通过。

    2 = 环境不通（缺变量、连不上、READY 超时）——**没测到不等于通过**，别让 CI 当绿的
    1 = 前提被破坏（基线导航就失败）或断言失败
    """
    print(("[UNRUN] " if code == 2 else "[BROKEN] ") + msg)
    sys.exit(code)


def call(method: str, path: str, body=None, token: str | None = None, timeout: int = 180):
    """返回 (status, parsed_body)。不抛 4xx —— 409 就是要断言的东西，不能被当异常吞掉。"""
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if PID:
        req.add_header("X-Project-Id", PID)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8") or "{}"
            try:
                return resp.status, json.loads(raw)
            except json.JSONDecodeError:
                return resp.status, {"_raw": raw}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8") or "{}"
        try:
            return e.code, json.loads(raw)
        except json.JSONDecodeError:
            return e.code, {"_raw": raw}
    except urllib.error.URLError as e:
        bail("连不上 %s：%s（服务没起就别跑，不算通过）" % (BASE, e.reason))


def err_code(body: dict) -> str:
    return str(body.get("code") or body.get("type") or "")


def main() -> int:
    for name, val in (("M2_PROJECT_ID", PID), ("M2_EMAIL", EMAIL), ("M2_PASSWORD", PASSWORD)):
        if not val:
            bail("缺少环境变量：%s" % name)

    out = Result()
    print("M2_BASE = %s" % BASE)

    # ---- 登录 -------------------------------------------------------------
    st, body = call("POST", "/auth/login", {"email": EMAIL, "password": PASSWORD})
    if st != 200 or not body.get("token"):
        bail("登录失败：HTTP %s %s" % (st, body))
    token = body["token"]
    print("登录成功")

    # ---- 建会话并等 READY ------------------------------------------------
    st, body = call("POST", "/sessions", {
        "viewport": {"width": 1280, "height": 900},
        "idleTimeoutSeconds": 600,
        "recording": {"enabled": False},
    }, token)
    if st not in (200, 201):
        bail("建会话失败：HTTP %s %s" % (st, body))
    sid = body.get("sessionId") or (body.get("session") or {}).get("sessionId")
    if not sid:
        bail("建会话返回里没有 sessionId：%s" % body)
    print("会话 %s，等 READY ..." % sid)

    deadline = time.time() + READY_DEADLINE_S
    session = {}
    while time.time() < deadline:
        st, session = call("GET", "/sessions/" + sid, None, token)
        if st == 200 and session.get("status") == "READY":
            break
        time.sleep(1.0)
    else:
        bail("会话 %s 在 %ds 内没到 READY（最后 status=%s），测试前提不成立"
             % (sid, READY_DEADLINE_S, session.get("status")))
    print("READY，holder=%s version=%s"
          % ((session.get("control") or {}).get("holder"), (session.get("control") or {}).get("version")))

    def observe() -> str:
        st, b = call("GET", "/sessions/%s/observation" % sid, None, token)
        if st != 200 or not b.get("observationId"):
            bail("取 observation 失败：HTTP %s %s" % (st, b))
        return b["observationId"]

    def state() -> tuple[str, str, int]:
        st, b = call("GET", "/sessions/" + sid, None, token)
        if st != 200:
            bail("读会话失败：HTTP %s %s" % (st, b))
        c = b.get("control") or {}
        return b.get("currentUrl") or "", c.get("holder") or "", int(c.get("version") or 0)

    def transfer(holder: str, expected: int, reason: str) -> int:
        st, b = call("POST", "/sessions/%s/control" % sid,
                     {"holder": holder, "expectedVersion": expected, "reason": reason}, token)
        if st != 200:
            bail("转控制权到 %s(expected=%d) 失败：HTTP %s %s" % (holder, expected, st, b))
        return int((b.get("version") if isinstance(b, dict) else 0) or 0)

    def act(action_payload: dict, expected_version: int, obs: str):
        payload = {"action": "navigate", "url": URL_PROBE,
                   "expectedVersion": expected_version, "observationId": obs}
        payload.update(action_payload)
        return call("POST", "/sessions/%s/act" % sid, payload, token)

    # ---- 建立基线：先成功导航一次，把 current_url 钉在 URL_BASE -------------
    obs0 = observe()
    _url0, _holder0, v0 = state()
    st, b = act({"url": URL_BASE}, v0, obs0)
    if st != 200 or not b.get("ok"):
        bail("基线导航失败：HTTP %s %s（基线建不起来，后面的「没变」就没有意义）" % (st, b), code=1)
    base_url, holder, ver = state()
    print("基线 current_url = %s，holder=%s version=%d" % (base_url, holder, ver))
    if "example.com" not in base_url:
        bail("基线 current_url 里没有 example.com（实际 %r），说明 current_url 不随 act 更新，"
             "本脚本的「没动过」断言失效，需要换判据" % base_url, code=1)

    # 基线必须和探测目标不同，否则「没变」= 永远为真
    assert URL_BASE.rstrip("/") != URL_PROBE.rstrip("/")

    # ---- A: holder=HUMAN + 当前版本 + 最新帧 ------------------------------
    _u, h, v = state()
    v_after_human = transfer("HUMAN", v, "user_takeover")
    obsA = observe()
    url_before, _, ver_before = state()
    st, b = act({}, v_after_human, obsA)
    url_after, _, ver_after = state()
    out.add("A holder=HUMAN 当前版本",
            st == 409 and err_code(b).endswith("session-state-conflict")
            and url_after == url_before and ver_after == ver_before,
            "HTTP %s code=%s；current_url %s；version %d->%d"
            % (st, err_code(b), "未变" if url_after == url_before else "变了(%s)" % url_after,
               ver_before, ver_after),
            http=st, code=err_code(b), detail_text=b.get("detail"))

    # ---- B: holder=HUMAN + 旧版本（顺序证明） -----------------------------
    obsB = observe()
    url_before, _, ver_before = state()
    st, b = act({}, ver, obsB)  # ver 是 HUMAN 接管之前那个值，必然过期
    url_after, _, ver_after = state()
    out.add("B holder=HUMAN 旧版本 -> 仍是 state-conflict",
            st == 409 and err_code(b).endswith("session-state-conflict")
            and url_after == url_before and ver_after == ver_before,
            "HTTP %s code=%s（若为 session-version-conflict 则 holder 检查并不在版本之前）；"
            "current_url %s；version %d->%d"
            % (st, err_code(b), "未变" if url_after == url_before else "变了(%s)" % url_after,
               ver_before, ver_after),
            http=st, code=err_code(b), detail_text=b.get("detail"))

    # ---- C: holder 还给 AGENT，但 act 带着往返前的旧版本 ------------------
    _u, _h, v_now = state()
    v_after_agent = transfer("AGENT", v_now, "agent_handover")
    obsC = observe()
    url_before, _, ver_before = state()
    st, b = act({}, ver, obsC)  # 旧版本：往返前的那个
    url_after, _, ver_after = state()
    out.add("C holder=AGENT 旧版本 -> version-conflict",
            st == 409 and err_code(b).endswith("session-version-conflict")
            and url_after == url_before and ver_after == ver_before,
            "HTTP %s code=%s；current_url %s；version %d->%d（往返后应为 %d）"
            % (st, err_code(b), "未变" if url_after == url_before else "变了(%s)" % url_after,
               ver_before, ver_after, v_after_agent),
            http=st, code=err_code(b), detail_text=b.get("detail"))

    # ---- D: 对照组，正常路径必须真的能成 ---------------------------------
    _u, _h, v_now = state()
    obsD = observe()
    st, b = act({}, v_now, obsD)
    url_after, _, ver_after = state()
    out.add("D holder=AGENT 当前版本 -> 200 ok=true",
            st == 200 and bool(b.get("ok")) and "example.org" in (url_after or ""),
            "HTTP %s ok=%s；current_url 变为 %s"
            % (st, b.get("ok"), url_after),
            http=st, code=err_code(b),
            act_error=(b.get("error") or {}).get("code") if isinstance(b.get("error"), dict) else None)

    # ---- E: 同一帧再用一次 -> observation-stale --------------------------
    url_before, _, ver_before = state()
    st, b = act({}, v_now, obsD)  # obsD 已被 D 作废
    url_after, _, ver_after = state()
    out.add("E 复用已作废的 observationId -> observation-stale",
            st == 409 and err_code(b).endswith("observation-stale")
            and url_after == url_before and ver_after == ver_before,
            "HTTP %s code=%s；current_url %s；version %d->%d"
            % (st, err_code(b), "未变" if url_after == url_before else "变了(%s)" % url_after,
               ver_before, ver_after),
            http=st, code=err_code(b), detail_text=b.get("detail"))

    # ---- 收尾：停会话，别把浏览器挂着 ------------------------------------
    try:
        call("POST", "/sessions/%s/stop" % sid, None, token, timeout=60)
    except SystemExit:
        pass

    # ---- 汇总 -------------------------------------------------------------
    ts = datetime.now().strftime("%Y%m%d-%H%M%S")
    record = {
        "generatedAt": datetime.now(timezone.utc).astimezone().isoformat(),
        "base": BASE, "sessionId": sid,
        "baselineUrl": base_url,
        "cases": out.cases,
        "passed": len(out.cases) - len(out.failed),
        "total": len(out.cases),
    }
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                        "_m2_act_version_conflict-%s.json" % ts)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(record, f, ensure_ascii=False, indent=2)

    print("\n%d/%d 通过，明细写入 %s" % (record["passed"], record["total"], path))
    return 0 if not out.failed else 1


if __name__ == "__main__":
    sys.exit(main())
