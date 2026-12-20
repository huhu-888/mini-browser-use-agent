#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""20 路同时观看：**一路一进程**，排除 GIL 干扰。

为什么要单独写这个脚本，而不是继续用 _m2_bench.py 里的线程版：

    线程版把 20 条 WS 塞进一个 Python 进程。每帧 40~60KB、20 路 10fps 就是 200 帧/秒，
    单进程里解 200 个 WS 帧的 JSON/struct 全要抢同一把 GIL。实测每路只收到 41~45 帧
    （约 4.5fps），而服务端 `WsConnection.maybeDegrade()` 的规则是"5 秒没 ack 就降到 5fps"。
    4.5fps 这个数正好卡在降帧档上——也就是说，**很可能是我的客户端自己慢到被服务端降帧了**，
    不是服务端撑不住 20 路。

    真实场景里 20 个观众是 20 个浏览器、20 个进程，本来就不共享 GIL。所以这里一路一进程，
    每个进程只负责一条连接，能确认的才是服务端的真实并发分发能力。

两种跑法：

    python _m2_watch_proc.py run [台数] [每台路数]     # 编排：建会话 + 拉起 20 个子进程
    python _m2_watch_proc.py one <sessionId> <起跑时间戳> <窗口秒>   # 子进程：只跑一条连接

