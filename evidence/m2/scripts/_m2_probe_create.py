#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""探针：把一次会话创建拆成「POST 返回」和「等到 READY」两段，定位慢在哪。

只做一件事，不带任何业务结论。

用法：
    export M2_EMAIL=... M2_PASSWORD=... M2_PROJECT_ID=...   # 与 _m2_bench.py 同一组变量
    python _m2_probe_create.py                        # 录像开
    python _m2_probe_create.py --recording-off        # 录像关，用来判录像是不是主因

2026-12-22 用它定位到：52 秒全部落在 POST 内部，其中 51.8 秒是
`RecordingService.begin → RecordingRegistry.begin → frames() → store.list()`
那次全目录 stat（见 LocalFileObjectStore.list 的注释）。
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("M2_BASE", "http://localhost:8080/api")
PID = os.environ.get("M2_PROJECT_ID", "")
EMAIL = os.environ.get("M2_EMAIL", "")
PASSWORD = os.environ.get("M2_PASSWORD", "")


def call(method, path, body=None, token=None, timeout=180):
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


def main():
    missing = [k for k, v in (("M2_EMAIL", EMAIL), ("M2_PASSWORD", PASSWORD),
                              ("M2_PROJECT_ID", PID)) if not v]
    if missing:
        sys.exit("缺少环境变量：%s（见文件头用法）" % ", ".join(missing))

    rec_off = "--recording-off" in sys.argv
    st, body = call("POST", "/auth/login", {"email": EMAIL, "password": PASSWORD})
    assert st == 200, (st, body)
    tok = body["token"]

    req = {"viewport": {"width": 1280, "height": 900}, "idleTimeoutSeconds": 300}
    if rec_off:
        req["recording"] = {"enabled": False}

    t0 = time.time()
    st, resp = call("POST", "/sessions", req, tok)
    t_post = (time.time() - t0) * 1000
    print("POST -> %s，%0.fms，status=%s" % (st, t_post, (resp or {}).get("status")))
    sid = resp["sessionId"]
    ready_at = resp.get("readyAt")
    print("  响应里 status=%s readyAt=%s" % (resp.get("status"), ready_at))

    t1 = time.time()
    status = resp.get("status")
    polls = 0
    while time.time() - t1 < 120:
        if status in ("READY", "FAILED", "STOPPED"):
            break
        time.sleep(0.2)
        polls += 1
        st2, cur = call("GET", "/sessions/" + sid, None, tok)
        if st2 == 200:
            status = cur.get("status")
    t_ready = (time.time() - t1) * 1000
    print("  POST 返回到 READY：%.0fms（轮询 %d 次），最终 %s" % (t_ready, polls, status))
    print("  === 合计 %.0fms；其中 POST 内部 %.0fms ===" % (t_post + t_ready, t_post))
    call("POST", "/sessions/%s/stop" % sid, {}, tok)


if __name__ == "__main__":
    main()
