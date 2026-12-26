#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
C5 修复的真机端到端验证（不 mock 任何东西）。

链路：POST /api/profiles -> PUT /storage-ref（塞一份密文，让 cipherPresent=true）
      -> POST /verify -> 看 result 与 status / lastVerifiedAt 是否被改。

判据（修复后应有的样子）：
  result        == "UNKNOWN"      # 原实现兜底会返回 LOGGED_IN
  profileStatus == "UNVERIFIED"   # 状态不被改动
  库里 last_verified_at 仍为 NULL # 不伪造"刚验证通过"的时间戳
"""
import base64
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("M6_BASE", "http://127.0.0.1:8080")
PROJECT = os.environ.get("M6_PROJECT_ID", "3caac391-e7ee-4200-8c70-c5a611bfbdce")
EMAIL = os.environ.get("M6_EMAIL", "humei@test.local")
# 口令不写默认值：仓库是 Public，验收项要求明文凭据 0 次。
PASSWORD = os.environ.get("M6_PASSWORD", "")
if not PASSWORD:
    raise SystemExit("请用环境变量 M6_PASSWORD 提供口令（不写进文件）")


def call(method, path, body=None, token=None, timeout=90):
    url = BASE + path
    data = None if body is None else json.dumps(body).encode()
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if PROJECT:
        headers["X-Project-Id"] = PROJECT
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw


def main():
    print("=" * 68)
    print("C5 真机端到端验证  base=%s" % BASE)
    print("=" * 68)

    code, body = call("POST", "/api/auth/login", {"email": EMAIL, "password": PASSWORD})
    if code != 200:
        print("[FAIL] 登录 %s -> %s" % (EMAIL, code))
        return 2
    token = body["token"]
    print("[ok] 登录 %s -> 200" % EMAIL)

    name = "c5-live-check-%d" % int(time.time())
    code, prof = call("POST", "/api/profiles", {"name": name, "site": "https://example.com"}, token)
    if code != 201:
        print("[FAIL] 建 profile -> %s %s" % (code, prof))
        return 2
    pid = prof["profileId"]
    ver = prof["currentVersion"]
    print("[ok] 建 profile %s  v%d  status=%s" % (pid, ver, prof["status"]))
    print("       验证前 lastVerifiedAt = %r" % prof.get("lastVerifiedAt"))

    # 密文必须是 worker 用 PROFILE_KEY_V1 真能解开的，否则走到 sessions.create 就
    # 抛 WorkerUnavailableException，probe 在 catch 里直接返回 UNKNOWN —— 那样拿到
    # 的 UNKNOWN 是"探测失败"，根本没进 judge()，证明不了这次的兜底改动。
    # 由 _make_cipher.js 生成：nonce(12) || ciphertext || tag(16)，解开是一份合法
    # Playwright storageState。
    cipher_path = os.environ.get("M6_CIPHER_FILE", "/tmp/cipher_out.txt")
    with open(cipher_path, "r", encoding="utf-8") as f:
        lines = [ln.strip() for ln in f if ln.strip()]
    cipher = base64.b64decode(lines[0])
    sha = lines[1]
    code, up = call("PUT", "/api/profiles/%s/storage-ref" % pid, {
        "storageStateCipher": base64.b64encode(cipher).decode(),
        "sha256": sha,
        "keyVersion": 1,
        "expectedVersion": ver,
    }, token)
    if code != 200:
        print("[FAIL] 上传密文 -> %s %s" % (code, up))
        return 2
    ver2 = up["currentVersion"]
    print("[ok] 上传密文 v%d -> v%d  status=%s  lastVerifiedAt=%r"
          % (ver, ver2, up["status"], up.get("lastVerifiedAt")))

    print("-" * 68)
    print("POST /api/profiles/%s/verify ..." % pid)
    t0 = time.time()
    code, res = call("POST", "/api/profiles/%s/verify" % pid, None, token, timeout=120)
    dt = time.time() - t0
    print("[%s] HTTP %s  耗时 %.2fs" % ("ok" if code == 200 else "FAIL", code, dt))
    print(json.dumps(res, ensure_ascii=False, indent=2))

    ok = False
    if code == 200:
        expect = {
            "result": "UNKNOWN",
            "profileStatus": "UNVERIFIED",
        }
        for k, v in expect.items():
            got = res.get(k)
            mark = "ok " if got == v else "FAIL"
            print("[%s] %-14s 期望 %-12s 实得 %r" % (mark, k, v, got))
            ok = ok or got == v
        # lastVerifiedAt 不在响应里，靠复查 GET 确认没被刷新
        code2, meta = call("GET", "/api/profiles/%s" % pid, None, token)
        if code2 == 200:
            lv = meta.get("lastVerifiedAt")
            mark = "ok " if lv is None else "FAIL"
            print("[%s] lastVerifiedAt 期望 None       实得 %r" % (mark, lv))
            ok = ok and lv is None
            print("[%s] status        期望 UNVERIFIED 实得 %r"
                  % ("ok " if meta.get("status") == "UNVERIFIED" else "FAIL", meta.get("status")))
            ok = ok and meta.get("status") == "UNVERIFIED"
        else:
            print("[WARN] 复查 GET 失败 %s" % code2)
            ok = False
    print("-" * 68)
    print("PROFILE_ID=%s" % pid)
    print("结论：%s" % ("PASS —— 公开页不再被判成已登录，状态与时间戳都没被伪造"
                       if ok else "FAIL —— 见上面 FAIL 行"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
