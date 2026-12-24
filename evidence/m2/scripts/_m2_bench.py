#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""M2 技术指标实测：创建时间 / 画面延迟 / 接管切换 / 断线恢复 / 键鼠反馈 + 并发。

对着《验收指标与交付清单》§4 的条目测：
    浏览器创建时间 P95          基础 ≤20s   进阶 ≤15s
    实时画面延迟 P95            基础 ≤1.2s   进阶 ≤800ms
    键鼠输入至画面反馈 P95      基础 ≤3s     进阶 ≤1s
    人工接管切换 P95            基础 ≤2s     进阶 ≤1s
    断线后恢复原 Session         基础 ≤10s    进阶 ≤5s
    同时活跃云浏览器 10 / 同时实时观看连接 20

**不测**的（原因写在报告里，别把没测的说成测了）：
- 录像与事件时间轴误差：M4 的录像链路不在本次范围，仓库里还没有可对时的录像产物。
- Profile 复用成功率：要求"测试站点"，需要一份能判登录态的测试站，本地没有。
- 控制权冲突 0 次 / 敏感信息明文泄漏 0 次：分别是并发下的计数与日志审计，单独做。

用法：
    python _m2_bench.py latency takeover reconnect input      # 单会话四项
    python _m2_bench.py create20                             # 顺序建 20 个，测创建时间
    python _m2_bench.py load                                 # 10 并发建 + 20 路观看
    python _m2_bench.py all                                  # 以上全跑
