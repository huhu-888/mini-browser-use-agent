#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
反向对照：真登录页必须仍判 LOGIN_REQUIRED。

只改兜底、不许伤到强信号分支 —— 这个脚本就是来证明"没伤到"的。
判据：result == "LOGIN_REQUIRED" 且 profileStatus == "EXPIRED"（这条会写库，属预期）。
"""
import base64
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
SITE = os.environ.get("M6_SITE", "https://passport.bilibili.com/login")


def call(method, path, body=None, token=None, timeout=120):
    data = None if body is None else json.dumps(body).encode()
    headers = {"Content-Type": "application/json", "X-Project-Id": PROJECT}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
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
    code, body = call("POST", "/api/auth/login", {"email": EMAIL, "password": PASSWORD})
    if code != 200:
        print("[FAIL] 登录 -> %s" % code)
        return 2
    token = body["token"]

    name = "c5-loginpage-%d" % int(time.time())
    code, prof = call("POST", "/api/profiles", {"name": name, "site": SITE}, token)
    if code != 201:
        print("[FAIL] 建 profile -> %s %s" % (code, prof))
        return 2
    pid, ver = prof["profileId"], prof["currentVersion"]
    print("[ok] 建 profile %s v%d site=%s" % (pid, ver, SITE))

    with open(os.environ.get("M6_CIPHER_FILE", "./_c5_cipher.txt"), "r", encoding="utf-8") as f:
        lines = [ln.strip() for ln in f if ln.strip()]
    cipher = base64.b64decode(lines[0])
    code, up = call("PUT", "/api/profiles/%s/storage-ref" % pid, {
        "storageStateCipher": lines[0],
        "sha256": lines[1],
        "keyVersion": 1,
        "expectedVersion": ver,
    }, token)
    if code != 200:
        print("[FAIL] 上传密文 -> %s %s" % (code, up))
        return 2
    print("[ok] 上传密文 -> v%d" % up["currentVersion"])

    print("-" * 64)
    code, res = call("POST", "/api/profiles/%s/verify" % pid, None, token)
    print(json.dumps(res, ensure_ascii=False, indent=2))

    ok = (code == 200 and res.get("result") == "LOGIN_REQUIRED"
          and res.get("profileStatus") == "EXPIRED")
    print("-" * 64)
    print("[%s] result        期望 LOGIN_REQUIRED 实得 %r"
          % ("ok " if res.get("result") == "LOGIN_REQUIRED" else "FAIL", res.get("result")))
    print("[%s] profileStatus 期望 EXPIRED        实得 %r"
          % ("ok " if res.get("profileStatus") == "EXPIRED" else "FAIL", res.get("profileStatus")))
    print("PROFILE_ID=%s" % pid)
    print("结论：%s" % ("PASS —— 强信号分支照常工作，改动没波及登录页判定"
                       if ok else "FAIL —— 强信号分支被影响了，要回看 judge() 的分支顺序"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