子进程通过 `<起跑时间戳>` 对齐——所有进程都在同一时刻开始计帧，才是"同时在线"。
"""

import json
import statistics
import subprocess
import sys
import time

import _m2_bench as B


class DiagViewer(B.Viewer):
    """在 Viewer 上加一件事：把服务端推的文本帧全部记下来。

    基类 `_on_text` 只处理 ping/pong，其余全吞。但契约 §4 第 4 条降帧时服务端会推一条
    `status`——那条被吞掉，就看不出"是我慢还是它慢"了。
    """

    def __init__(self, tok, sid):
        super().__init__(tok, sid)
        self.texts = []
        self.ack_stamps = []

    def _on_text(self, raw):
        super()._on_text(raw)
        try:
            msg = json.loads(raw)
        except Exception:
            self.texts.append({"raw": raw[:120]})
            return
        if msg.get("type") == "ping":
            return
        # hello / status / control 都留着，只要不是心跳
        self.texts.append(msg)

    def _ack(self, frame_id):
        self.ack_stamps.append(time.time())
        super()._ack(frame_id)

    def wait_frame_diag(self, deadline_s=15.0):
        """等下一帧，返回 (recv_epoch, frameId, ts) 或 None。跟基类一样逐帧回 ack。"""
        import struct
        end = time.time() + deadline_s
        while time.time() < end:
            try:
                data = self.ws.recv()
            except B.websocket.WebSocketTimeoutException:
                continue
            except Exception:
                return None
            if isinstance(data, str):
                self._on_text(data)
                continue
            if len(data) < B.FRAME_HEADER:
                continue
            fid = struct.unpack(">I", data[1:5])[0]
            ts = struct.unpack(">q", data[5:13])[0]
            now = time.time()
            self._ack(fid)
            return now, fid, ts
        return None


def one(sid, start_at, window_s):
    """子进程：**到点才开连接**，跑满 window_s 秒后输出 JSON。

    为什么必须"先等到点、再开连接"，而不是"先开连接、再等到点"：

        第一版是后者的写法——连接开好之后 `time.sleep()` 十几秒对齐。那十几秒里既不读帧
        也不回 ack，正好命中服务端 `WsConnection.DEGRADE_AFTER_NANOS`（5 秒没 ack 就降帧），
        于是单路冒烟就测出 5.6fps，还收到一条 `{"status":"READY","fps":5}`。
        那条 status 只在**降帧那一刻发一次**（`takeDegradeNotice`），收到它就等于承认
        "我这路是被我自己憋降的"。所以对齐要在建连之前做。
    """
    tok = B.login()
    t_open = None
    out = {"sid": sid, "ok": False, "err": None}
    v = DiagViewer(tok, sid)
    try:
        wait = start_at - time.time()
        if wait > 0:
            time.sleep(wait)

        t_open = time.time()
        v.open()
        first = v.wait_frame_diag(deadline_s=20)
        if first is None:
            out["err"] = "20s 内没出首帧"
            return out
        out["first_ms"] = round((first[0] - t_open) * 1000, 1)
        out["first_frame_ts_lag_ms"] = round((first[0] - first[2] / 1000.0) * 1000, 1)

        # 首帧不计入窗口：它是服务端"连上立刻补一帧"（契约 §5.2），不代表节拍。
        stamps = []
        lags = []
        end = time.time() + window_s
        while time.time() < end:
            f = v.wait_frame_diag(deadline_s=3)
            if f is not None:
                stamps.append(f[0])
                # 收到时刻 - 服务端产出时刻。同机同钟，这个差就是"帧在客户端这边等了多久"。
                # 如果它涨到几百毫秒，说明是我这个进程读不赢（CPU 被别人抢），
                # 那 ack 自然也晚，服务端就按"这条连接塞不进新帧"跳帧——每路帧率减半是我自己造成的。
                # 如果它一直是几毫秒，那瓶颈在服务端产帧/编码那侧。
                lags.append(round((f[0] - f[2] / 1000.0) * 1000, 1))

        gaps = [round((stamps[i + 1] - stamps[i]) * 1000, 1) for i in range(len(stamps) - 1)]
        out.update({
            "ok": True,
            "frames": len(stamps),
            "window_s": round(time.time() - (end - window_s), 1),
            "fps": round(len(stamps) / float(window_s), 2),
            "lag_p50": None if not lags else round(statistics.median(lags), 1),
            "lag_p95": None if not lags else round(B.pct(lags, 0.95), 1),
            "lag_max": None if not lags else max(lags),
            "gap_p50": None if not gaps else round(statistics.median(gaps), 1),
            "gap_max": None if not gaps else max(gaps),
            "status_msgs": [t for t in v.texts if t.get("type") == "status"],
            "text_types": sorted({str(t.get("type")) for t in v.texts}),
        })
    except Exception as e:  # noqa: BLE001
        out["err"] = "%s: %s" % (type(e).__name__, e)
    finally:
        v.close()
    return out


def run(browsers=10, watchers_per=2, window_s=15.0):
    tok = B.login()
    leftover = B.wait_all_idle(tok)
    if leftover:
        print("    还有 %d 个会话没退干净" % leftover, flush=True)

    created = []
    for i in range(browsers):
        sid, ms, status = B.create_session(tok)
        created.append((sid, ms, status))
        print("    第 %d/%d 台 %s（%.0fms）" % (i + 1, browsers, status, ms), flush=True)
        time.sleep(0.2)
    ok = [c for c in created if c[2] == "READY" and c[0]]
    if not ok:
        print("一台都没起来，先看容量配置")
        return

    seats = [(sid, k) for sid, _, _ in ok for k in range(watchers_per)]
    # 留 20 秒余量：10 个子进程各自要登录 + 换票 + 等首帧，首帧 P95 约 400ms，
    # 但进程冷启动、Python 导入要几秒。起跑定太近会让先就绪的进程白等或错过对齐。
    start_at = time.time() + 20.0
    print("\n    拉起 %d 个子进程，%s 同时开始计帧 %.0fs\n"
          % (len(seats), time.strftime("%H:%M:%S", time.localtime(start_at)), window_s), flush=True)

    procs = []
    for sid, k in seats:
        p = subprocess.Popen(
            [sys.executable, "_m2_watch_proc.py", "one", sid, "%.3f" % start_at, "%.1f" % window_s],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        procs.append((sid, k, p))

    results = []
    for sid, k, p in procs:
        out, err = p.communicate(timeout=window_s + 180)
        try:
            r = json.loads(out.strip().splitlines()[-1])
        except Exception:
            r = {"sid": sid, "ok": False, "err": "子进程没输出 JSON：%s" % (err or out)[:200]}
        r["seat"] = "%s#%d" % (sid[:8], k)
        results.append(r)

    good = [r for r in results if r.get("ok")]
    frames = [r["frames"] for r in good]
    fps = [r["fps"] for r in good]
    first = [r["first_ms"] for r in good]
    degraded = [(r["seat"], r["status_msgs"]) for r in good if r.get("status_msgs")]
    errs = [r for r in results if not r.get("ok")]

    print("=" * 64)
    print("每路一进程，%d 路同时在线 %.0fs（窗口内应约 %.0f 帧 = 10fps）"
          % (len(seats), window_s, window_s * 10))
    print("=" * 64)
    print("  连上并持续出帧：%d/%d" % (len(good), len(seats)))
    if frames:
        print("  每路帧数      ：min %d / 中位 %d / max %d" % (min(frames), statistics.median(frames), max(frames)))
        print("  每路实际帧率  ：min %.1f / 中位 %.1f / max %.1f fps"
              % (min(fps), statistics.median(fps), max(fps)))
        print("  首帧耗时      ：P50 %.1fms / P95 %.1fms / max %.1fms"
              % (B.pct(first, 0.5), B.pct(first, 0.95), max(first)))
        gaps = [r["gap_max"] for r in good if r.get("gap_max") is not None]
        if gaps:
            print("  最大帧间隔    ：中位 %.1fms / 最差 %.1fms" % (statistics.median(gaps), max(gaps)))
        lags = [r["lag_p50"] for r in good if r.get("lag_p50") is not None]
        if lags:
            worst = max((r["lag_max"] or 0) for r in good)
            print("  帧积压(收-产)：P50 中位 %.1fms / 单路最差峰值 %.1fms" % (statistics.median(lags), worst))
            print("                  （几毫秒 = 客户端读得动，瓶颈在服务端；几百毫秒 = 客户端自己抢不到 CPU）")
    print("  收到降帧提示  ：%d 路" % len(degraded))
    for seat, msgs in degraded[:5]:
        print("      %s → %s" % (seat, json.dumps(msgs, ensure_ascii=False)[:160]))
    if errs:
        print("  失败 %d 路：" % len(errs))
        for r in errs[:6]:
            print("      %s → %s" % (r["seat"], r["err"]))

    with open("_m2_watch_proc_result.json", "w", encoding="utf-8") as f:
        json.dump({"window_s": window_s, "results": results}, f, ensure_ascii=False, indent=2)
    print("\n写出 _m2_watch_proc_result.json")

    for sid, _, _ in created:
        if sid:
            B.stop_session(tok, sid)


if __name__ == "__main__":
    a = sys.argv[1:]
    if not a:
        print(__doc__)
    elif a[0] == "one":
        print(json.dumps(one(a[1], float(a[2]), float(a[3])), ensure_ascii=False))
    elif a[0] == "run":
        n = int(a[1]) if len(a) > 1 else 10
        w = int(a[2]) if len(a) > 2 else 2
        run(n, w)
    else:
        print(__doc__)
