#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""M2 会话创建 P95 单变量对照：只测「创建」这一步，不测观看、不测稳定运行。

为什么不用 `_m2_bench.py load`：
    那个脚本一轮里顺带把 20 路观看也起了，跑一轮十几分钟，而且观看侧自己吃 CPU，
    会把创建耗时污染掉。做单变量对照（录像开/关、让路开/关）必须把观看摘干净。

用法：
    python _m2_create_p95.py <标签> <台数> [--recording-off] [--single]

    python _m2_create_p95.py a1 10                 # 顺序建 10 台，录像开（旧行为）
    python _m2_create_p95.py a3 10 --recording-off # 顺序建 10 台，录像关（判录像是不是主因）
    python _m2_create_p95.py w1 5 --single         # 空机一次建一台、建完就停

为什么「顺序建」而不是并发建：
    和 `_m2_bench.py test_load` 同口径。`checkCapacity()` 是「先 count 再 insert」，
    并发建会一起通过检查，测出来的不是配置容量。要和 12-20 那份 26831ms 比，
    必须沿用同一个建法。

产出：_m2_p95_<标签>.json
"""
import json
import sys
import time

from _m2_bench import call, login, pct, stop_session, wait_all_idle


def create_one(tok, recording_off, idle=1800):
    """返回 (sessionId, ms, status)。和 _m2_bench.create_session 同口径，多了录像开关。"""
    body = {"viewport": {"width": 1280, "height": 900}, "idleTimeoutSeconds": idle}
    if recording_off:
        body["recording"] = {"enabled": False}
    t0 = time.time()
    st, resp = call("POST", "/sessions", body, tok)
    if st != 201:
        return None, (time.time() - t0) * 1000, "HTTP%s" % st
    sid = resp["sessionId"]
    status = resp.get("status")
    deadline = time.time() + 120
    while time.time() < deadline:
        if status in ("READY", "FAILED", "STOPPED"):
            break
        time.sleep(0.2)
        st2, cur = call("GET", "/sessions/" + sid, None, tok)
        if st2 == 200:
            status = cur.get("status")
    return sid, (time.time() - t0) * 1000, status


def main():
    label = sys.argv[1] if len(sys.argv) > 1 else "run"
    n = int(sys.argv[2]) if len(sys.argv) > 2 else 10
    recording_off = "--recording-off" in sys.argv
    single = "--single" in sys.argv

    tok = login()
    busy = wait_all_idle(tok)
    if busy:
        print("警告：还有 %d 个会话没退干净，容量可能不够" % busy, flush=True)

    print("== %s：%s建 %d 台，录像 %s ==" % (
        label, "一次一台、建完即停，" if single else "顺序", n,
        "关" if recording_off else "开"), flush=True)

    rows = []
    t0 = time.time()
    for i in range(n):
        sid, ms, status = create_one(tok, recording_off)
        rows.append({"i": i + 1, "sessionId": sid, "ms": round(ms, 1), "status": status})
        print("  [%2d] %s %s %.0fms" % (i + 1, (sid or "-")[:8], status, ms), flush=True)
        if single and sid:
            stop_session(tok, sid)
    wall = (time.time() - t0) * 1000

    ok = [r["ms"] for r in rows if r["status"] == "READY"]
    tail = [r["ms"] for r in rows[1:] if r["status"] == "READY"]   # 剔除第 1 台
    out = {
        "标签": label,
        "台数": n,
        "录像": "关" if recording_off else "开",
        "建法": "一次一台建完即停" if single else "顺序建满并持有",
        "墙钟ms": round(wall, 1),
        "成功": "%d/%d" % (len(ok), n),
        "全部样本ms": ok,
        "全部_P50": round(pct(ok, 0.50), 1) if ok else None,
        "全部_P95": round(pct(ok, 0.95), 1) if ok else None,
        "全部_最小": min(ok) if ok else None,
        "全部_最大": max(ok) if ok else None,
        "首台ms": rows[0]["ms"] if rows else None,
        "第2台起_P50": round(pct(tail, 0.50), 1) if tail else None,
        "第2台起_P95": round(pct(tail, 0.95), 1) if tail else None,
        "明细": rows,
    }
    path = "_m2_p95_%s.json" % label
    with open(path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("\n%s -> %s" % (label, path))
    print("  全部 P50 %s / P95 %s ；首台 %s ；第2台起 P50 %s" % (
        out["全部_P50"], out["全部_P95"], out["首台ms"], out["第2台起_P50"]), flush=True)

    if not single:
        print("收回 %d 台（异步，最长等 240s）..." % n, flush=True)
        left = wait_all_idle(tok)
        print("  收回完成，残留 %d 个" % left, flush=True)


if __name__ == "__main__":
    main()
