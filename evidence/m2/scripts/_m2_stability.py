#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""M2 连续稳定运行压测：N 个浏览器常驻 + 每台一路观看，跑满指定时长。

对着验收项「连续稳定运行：10 Browser × 2 小时」（进阶 50 × 8 小时）测。

用法：
    python _m2_stability.py                # 默认 10 台 / 5 分钟（冒烟，验证脚本本身）
    python _m2_stability.py 10 7200        # 10 台 / 2 小时（正式）
    python _m2_stability.py 50 28800       # 50 台 / 8 小时（进阶）

结构：主进程只做三件事——建会话、每 30 秒查一次状态、每 30 分钟落一次快照。
观看侧**一路一个子进程**（`_m2_stab_watch.py`），理由见那个文件的说明：
线程版会因为抢 GIL 让 ack 迟到，被服务端按契约降到 5fps，把帧率和延迟指标全污染掉。

判据（报告里按这个写，不要只报"没崩"）：
    - 存活率：结束时仍 READY 的窗口数 / 开工窗口数
    - 掉线次数：观看通道异常关闭或长时间收不到帧的次数
    - 帧率：每台累计帧数 / 时长
    - 延迟漂移：末尾 30 分钟与开头 30 分钟的帧延迟 P50 之差
      （长时间跑内存泄漏不体现为崩溃，而是体现为这个数往上爬）

产出：
    _m2_stability_progress.json   跑的过程中每 30 秒刷新，随时可读当前进度
    _m2_stability_result.json     结束后写全量结论 + 每分钟时间线
