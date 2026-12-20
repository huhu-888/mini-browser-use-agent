# -*- coding: utf-8 -*-
"""合后回归：M2 建会话链路 × C5 profile（#51 改了 load 的密文校验，会改 M2 的错误码路径）。

验三件事：
  C. 匿名会话 —— 先跑，兼作 worker 就绪探针（上一轮 B 撞冷启动误报过 503）
  B. 有密文且 VALID 的 profile —— 必须 201 READY；密文用 worker 真密钥加密，能真解开
  A. 空密文 profile —— 必须 409，且错误码是 profile-not-verified（实测口径，非 commit message 写的 login-required）

用法：python _m2_profile_session_regress.py
前提：容器已用最新 main 重建并在跑。
"""
import base64, hashlib, json, os, subprocess, sys, time, urllib.request, urllib.error

# 同 _m2_bench.py：凭据走环境变量，不入库。
BASE = os.environ.get("M2_BASE", "http://localhost:8080/api")
PID = os.environ.get("M2_PROJECT_ID", "")
EMAIL = os.environ.get("M2_EMAIL", "")
PWD = os.environ.get("M2_PASSWORD", "")
WORKER = "deploy-browser-worker-1"

results = []


def check(name, ok, detail):
    results.append((name, ok, detail))
    print(("  PASS  " if ok else "  FAIL  ") + name + "  |  " + str(detail)[:130])


def call(method, path, body=None, token=None, timeout=90):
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
    except Exception as e:
        return 0, str(e)


def code_of(body):
    if isinstance(body, dict):
        return body.get("code") or body.get("error") or str(body)[:80]
    return str(body)[:80]


def wait_ready(sid, tok, limit=75):
    deadline = time.time() + limit
    last = None
    while time.time() < deadline:
        st, s = call("GET", f"/sessions/{sid}", None, tok)
        if st == 200 and isinstance(s, dict):
            last = s.get("status")
            if last in ("READY", "FAILED", "STOPPED"):
                return last, s
        time.sleep(1.5)
    return last, None


def real_cipher():
    """用 worker 容器里的真密钥造一份它能解开的密文；密钥不落日志。"""
    raw = subprocess.run(
        ["docker", "inspect", WORKER, "--format", "{{range .Config.Env}}{{println .}}{{end}}"],
        capture_output=True, text=True, timeout=30).stdout
    key = ""
    for line in raw.splitlines():
        if line.startswith("PROFILE_KEY_V1="):
            key = line.split("=", 1)[1].strip()
    if not key:
        raise RuntimeError("拿不到 PROFILE_KEY_V1")
    out = subprocess.run(["node", "_make_cipher.js", key],
                         capture_output=True, text=True, timeout=30)
    if out.returncode != 0:
        raise RuntimeError("生成密文失败: " + out.stderr.strip()[:200])
    b64, sha = out.stdout.strip().splitlines()[:2]
    return b64, sha


st, login = call("POST", "/auth/login", {"email": EMAIL, "password": PWD})
if st != 200:
    print("登录失败", st, login)
    sys.exit(2)
tok = login["token"]

profiles, sessions = [], []

try:
    print("\n--- C. 匿名会话（兼 worker 就绪探针） ---")
    st, s3 = call("POST", "/sessions",
                  {"viewport": {"width": 800, "height": 600}, "idleTimeoutSeconds": 300}, tok)
    check("[C1] 匿名建会话 201", st == 201, f"HTTP {st} {code_of(s3) if st != 201 else ''}")
    if st == 201:
        sessions.append(s3["sessionId"])
        status3, _ = wait_ready(s3["sessionId"], tok)
        check("[C2] 匿名会话到达 READY", status3 == "READY", f"status={status3}")

    print("\n--- B. 真密文的 VALID profile → 建会话应 201 READY ---")
    try:
        cipher, sha = real_cipher()
        cipher_ok = True
    except Exception as e:
        cipher_ok = False
        check("[B0] 生成真密文", False, e)
    if cipher_ok:
        st, p = call("POST", "/profiles", {"name": "regress-login", "site": "https://example.com"}, tok)
        profiles.append(p["profileId"])
        st, up = call("PUT", f"/profiles/{p['profileId']}/storage-ref",
                      {"storageStateCipher": cipher, "keyVersion": 1,
                       "expectedVersion": p["currentVersion"], "sha256": sha}, tok)
        check("[B1] 上传真密文", st == 200 and up.get("status") == "UNVERIFIED",
              f"HTTP {st} {up.get('status')}")
        st, v = call("POST", f"/profiles/{p['profileId']}/verify", None, tok)
        check("[B2] profile 走到 VALID", st == 200 and v.get("profileStatus") == "VALID",
              f"HTTP {st} {v.get('result')}/{v.get('profileStatus')}")

        ref = f"prf_{p['profileId']}@v{up['currentVersion']}"
        st, s = call("POST", "/sessions",
                     {"profileRef": ref, "viewport": {"width": 1280, "height": 900},
                      "idleTimeoutSeconds": 300}, tok)
        ok_create = st == 201
        check("[B3] 建会话被受理（201）", ok_create,
              f"HTTP {st} {code_of(s) if not ok_create else s.get('sessionId')}")
        if ok_create:
            sid = s["sessionId"]
            sessions.append(sid)
            status, detail = wait_ready(sid, tok)
            check("[B4] 会话到达 READY（登录态真的注入成功）", status == "READY",
                  f"status={status} holder={detail.get('controlHolder') if detail else '?'}")

    print("\n--- A. 空密文 profile → 建会话应在 server 就拒（409） ---")
    st, pe = call("POST", "/profiles", {"name": "regress-empty", "site": "https://example.com"}, tok)
    profiles.append(pe["profileId"])
    st, s2 = call("POST", "/sessions",
                  {"profileRef": pe["profileRef"], "viewport": {"width": 800, "height": 600}}, tok)
    check("[A1] 返回 409 而非 503/201", st == 409, f"HTTP {st} {code_of(s2)}")
    check("[A2] 错误码 profile-not-verified", code_of(s2) == "profile-not-verified", code_of(s2))
    if st == 201 and isinstance(s2, dict):
        sessions.append(s2["sessionId"])
finally:
    for sid in sessions:
        call("POST", f"/sessions/{sid}/stop", {}, tok)
    for pid_ in profiles:
        call("DELETE", f"/profiles/{pid_}", None, tok)

bad = [r for r in results if not r[1]]
print("\n" + "=" * 62)
print(f"结果：{len(results) - len(bad)}/{len(results)} PASS")
if bad:
    print("未通过：")
    for name, _, detail in bad:
        print("  - " + name + "  → " + str(detail)[:130])
sys.exit(1 if bad else 0)
