#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""稳定性压测的观看侧子进程：只负责一条 WS 连接，跑满指定时长。

为什么必须单独一个进程（而不是在主进程里开线程）：

    2026-12-19 用 20 个线程在同一个 Python 进程里读帧，每帧 40~60KB，20 路就是 200 帧/秒。
    解帧全抢一把 GIL，ack 迟到，命中服务端 `WsConnection.DEGRADE_AFTER_NANOS`
    （5 秒没 ack 就降到 5fps），测出来每路 4.5fps——那不是服务端撑不住，是客户端自己慢。
    改成一路一进程后，单路立即回到 10.0fps、零降帧。

    这次 2 小时的三个核心指标（帧率、延迟漂移、掉线次数）全靠观看侧干净，
    所以同样是一路一进程。真实场景里每个观众本来也是各自的浏览器、各自的进程。

统计口径：
    每分钟一个桶（{min, n, p50, max, err}）。延迟漂移用「末 30 分钟桶的 p50 中位数」
    减「首 30 分钟桶的 p50 中位数」——2 小时的内存泄漏不会让进程崩，但会让这个数往上爬。
    桶里不存原始样本，只存分位数：2 小时 × 10 路 × 10fps 是 72 万个样本，全存会把 json 撑爆。

用法：
    python _m2_stab_watch.py <sessionId> <统计文件路径> <时长秒>
"""
import json
import os
import sys
import time

from _m2_bench import Viewer, call, login, observation

# 续期间隔。idleTimeoutSeconds 上限 3600，留 6 倍余量。
RENEW_S = int(os.environ.get("M2_RENEW_S", "600"))


def renew(tok, sid):
    """给会话续期空闲计时，返回 (方式, 是否成功)。

    为什么非做这一步不可：契约明确 **ping/pong 不续期空闲计时**（"一条挂着的连接不是
    有人在用的证据"），而 `idleTimeoutSeconds` 上限只有 3600（`SessionService:1087`）。
    所以"纯观看 2 小时"在第 1 小时就会被空闲回收掉——会话变 STOPPED，观看通道全断，
    这一项直接白跑。

    能续期的只有两条路（`touchActivity` 的两个调用点）：
      - `POST /act`：动一下页面就算在用（`SessionService:566`）
      - `POST /snapshots`：存证帧也算操作（`SessionService:632`）

    优先 `/act` + `wait`：不改页面、不写对象存储、不产生新帧。
    失败（409 观察过期 / 控制权不在 AGENT）再退回存证帧，那条路不依赖 observationId。
    """
    obs = observation(tok, sid) or {}
    ctrl = obs.get("control") or {}
    st, _body = call("POST", "/sessions/%s/act" % sid, {
        "action": "wait",
        "ms": 100,
        "observationId": obs.get("observationId"),
        "expectedVersion": ctrl.get("version"),
    }, tok)
    if st == 200:
        return "act", True
    st2, _b2 = call("POST", "/sessions/%s/snapshots" % sid, {}, tok)
    return "snapshot", st2 in (200, 201)


def main():
    sid, out_path, duration_s = sys.argv[1], sys.argv[2], int(sys.argv[3])
    tok = login()
    t_start = time.time()
    deadline = t_start + duration_s

    v = None
    buckets = []                      # 每分钟一条，跑完才全量落盘
    cur_min = 0
    cur = {"n": 0, "lat": [], "err": 0}
    totals = {"frames": 0, "errors": 0, "reconnects": 0, "renews": 0, "renew_fail": 0}
    last_at = 0
    last_dump = 0.0
    last_renew = time.time()          # 从开工就计时，不等第一帧

    def flush_minute(minute):
        if cur["n"] == 0 and cur["err"] == 0:
            return
        lat = sorted(cur["lat"])
        buckets.append({
            "min": minute,
            "n": cur["n"],
            "p50": None if not lat else round(lat[len(lat) // 2], 1),
            "max": None if not lat else round(lat[-1], 1),
            "err": cur["err"],
        })
        cur["n"] = 0
        cur["lat"] = []
        cur["err"] = 0

    def dump(final=False):
        """写统计文件。中途只带最近 5 桶（主进程要的是累计值），结束才全量。"""
        payload = {
            "sid": sid,
            "done": final,
            "elapsed_s": round(time.time() - t_start),
            "frames": totals["frames"],
            "errors": totals["errors"],
            "reconnects": totals["reconnects"],
            "renews": totals["renews"],
            "renew_fail": totals["renew_fail"],
            "last_frame_age_ms": None if not last_at else round(time.time() * 1000 - last_at),
            "buckets": buckets if final else buckets[-5:],
        }
        try:
            with open(out_path, "w", encoding="utf-8") as f:
                json.dump(payload, f, ensure_ascii=False)
        except Exception:
            pass

    try:
        while time.time() < deadline:
            try:
                if v is None:
                    v = Viewer(tok, sid).open()
                    v.wait_frame(deadline_s=15)        # 握手后必到一帧（契约 §5.2）
                    if totals["frames"] > 0:
                        totals["reconnects"] += 1      # 断过又连回来，计一次
                f = v.wait_frame(deadline_s=8)
                if f is None:
                    # 8 秒没帧 = 这条通道已经不给画面了。计入掉线并重连。
                    totals["errors"] += 1
                    cur["err"] += 1
                    v.close()
                    v = None
                    continue
                now, _fid, ts, _jpeg = f
                totals["frames"] += 1
                cur["n"] += 1
                cur["lat"].append(max(0, now - ts))
                last_at = now
            except Exception:
                totals["errors"] += 1
                cur["err"] += 1
                if v:
                    try:
                        v.close()
                    except Exception:
                        pass
                v = None
                time.sleep(1)

            minute = int((time.time() - t_start) // 60)
            if minute != cur_min:
                flush_minute(cur_min)
                cur_min = minute

            # 续期（见 renew() 的说明）：不做这一步，会话到 1 小时就被空闲回收，
            # 之后 1 小时的数据全是"0 台存活"，测试等于只跑了半程。
            if time.time() - last_renew >= RENEW_S and time.time() < deadline - 30:
                try:
                    _how, ok = renew(tok, sid)
                except Exception:
                    ok = False
                totals["renews"] += 1
                if not ok:
                    totals["renew_fail"] += 1
                last_renew = time.time()

            # 5 秒落一次盘。早先是 30 秒，结果主进程在 30 秒整数拍上读到的常常还是上一拍的数，
            # 里程碑算区间帧率时正好差一半（301 帧 ÷ 60s 读成 5fps，实际是 10fps）。
            # 文件只有几百字节，5 秒写一次对磁盘没有压力。
            if time.time() - last_dump >= 5:
                dump()
                last_dump = time.time()
    finally:
        flush_minute(cur_min)
        dump(final=True)
        if v:
            try:
                v.close()
            except Exception:
                pass


if __name__ == "__main__":
    main()