"""
import json
import os
import statistics
import struct
import sys
import threading
import time
import urllib.error
import urllib.request

import websocket

# 连接参数从环境变量读，不把账号口令写进仓库（验收项「敏感信息明文泄漏 0 次」）。
# 复跑前先设：M2_EMAIL / M2_PASSWORD / M2_PROJECT_ID，可选 M2_BASE。
BASE = os.environ.get("M2_BASE", "http://localhost:8080/api")
PID = os.environ.get("M2_PROJECT_ID", "")
EMAIL = os.environ.get("M2_EMAIL", "")
PASSWORD = os.environ.get("M2_PASSWORD", "")

FRAME_HEADER = 13


# ---------------------------------------------------------------- HTTP

def call(method, path, body=None, token=None, timeout=120):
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


def login():
    if not EMAIL or not PASSWORD:
        raise SystemExit(
            "缺少登录参数：请先设置环境变量 M2_EMAIL / M2_PASSWORD（可选 M2_PROJECT_ID、M2_BASE）。\n"
            "示例（bash）：export M2_EMAIL='you@test.local' M2_PASSWORD='***' M2_PROJECT_ID='<projects.id>'"
        )
    st, body = call("POST", "/auth/login", {"email": EMAIL, "password": PASSWORD})
    if st != 200:
        raise SystemExit("登录失败 %s %s" % (st, body))
    return body["token"]


# ---------------------------------------------------------------- 会话

def create_session(tok, idle=1800):
    """返回 (sessionId, ms, status)。POST 立刻返回 CREATING，READY 要轮询等。"""
    t0 = time.time()
    st, body = call("POST", "/sessions", {"viewport": {"width": 1280, "height": 900},
                                          "idleTimeoutSeconds": idle}, tok)
    if st != 201:
        return None, (time.time() - t0) * 1000, "HTTP%s" % st
    sid = body["sessionId"]
    deadline = time.time() + 90
    status = body.get("status")
    while time.time() < deadline:
        if status in ("READY", "FAILED", "STOPPED"):
            break
        time.sleep(0.2)
        st2, cur = call("GET", "/sessions/" + sid, None, tok)
        if st2 == 200:
            status = cur.get("status")
    return sid, (time.time() - t0) * 1000, status


def stop_session(tok, sid):
    try:
        call("POST", "/sessions/%s/stop" % sid, {}, tok, timeout=30)
    except Exception:
        pass


def observation(tok, sid):
    st, obs = call("GET", "/sessions/%s/observation" % sid, None, tok)
    return obs if st == 200 else None


def ensure_holder(tok, sid, holder, tries=3):
    """把控制权切到 holder。返回是否确认成功。

    必须**回读确认**，不能只信 POST 的返回：observation 可能给的是上一拍的快照，
    照着它做 CAS 会正好撞上 409，然后下一步 /act 又因为"控制权不在 AGENT"失败，
    排查时会以为是 /act 的问题。
    """
    for _ in range(tries):
        obs = observation(tok, sid) or {}
        ctrl = obs.get("control") or {}
        if ctrl.get("holder") == holder:
            return True
        st, body = call("POST", "/sessions/%s/control" % sid,
                        {"holder": holder, "expectedVersion": ctrl.get("version"),
                         "reason": "user_takeover" if holder == "HUMAN" else "user_release"},
                        tok)
        if st not in (200, 409):
            print("    control %s -> %s %s" % (holder, st, str(body)[:120]))
        time.sleep(0.25)
        if ((observation(tok, sid) or {}).get("control") or {}).get("holder") == holder:
            return True
    return False


# ---------------------------------------------------------------- 帧流

class Viewer:
    """一条观看通道。所有时间都是本地毫秒，和服务端同机，不校时钟偏移。"""

    def __init__(self, tok, sid):
        self.tok = tok
        self.sid = sid
        self.ws = None

    def open(self):
        st, t = call("POST", "/sessions/%s/ws-ticket" % self.sid, None, self.tok)
        if st not in (200, 201) or not t:
            raise RuntimeError("换票失败 %s %s" % (st, t))
        base = t["wsUrl"]
        sep = "&" if "?" in base else "?"
        self.ws = websocket.create_connection(base + sep + "ticket=" + t["ticket"],
                                              timeout=15)
        self.ws.settimeout(15)
        return self

    def close(self):
        if self.ws:
            try:
                self.ws.close()
            except Exception:
                pass
            self.ws = None

    def wait_frame(self, baseline=None, deadline_s=15.0, changed_only=False, after_ts=None):
        """等下一帧。changed_only=True 时只认和 baseline 有明显差异的帧（用于键鼠反馈）。

        返回 (recv_ms, frameId, ts, jpeg) 或 None。文本帧（hello/ping/control）在这里被吞掉，
        需要它们的用 wait_text。

        `after_ts` 是**必须**的判据，不能只看"和基线不同"：接收队列里可能已经压着几帧
        点击之前就产出的画面，它们的字节和基线一样、时间戳却早于点击时刻。第一版就是这么
        测出「键鼠反馈 P50 = 0ms」的——把积压帧当成了反馈帧。用帧头里的 ts 卡住
        「这帧必须产生于输入之后」，才是真的端到端。

        **每收到一帧都要回 ack**（契约 §4）：服务端按"渲染完才 ack"做背压，不收 ack 就不
        继续发。第一版脚本忘了回，结果只收到 56 帧就没画面了——那不是 bug，是背压在正常工作。
        """
        end = time.time() + deadline_s
        while time.time() < end:
            try:
                data = self.ws.recv()
            except websocket.WebSocketTimeoutException:
                continue
            except Exception:
                return None
            if isinstance(data, str):
                self._on_text(data)
                continue
            if len(data) < FRAME_HEADER:
                continue
            now = int(time.time() * 1000)
            ftype = data[0]
            fid = struct.unpack(">I", data[1:5])[0]
            ts = struct.unpack(">q", data[5:13])[0]
            jpeg = data[FRAME_HEADER:]
            self._ack(fid)
            if after_ts is not None and ts < after_ts:
                continue
            if changed_only and baseline is not None:
                if diff_ratio(baseline, jpeg) < 0.02:
                    continue
            return now, fid, ts, jpeg
        return None

    def _ack(self, frame_id):
        try:
            self.ws.send(json.dumps({"type": "ack", "frameId": frame_id}))
        except Exception:
            pass

    def _on_text(self, raw):
        """ping 必须回 pong，否则服务端会判客户端死了。"""
        try:
            msg = json.loads(raw)
        except Exception:
            return
        if msg.get("type") == "ping":
            try:
                self.ws.send(json.dumps({"type": "pong", "ts": msg.get("ts")}))
            except Exception:
                pass

    def drain(self, window_ms=400):
        """把接收队列里积压的帧读掉（照常回 ack）。

        不做这一步，"点击后第一帧"很可能是一帧点击前就产出的画面——它的字节和基线不同
        （页面在动），于是被测成 0ms 反馈。第一版就出过这个数。

        **按固定时长截断，不能按"静默多久"判停**：帧是 10fps 连续产生的，永远等不到
        静默窗口，那样会死循环（我第一版就是这么卡了 12 分钟）。
        """
        end = time.time() + window_ms / 1000.0
        self.ws.settimeout(0.05)
        dropped = 0
        try:
            while time.time() < end:
                try:
                    data = self.ws.recv()
                except websocket.WebSocketTimeoutException:
                    continue
                if isinstance(data, str):
                    self._on_text(data)
                elif len(data) >= FRAME_HEADER:
                    self._ack(struct.unpack(">I", data[1:5])[0])
                dropped += 1
        finally:
            self.ws.settimeout(15)
        return dropped

    def wait_text(self, type_name, deadline_s=10.0):
        end = time.time() + deadline_s
        while time.time() < end:
            try:
                data = self.ws.recv()
            except websocket.WebSocketTimeoutException:
                continue
            except Exception:
                return None
            if not isinstance(data, str):
                # 二进制帧也要 ack，不然等 control 的这段时间里背压会把通道掐了
                if len(data) >= FRAME_HEADER:
                    self._ack(struct.unpack(">I", data[1:5])[0])
                continue
            self._on_text(data)
            try:
                msg = json.loads(data)
            except Exception:
                continue
            if msg.get("type") == type_name:
                return int(time.time() * 1000), msg
        return None

    def send(self, payload):
        self.ws.send(json.dumps(payload))


def diff_ratio(a, b):
    """粗粒度差异比例：只在等长前缀上按 1/64 抽样比，够判断"画面变了没有"。

    JPEG 重编码会让整帧字节都不同，所以不能拿"字节不等"当变化。
    抽样比长度差 + 抽样点不同数，页面级变化会远超阈值，静止页面的重编码差异则很小。
    """
    if not a or not b:
        return 1.0
    if abs(len(a) - len(b)) / max(len(a), len(b)) > 0.05:
        return 1.0
    n = min(len(a), len(b))
    step = max(1, n // 64)
    same = sum(1 for i in range(0, n, step) if a[i] == b[i])
    total = len(range(0, n, step))
    return 1.0 - same / total


# ---------------------------------------------------------------- 指标

def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    if len(s) == 1:
        return s[0]
    k = (len(s) - 1) * p
    lo = int(k)
    hi = min(lo + 1, len(s) - 1)
    return s[lo] + (s[hi] - s[lo]) * (k - lo)


def summarize(name, values, unit="ms", basic=None, advanced=None, total=None):
    total = total if total is not None else len(values)
    row = {
        "指标": name,
        "P50": None if not values else round(pct(values, 0.50), 1),
        "P95": None if not values else round(pct(values, 0.95), 1),
        "最小": None if not values else round(min(values), 1),
        "最大": None if not values else round(max(values), 1),
        "样本": len(values),
        "失败": total - len(values),
        "单位": unit,
        "基础目标": basic,
        "进阶目标": advanced,
    }
    return row


# ---------------------------------------------------------------- 各项测试

def test_latency(tok, sid, viewer, n=80):
    """实时画面延迟：帧里的 ts 是服务端产出时刻，(本地收到时刻 - ts) 就是端到端延迟。
    同一台机器，没有时钟偏移问题。"""
    lat = []
    for _ in range(n):
        f = viewer.wait_frame(deadline_s=5)
        if f is None:
            continue
        now, fid, ts, _ = f
        lat.append(max(0, now - ts))
    return summarize("实时画面延迟", lat, "ms", "≤1200ms", "≤800ms", n)


def test_takeover(tok, sid, viewer, rounds=10):
    """人工接管切换：从发出接管请求到观看端收到 control 帧（界面就是靠这一帧改标签）。"""
    lat = []
    for i in range(rounds):
        target = "HUMAN" if i % 2 == 0 else "AGENT"
        obs = observation(tok, sid) or {}
        ctrl = obs.get("control") or {}
        if ctrl.get("holder") == target:
            target = "AGENT" if target == "HUMAN" else "HUMAN"
            ctrl = (observation(tok, sid) or {}).get("control") or {}
        t0 = int(time.time() * 1000)
        st, body = call("POST", "/sessions/%s/control" % sid,
                        {"holder": target, "expectedVersion": ctrl.get("version"),
                         "reason": "user_takeover" if target == "HUMAN" else "user_release"}, tok)
        if st != 200:
            print("    接管失败 %s -> %s: %s" % (target, st, str(body)[:160]))
            time.sleep(0.3)
            continue
        got = viewer.wait_text("control", deadline_s=5)
        if got is None:
            print("    等 control 帧超时（HTTP 已 200）")
            continue
        lat.append(got[0] - t0)
        time.sleep(0.2)
    if lat or rounds:
        ensure_holder(tok, sid, "AGENT")
    return summarize("人工接管切换", lat, "ms", "≤2000ms", "≤1000ms", rounds)


def test_reconnect(tok, sid, viewer, rounds=5):
    """断线后恢复原 Session：关掉通道，重新换票 + 握手 + 拿到第一帧。"""
    lat = []
    for _ in range(rounds):
        viewer.close()
        time.sleep(0.3)
        t0 = int(time.time() * 1000)
        try:
            viewer.open()
        except Exception:
            continue
        f = viewer.wait_frame(deadline_s=10)
        if f is None:
            continue
        lat.append(f[0] - t0)
    return summarize("断线后恢复原 Session", lat, "ms", "≤10000ms", "≤5000ms", rounds)


def test_input(tok, sid, viewer, rounds=8):
    """键鼠输入至画面反馈：从发出点击，到出现一帧与点击前明显不同的画面。

    用 example.com 上那个 Learn more 链接：点它会跳到 iana.org，画面必然整屏变化。
    比"发个 move 然后等任意一帧"诚实——后者测的是帧率，不是反馈。

    每轮的控制权要倒两次：`/act` 导航**要求 holder 是 AGENT**（ActDtos 里写死的校验），
    而 WS 输入要求 HUMAN。所以顺序是 交还 AGENT → 导航 → 接管 HUMAN → 点击。
    """
    lat = []
    for _ in range(rounds):
        if not ensure_holder(tok, sid, "AGENT"):
            print("    交还 AGENT 失败")
            continue
        obs = observation(tok, sid) or {}
        ctrl = obs.get("control") or {}
        st, body = call("POST", "/sessions/%s/act" % sid,
                        {"action": "navigate", "url": "https://example.com",
                         "observationId": obs.get("observationId"),
                         "expectedVersion": ctrl.get("version")}, tok)
        if st != 200:
            print("    导航失败 %s %s" % (st, str(body)[:120]))
            continue
        time.sleep(2.0)

        bounds = None
        for _try in range(4):
            obs = observation(tok, sid) or {}
            for nd in obs.get("nodes") or []:
                if "Learn more" in str(nd.get("name") or ""):
                    bounds = nd.get("bounds")
                    break
            if bounds:
                break
            time.sleep(0.8)
        if not bounds:
            print("    没找到 Learn more 节点，当前 URL=%s" % (obs or {}).get("url"))
            continue
        x = int(bounds["x"] + bounds["width"] / 2)
        y = int(bounds["y"] + bounds["height"] / 2)

        if not ensure_holder(tok, sid, "HUMAN"):
            print("    接管 HUMAN 失败")
            continue
        ctrl = (observation(tok, sid) or {}).get("control") or {}
        ver = ctrl.get("version")

        # 先把积压帧读干净，再取基线：否则基线本身可能是几百毫秒前的画面
        viewer.drain()
        base = viewer.wait_frame(deadline_s=5)
        if base is None:
            print("    基线帧没拿到")
            continue
        baseline_jpeg = base[3]
        viewer.drain()

        t0 = int(time.time() * 1000)
        viewer.send({"type": "input", "version": ver,
                     "event": {"kind": "mouse", "action": "move", "x": x, "y": y}})
        viewer.send({"type": "input", "version": ver,
                     "event": {"kind": "mouse", "action": "down", "x": x, "y": y,
                               "button": "left", "clickCount": 1}})
        viewer.send({"type": "input", "version": ver,
                     "event": {"kind": "mouse", "action": "up", "x": x, "y": y,
                               "button": "left", "clickCount": 1}})

        hit = viewer.wait_frame(baseline=baseline_jpeg, deadline_s=8, changed_only=True,
                                after_ts=t0)
        if hit is None:
            obs2 = observation(tok, sid) or {}
            print("    8s 内没有明显变化的帧；点(%d,%d) 当前 URL=%s" % (x, y, obs2.get("url")))
            dbg = viewer.wait_frame(deadline_s=6)
            print("      之后能拿到的帧：%s" % (
                None if dbg is None else "fid=%d ts-Δt=%dms diff=%.2f"
                % (dbg[1], dbg[0] - t0, diff_ratio(baseline_jpeg, dbg[3]))))
            continue
        lat.append(hit[0] - t0)

    ensure_holder(tok, sid, "AGENT")
    return summarize("键鼠输入至画面反馈", lat, "ms", "≤3000ms", "≤1000ms", rounds)


def test_create(tok, n=20):
    """顺序创建，测创建时间与成功率。"""
    lat, ok, total = [], 0, n
    for i in range(n):
        sid, ms, status = create_session(tok)
        if sid and status == "READY":
            ok += 1
            lat.append(ms)
        else:
            print("    第 %d 个失败：%s %s" % (i + 1, status, ms))
        if sid:
            stop_session(tok, sid)
        time.sleep(0.3)
    row = summarize("浏览器创建时间", lat, "ms", "≤20000ms", "≤15000ms", total)
    row["成功率"] = "%.0f%% (%d/%d)" % (100.0 * ok / total, ok, total)
    return row


def wait_all_idle(tok, timeout=240):
    """把所有会话停掉并等到占用归零。

    `checkCapacity()` 数的是"占用中"的会话，而 stop 是异步的（202）：刚发完 stop 的
    会话还挂在 STOPPING 上照样占名额。不先清干净就开测，会看到"上限 10 却只建起 7 个"
    ——那不是容量不够，是上一轮的尸体还没凉。
    """
    end = time.time() + timeout
    busy = []
    while time.time() < end:
        st, r = call("GET", "/sessions?size=100", None, tok)
        busy = [i for i in (r or {}).get("items", [])
                if i["status"] in ("CREATING", "READY", "STOPPING")]
        if not busy:
            return 0
        for i in busy:
            stop_session(tok, i["sessionId"])
        time.sleep(3)
    return len(busy)


def test_load(tok, browsers=10, watchers_per=2):
    """并发：**顺序**建满 10 个浏览器并同时持有，每个开 2 路观看 = 20 路连接，全部要能出帧。

    为什么顺序建：`SessionService.checkCapacity()` 是「先 count 再 insert」，不是原子的。
    10 个请求同时打进来会一起通过检查、一起起来——那样测出来的"10 台"是绕过上限的结果，
    并不能证明配置的容量真的支持 10。要验证容量，只能一个个建，让每次检查都看到前一个。
    （这个竞态本身是缺陷，已记在报告里，别用并发建来"通过"容量验收。）
    """
    results = {}
    created = []

    leftover = wait_all_idle(tok)
    if leftover:
        print("    还有 %d 个会话没退干净，容量可能不够，结果仅供参考" % leftover)

    t0 = time.time()
    for i in range(browsers):
        sid, ms, status = create_session(tok)
        created.append((i, sid, ms, status))
        if status != "READY":
            print("    第 %d 台没起来：%s（%.0fms）" % (i + 1, status, ms))
        time.sleep(0.2)
    wall = (time.time() - t0) * 1000

    ok = [c for c in created if c[3] == "READY"]
    lat = [c[2] for c in ok]
    results["并发创建"] = summarize("建成并同时持有 %d 台" % browsers, lat, "ms",
                                  "≤20000ms", "≤15000ms", browsers)
    results["并发创建"]["墙钟"] = round(wall, 1)
    results["并发创建"]["成功率"] = "%.0f%% (%d/%d)" % (100.0 * len(ok) / browsers, len(ok), browsers)

    # 观看侧：每个 READY 会话开 watchers_per 路。
    # 必须**全部打开之后**才开始计数：早先是"开一路、收满 5 帧、关掉，再开下一路"，
    # 那样 20 路从来不是同时在线，测出来的只是"20 次单路连接"。
    frames = {}
    errors = []
    first_seen = []
    lock = threading.Lock()

    seats = [(sid, k) for _, sid, _, _ in ok if sid
             for k in range(watchers_per)]
    total_watchers = len(seats)
    barrier = threading.Barrier(total_watchers + 1, timeout=90)
    window_s = 10.0

    def watch(sid, k):
        try:
            t_open = time.time()
            v = Viewer(tok, sid).open()
            first = v.wait_frame(deadline_s=20)
            if first is None:
                with lock:
                    frames[(sid, k)] = 0
                    errors.append("%s#%d 20s 内没出首帧" % (sid[:8], k))
                try:
                    barrier.wait()
                except Exception:
                    pass
                v.close()
                return
            first_ms = first[0] - t_open * 1000
            with lock:
                first_seen.append(((sid, k), first_ms))
            barrier.wait()                      # 20 路到齐，一起开始计帧
            n, end = 1, time.time() + window_s
            while time.time() < end:
                if v.wait_frame(deadline_s=3) is not None:
                    n += 1
            with lock:
                frames[(sid, k)] = n
            v.close()
        except Exception as e:  # noqa: BLE001
            with lock:
                errors.append("%s#%d %s" % (sid[:8], k, e))
            try:
                barrier.wait()
            except Exception:
                pass

    wthreads = [threading.Thread(target=watch, args=seat) for seat in seats]
    for t in wthreads:
        t.start()
    try:
        barrier.wait()                          # 主线程也等到齐，再放行
    except Exception:
        pass
    for t in wthreads:
        t.join()

    # 10fps 的窗口里应该收到约 100 帧，取 50 帧（=5fps）作为"这条连接真的在出画面"的下限
    #
    # **注意：这个线程版的观看数字不可作为"服务端并发能力"的结论。**
    # 20 条 WS 挤在一个 Python 进程里，每帧 40~60KB、200 帧/秒，解帧全抢同一把 GIL，
    # ack 会迟到，正好命中服务端"5 秒没 ack 就降到 5fps"。所以这里测出 4.5fps 是客户端自己的限速，
    # 不是服务端撑不住。要测真实并发观看，用 `_m2_watch_proc.py`（一路一进程）——
    # 那个才能区分"服务端慢"还是"我这几十行 Python 慢"。
    good = sum(1 for v in frames.values() if v >= 50)
    first_ms = [x for _, x in first_seen]
    results["并发观看"] = {
        "指标": "同时实时观看连接（%d 路同时在线 %.0fs，每路至少 50 帧）" % (total_watchers, window_s),
        "样本": total_watchers,
        "成功": good,
        "失败": total_watchers - good,
        "首帧P50ms": None if not first_ms else round(pct(first_ms, 0.5), 1),
        "首帧P95ms": None if not first_ms else round(pct(first_ms, 0.95), 1),
        "首帧最大ms": None if not first_ms else round(max(first_ms), 1),
        "每路帧数最小": None if not frames else min(frames.values()),
        "每路帧数中位": None if not frames else int(statistics.median(frames.values())),
        "错误": errors[:4],
        "基础目标": 20,
    }

    for _, sid, _, _ in created:
        if sid:
            stop_session(tok, sid)
    return results


# ---------------------------------------------------------------- main

def main():
    which = sys.argv[1:] or ["latency"]
    tok = login()
    out = {"环境": {
        "服务端": "localhost:8080（docker compose，本机同机部署）",
        "浏览器执行器": "localhost:8081（Playwright / Chromium headless）",
        "客户端": "本脚本同机运行，无网络跳数；WS 与帧时间戳共用本机时钟",
        "viewport": "1280x900",
        "目标站点": "https://example.com（静态页，用于键鼠反馈判据）",
        "时间": time.strftime("%Y-%m-%d %H:%M:%S"),
    }}

    if "create20" in which or "all" in which:
        print("== 创建时间（顺序 20 次）==")
        out["创建时间"] = test_create(tok, 20)

    if "load" in which or "all" in which:
        print("== 并发：10 浏览器 / 20 观看 ==")
        out["并发"] = test_load(tok, 10, 2)

    want_session = any(k in which for k in ("latency", "takeover", "reconnect", "input", "all"))
    if want_session:
        sid, ms, status = create_session(tok)
        print("测试会话 %s（%s，%.0fms）" % (sid, status, ms))
        if status != "READY":
            raise SystemExit("会话没就绪，后面测不了：%s" % status)
        viewer = Viewer(tok, sid).open()
        viewer.wait_frame(deadline_s=10)          # 等首帧，握手后必到
        time.sleep(1.0)

        if "latency" in which or "all" in which:
            print("== 画面延迟 ==")
            out["画面延迟"] = test_latency(tok, sid, viewer)
        if "takeover" in which or "all" in which:
            print("== 接管切换 ==")
            out["接管切换"] = test_takeover(tok, sid, viewer)
        if "reconnect" in which or "all" in which:
            print("== 断线恢复 ==")
            out["断线恢复"] = test_reconnect(tok, sid, viewer)
        if "input" in which or "all" in which:
            print("== 键鼠反馈 ==")
            out["键鼠反馈"] = test_input(tok, sid, viewer)
            ensure_holder(tok, sid, "AGENT")

        viewer.close()
        stop_session(tok, sid)

    with open("_m2_bench_result.json", "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)

    print("\n" + json.dumps(out, ensure_ascii=False, indent=2))
    print("\n写出 _m2_bench_result.json")


if __name__ == "__main__":
    main()