"""
import glob
import json
import os
import statistics
import subprocess
import sys
import time

from _m2_bench import call, create_session, login, pct, stop_session

WATCH_DIR = "_m2_stab_stats"
PROGRESS = "_m2_stability_progress.json"
RESULT = "_m2_stability_result.json"


def read_watch_stats(paths):
    """汇总所有子进程的统计文件。读不到（还没落盘）就跳过，不当错误。"""
    agg = {"frames": 0, "errors": 0, "reconnects": 0, "renews": 0, "renew_fail": 0,
           "alive": 0, "stale": 0, "buckets": []}
    for p in paths:
        try:
            with open(p, "r", encoding="utf-8") as f:
                d = json.load(f)
        except Exception:
            continue
        if d.get("done"):
            continue                      # 已收工的并入最终汇总，不参与实时计数
        agg["alive"] += 1
        agg["frames"] += d.get("frames", 0)
        agg["errors"] += d.get("errors", 0)
        agg["reconnects"] += d.get("reconnects", 0)
        agg["renews"] += d.get("renews", 0)
        agg["renew_fail"] += d.get("renew_fail", 0)
        age = d.get("last_frame_age_ms")
        if age is not None and age > 15_000:
            agg["stale"] += 1
        agg["buckets"].extend(d.get("buckets") or [])
    return agg


def drift_from_buckets(buckets):
    """延迟漂移：末 30 分钟的 p50 中位数 − 首 30 分钟的 p50 中位数。

    用"分钟桶的 p50 再取中位数"，而不是把所有样本混在一起算——后者会被某一分钟的
    尖刺带偏，看不出"整体在慢慢变慢"这个趋势。
    """
    if not buckets:
        return None, None, None
    mins = sorted({b["min"] for b in buckets if b.get("p50") is not None})
    if len(mins) < 4:
        return None, None, None
    head_mins, tail_mins = set(mins[:30]), set(mins[-30:])
    head = [b["p50"] for b in buckets if b["min"] in head_mins and b.get("p50") is not None]
    tail = [b["p50"] for b in buckets if b["min"] in tail_mins and b.get("p50") is not None]
    if not head or not tail:
        return None, None, None
    h, t = statistics.median(head), statistics.median(tail)
    return round(h, 1), round(t, 1), round(t - h, 1)


def main():
    browsers = int(sys.argv[1]) if len(sys.argv) > 1 else 10
    duration_s = int(sys.argv[2]) if len(sys.argv) > 2 else 300
    sample_every_s = 30
    milestone_every_s = 1800          # 每 30 分钟落一条里程碑

    tok = login()
    print("开工：%d 台 / %d 秒（%.1f 小时）" % (browsers, duration_s, duration_s / 3600.0), flush=True)

    sids = []
    for i in range(browsers):
        sid, ms, status = create_session(tok, idle=3600)
        print("  [%2d] %s %s %.0fms" % (i + 1, (sid or "-")[:8], status, ms), flush=True)
        if sid and status == "READY":
            sids.append(sid)
        elif sid:
            stop_session(tok, sid)
    if not sids:
        raise SystemExit("一台都没起来，别跑了")

    # 清掉上一次的统计文件，避免把旧数据算进来
    os.makedirs(WATCH_DIR, exist_ok=True)
    for old in glob.glob(os.path.join(WATCH_DIR, "*.json")):
        try:
            os.remove(old)
        except Exception:
            pass

    t_start = time.time()
    # 子进程的时长跟主进程对齐：都跑满 duration_s，谁先到谁收工
    procs, paths = [], []
    for sid in sids:
        sp = os.path.join(WATCH_DIR, sid[:8] + ".json")
        paths.append(sp)
        procs.append(subprocess.Popen(
            [sys.executable, "_m2_stab_watch.py", sid, sp, str(duration_s)],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))

    timeline, milestones = [], []
    last_milestone = 0.0
    last_milestone_frames = 0          # 上一个里程碑时的累计帧数，用来算"这半小时新增多少"
    final = {}
    try:
        while time.time() - t_start < duration_s:
            time.sleep(sample_every_s)
            now = time.time()
            ready = 0
            for sid in sids:
                st, cur = call("GET", "/sessions/" + sid, None, tok)
                if st == 200 and cur.get("status") == "READY":
                    ready += 1
            agg = read_watch_stats(paths)
            elapsed = now - t_start
            with_frames = max(0, agg["alive"] - agg["stale"])
            row = {
                "at": int(elapsed),
                "ready": ready,
                "有画面": with_frames,
                "累计帧": agg["frames"],
                "累计错误": agg["errors"],
            }
            timeline.append(row)

            snap = {
                "started_at": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(t_start)),
                "时长秒": duration_s,
                "浏览器": browsers,
                "已跑秒": int(elapsed),
                "剩余秒": int(duration_s - elapsed),
                "ready": ready,
                "有画面": with_frames,
                "累计帧": agg["frames"],
                "累计错误": agg["errors"],
                "重连次数": agg["reconnects"],
                "续期次数": agg["renews"],
                "续期失败": agg["renew_fail"],
                "平均帧率": round(agg["frames"] / max(1, len(sids)) / max(1, elapsed), 2),
                "里程碑": milestones,
            }
            try:
                with open(PROGRESS, "w", encoding="utf-8") as f:
                    json.dump(snap, f, ensure_ascii=False, indent=2)
            except Exception:
                pass

            print("  +%5ds ready=%d/%d 有画面=%d 累计帧=%d 错误=%d 均帧率=%.1ffps" % (
                elapsed, ready, len(sids), with_frames, agg["frames"],
                agg["errors"], snap["平均帧率"]), flush=True)

            # 每 30 分钟一条里程碑：这段时间里的平均表现，用来判断有没有在变坏
            if elapsed - last_milestone >= milestone_every_s or elapsed >= duration_s - 1:
                window = [r for r in timeline if r["at"] >= last_milestone]
                if window:
                    # 区间帧数必须用"当前累计 − 上个里程碑时的累计"。
                    # 早先是拿 window[0] 的累计去减，而 window[0] 是这一段的第一个采样点、
                    # 它自己已经含了帧，减出来接近 0，里程碑会显示"这半小时一帧没出"。
                    #
                    # 分母也必须用同一个采样点的时刻：里程碑可能在两个采样点之间触发
                    # （比如 59 秒时用 30 秒那一拍的帧数去除 59 秒），除出来正好减半。
                    last_row = window[-1]
                    span_frames = last_row["累计帧"] - last_milestone_frames
                    span = max(1, last_row["at"] - last_milestone)
                    milestones.append({
                        "区间": "%d~%ds" % (int(last_milestone), int(last_row["at"])),
                        "ready": window[-1]["ready"],
                        "有画面": window[-1]["有画面"],
                        "区间帧数": span_frames,
                        "区间平均帧率": round(span_frames / max(1, len(sids)) / span, 2),
                        "累计错误": window[-1]["累计错误"],
                    })
                    print("  ▶ 里程碑 %s  ready=%d 有画面=%d 区间帧率=%.1ffps 错误=%d" % (
                        milestones[-1]["区间"], window[-1]["ready"],
                        window[-1]["有画面"], milestones[-1]["区间平均帧率"],
                        window[-1]["累计错误"]), flush=True)
                last_milestone = elapsed
                last_milestone_frames = last_row["累计帧"] if window else last_milestone_frames
    finally:
        # 主循环结束后子进程也到点了；给它们 90 秒把 final 落盘
        for p in procs:
            try:
                p.wait(timeout=90)
            except Exception:
                p.terminate()

        # 子进程全部收工后再汇总（此时读到的都是 done=True 的完整文件）
        all_buckets, total_frames, total_errors, total_rec = [], 0, 0, 0
        total_renews, total_renew_fail = 0, 0
        for p in paths:
            try:
                with open(p, "r", encoding="utf-8") as f:
                    d = json.load(f)
            except Exception:
                continue
            total_frames += d.get("frames", 0)
            total_errors += d.get("errors", 0)
            total_rec += d.get("reconnects", 0)
            total_renews += d.get("renews", 0)
            total_renew_fail += d.get("renew_fail", 0)
            all_buckets.extend(d.get("buckets") or [])

        span = max(1, time.time() - t_start)
        head_p50, tail_p50, drift = drift_from_buckets(all_buckets)
        ready_end = timeline[-1]["ready"] if timeline else None
        final = {
            "规模": {"浏览器": browsers, "观看连接": len(sids), "时长秒": round(span)},
            "存活": {"开工": len(sids), "结束仍READY": ready_end,
                     "存活率": None if ready_end is None else round(100.0 * ready_end / len(sids), 1)},
            "掉线次数": total_errors,
            "重连次数": total_rec,
            "续期次数": total_renews,
            "续期失败": total_renew_fail,
            "总帧数": total_frames,
            "平均帧率": round(total_frames / max(1, len(sids)) / span, 2),
            "首30分钟P50": head_p50,
            "末30分钟P50": tail_p50,
            "延迟漂移ms": drift,
            "里程碑": milestones,
            "时间线": timeline,
            "环境": "本机 docker compose（server 8080 / worker 8081），viewport 1280x900",
            "说明": "观看侧一路一进程（_m2_stab_watch.py），避免线程版抢 GIL 被降帧污染指标",
            "时间": time.strftime("%Y-%m-%d %H:%M:%S"),
        }
        with open(RESULT, "w", encoding="utf-8") as f:
            json.dump(final, f, ensure_ascii=False, indent=2)

        for sid in sids:
            stop_session(tok, sid)

    print("\n" + json.dumps({k: v for k, v in final.items() if k != "时间线"},
                            ensure_ascii=False, indent=2))
    print("\n写出 %s（含每分钟时间线）" % RESULT)


if __name__ == "__main__":
    main()
