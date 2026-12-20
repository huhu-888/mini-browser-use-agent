"""
M2 人工键鼠端到端验证。

验证的不是"代码能编译"，而是：前端那六类监听会发出的帧，走真实 WS 到真实 worker，
打在真实 Chromium 上，页面真的产生了反应。

路径刻意照前端实现走：先 move 再 down 再 up（LiveView.vue 里就是这么发的），
坐标取自 observation 的 bounds 中心——和肉眼点链接中心是同一个点。
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

import websocket

# 同 _m2_bench.py：凭据走环境变量，不入库。
BASE = os.environ.get("M2_BASE", "http://localhost:8080/api")
PROJECT = os.environ.get("M2_PROJECT_ID", "")
SID = sys.argv[1] if len(sys.argv) > 1 else "daffaaa0-892e-4e2d-876b-cc27c350f0e1"
TARGET_URL = "https://example.com"


def call(method, path, body=None, token=None, timeout=90):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    req.add_header("X-Project-Id", PROJECT)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else None
        except Exception:
            return e.code, {"raw": raw.decode("utf-8", "replace")}


def step(name, ok, detail=""):
    print(f"[{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail else ""))
    return ok


def drain(ws, seconds):
    """收 seconds 秒内到达的所有文本帧；二进制（画面帧）忽略。"""
    msgs = []
    deadline = time.time() + seconds
    while time.time() < deadline:
        ws.settimeout(max(0.1, deadline - time.time()))
        try:
            m = ws.recv()
        except Exception:
            break
        if isinstance(m, str):
            msgs.append(json.loads(m))
    return msgs


def main():
    email = os.environ.get("M2_EMAIL", "")
    password = os.environ.get("M2_PASSWORD", "")
    if not email or not password:
        print("缺少登录参数：请先设置 M2_EMAIL / M2_PASSWORD（可选 M2_PROJECT_ID、M2_BASE）")
        return 2
    st, login = call("POST", "/auth/login", {"email": email, "password": password})
    if st != 200:
        print("登录失败", st, login)
        return 1
    token = login["token"]

    st, sess = call("GET", f"/sessions/{SID}", token=token)
    if st != 200:
        print("会话不存在", st, sess)
        return 1
    print(f"会话 {SID} status={sess['status']} holder={sess['control']['holder']} "
          f"v={sess['control']['version']}")
    if sess["status"] != "READY":
        print("会话不在 READY，先重建")
        return 1

    version = sess["control"]["version"]

    # ---- 1. 交还 AGENT，才能用 /act 导航 ----
    if sess["control"]["holder"] != "AGENT":
        st, ctl = call("POST", f"/sessions/{SID}/control",
                       {"holder": "AGENT", "expectedVersion": version, "reason": "user_release"},
                       token)
        if not step("交还控制权给 AGENT", st == 200, f"HTTP {st} {ctl}"):
            return 1
        version = ctl["version"]

    # ---- 2. 观察一次，拿 observationId ----
    st, obs = call("GET", f"/sessions/{SID}/observation", token=token)
    if not step("观察页面", st == 200, f"HTTP {st}" if st != 200 else obs.get("url", "")):
        return 1
    version = obs["control"]["version"]

    # ---- 3. 导航到目标页（AI 的动作走 /act，人的键鼠走 WS，这是两条路） ----
    if obs.get("url", "").startswith(TARGET_URL) is False:
        st, act = call("POST", f"/sessions/{SID}/act",
                       {"action": "navigate", "url": TARGET_URL,
                        "observationId": obs["observationId"], "expectedVersion": version},
                       token)
        if not step("导航到 example.com", st == 200, f"HTTP {st} {act}"):
            return 1
        time.sleep(2)

    # ---- 4. 重新观察，取链接的 bounds ----
    st, obs = call("GET", f"/sessions/{SID}/observation", token=token)
    if not step("获取元素坐标", st == 200):
        return 1
    print(f"     当前 URL: {obs.get('url')}")
    link = next((n for n in obs.get("nodes", []) if n.get("role") == "link"), None)
    if link is None:
        print("     页面上没有 link 节点，节点列表：")
        for n in obs.get("nodes", [])[:10]:
            print("      ", n.get("role"), n.get("name"))
        return 1
    b = link["bounds"]
    cx, cy = int(b["x"] + b["width"] / 2), int(b["y"] + b["height"] / 2)
    print(f"     目标链接: 「{link['name']}」bounds={b} -> 点击点 ({cx},{cy})")
    version = obs["control"]["version"]

    # ---- 5. 接管控制权 ----
    st, ctl = call("POST", f"/sessions/{SID}/control",
                   {"holder": "HUMAN", "expectedVersion": version, "reason": "user_takeover"},
                   token)
    if not step("接管控制权", st == 200, f"HTTP {st} {ctl}"):
        return 1
    version = ctl["version"]

    # ---- 6. 连 WS，发人工键鼠 ----
    st, ticket = call("POST", f"/sessions/{SID}/ws-ticket", {}, token)
    if not step("换取 ws ticket", st == 200, f"HTTP {st} {ticket}"):
        return 1
    ws = websocket.create_connection(f"{ticket['wsUrl']}?ticket={ticket['ticket']}", timeout=20)
    hello = drain(ws, 3)
    hello_frame = next((m for m in hello if m.get("type") == "hello"), None)
    if not step("收到 hello", hello_frame is not None,
                f"holder={hello_frame.get('control', {}).get('holder')}, "
                f"v={hello_frame.get('control', {}).get('version')}" if hello_frame else ""):
        return 1
    version = hello_frame["control"]["version"]

    def send(event, ver=None):
        ws.send(json.dumps({"type": "input", "version": version if ver is None else ver, "event": event}))

    # 6a. 链接在 y=746，超出 720 视口（example.com 的内容比一屏高）。先滚一段把它带进视口，
    #     这一步同时验证 wheel 这条路径——人的滚动和点击发的是同一条 input 通道。
    if cy > 700 or not link.get("inViewport", True):
        send({"kind": "wheel", "action": "scroll", "x": 640, "y": 360, "deltaX": 0, "deltaY": 300})
        drain(ws, 2)
        time.sleep(1)
        st, obs3 = call("GET", f"/sessions/{SID}/observation", token=token)
        moved = next((n for n in obs3.get("nodes", [])
                      if n.get("role") == "link" and n.get("inViewport")), None)
        if moved is None:
            print("     滚动后链接仍不在视口内")
            return 1
        b = moved["bounds"]
        cx, cy = int(b["x"] + b["width"] / 2), int(b["y"] + b["height"] / 2)
        print(f"     滚动后链接位置: bounds={b} -> 点击点 ({cx},{cy})")

    # 6b. move（前端 mousedown 的第一条；少了它 down 会落在 (0,0)）
    send({"kind": "mouse", "action": "move", "x": cx, "y": cy})
    # 6c. down
    send({"kind": "mouse", "action": "down", "x": cx, "y": cy, "button": "left", "clickCount": 1})
    # 6d. up
    send({"kind": "mouse", "action": "up", "x": cx, "y": cy, "button": "left", "clickCount": 1})

    errs = [m for m in drain(ws, 4) if m.get("type") == "error"]
    step("move/down/up 未被拒绝", not errs, str(errs) if errs else "无 error 帧")

    # ---- 7. 页面真的变了吗 ----
    time.sleep(2)
    st, sess2 = call("GET", f"/sessions/{SID}", token=token)
    st2, obs2 = call("GET", f"/sessions/{SID}/observation", token=token)
    new_url = obs2.get("url") if st2 == 200 else sess2.get("currentUrl")
    ok = new_url and new_url.startswith("https://www.iana.org")
    step("点击真的生效（URL 跳到 iana.org）", bool(ok), f"当前 URL: {new_url}")

    # ---- 8. 错误路径：版本不符应回 session-version-conflict ----
    send({"kind": "mouse", "action": "move", "x": 10, "y": 10}, ver=version + 99)
    got = drain(ws, 4)
    conflict = any(m.get("type") == "error" and m.get("code") == "session-version-conflict" for m in got)
    corrected = any(m.get("type") == "control" for m in got)
    step("旧 version 被拒并回推 control 帧", conflict and corrected,
         f"error={conflict}, 跟进的 control 帧={corrected}")

    # ---- 9. 错误路径：坐标越界应回 invalid-argument ----
    send({"kind": "mouse", "action": "move", "x": 99999, "y": 99999})
    got = drain(ws, 4)
    bad = any(m.get("type") == "error" and m.get("code") == "invalid-argument" for m in got)
    step("越界坐标被拒（invalid-argument）", bad, str([m for m in got if m.get('type') == 'error']))

    ws.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
