# -*- coding: utf-8 -*-
"""C5 对照实验：把同一套 `M2ProfileProbe.judge()` 判定链喂两种页面，看它分不分得开。

## 为什么要有这份脚本

C5 出门条件问的是「Profile 复用成功」，落到 `verify` 上就是一句话：**这个 Profile 到底登录着没有。**
`judge()` 的答案只有三种（`LOGGED_IN` / `LOGIN_REQUIRED` / `UNKNOWN`），所以实验设计成
「一个从未登录过的公开页」对「一个货真价实的登录页」，看它能不能分开：

- A `example.com` —— 纯展示页，从没登录过任何账号。正确答案是 `UNKNOWN`（看不出来）或
  `LOGIN_REQUIRED`（要登录才能用），**不可能是 `LOGGED_IN`**。
- B `passport.bilibili.com/login` —— 真登录页，正确答案是 `LOGIN_REQUIRED`。

如果 A 判 `LOGGED_IN`，那这条判定对「不需要登录的页面」是**假通过**——而 verify 的整个意义
就是回答「登录着没有」。

## 这份是复刻，不是调用本体

`judge()` 是 `M2ProfileProbe` 的 `private static` 方法，Python 侧调不到，所以下面
`judge()` 是**逐行照抄** `apps/server/src/main/java/com/minibrowser/server/m6/profile/M2ProfileProbe.java`
（基线 `main@278f752`，含 PR #65）的分支顺序与词表。

**引用这份结果时要写明它是复刻。** 真正的权威判定在 `M2ProfileProbeTest` 里；
之所以不把这条写成 JUnit 用例，是因为在当前代码下它会**失败**——一个红着的用例进不了 CI。

## 与 PR #65 的关系

#65 把 `visibleText` 纳入了第 2、3 条的文本源（方向是对的），同时把兜底那行的
`meaningful` 从「title 非空 或 nodes 非空」放宽成「**或 正文非空**」。
对 `example.com` 这种页面，第 4 条兜底本来就会命中，放宽之后命中的面更宽。
**这是 L12 的核心：假通过没有被 #65 修掉。**

## 跑法

    export M2_BASE='http://localhost:8080/api'
    export M2_EMAIL='<账号>' M2_PASSWORD='<口令>' M2_PROJECT_ID='<projects.id>'
    python _m2_profile_judge_contrast.py

脚本自己建会话、导航、取 observation、判、停会话。结果同时打印并写同名 JSON。
退出码：`2` = 环境不通没测到；`0` = 两个页面都取到了 observation。
"""
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

BASE = os.environ.get("M2_BASE", "http://localhost:8080/api")

# ---- 以下四组词表与 LOGIN_PATH 全部照抄 M2ProfileProbe（含 PR #65 把「退出」改成「退出账号」）----
LOGIN_TITLE_WORDS = ["登录", "登入", "login", "sign in", "log in", "ログイン", "로그인"]
LOGIN_TEXT_WORDS = ["登录", "登入", "sign in", "log in", "login", "ログイン", "로그인"]
LOGOUT_WORDS = ["退出登录", "退出账号", "注销", "sign out", "log out", "logout"]
PASSWORD_WORDS = ["密码", "password", "passcode"]
LOGIN_PATH = re.compile(
    r"/(login|log-in|signin|sign-in|sign_in|auth|sso|passport|account/login|accounts/login|user/login)"
    r"(/|$|\.|\?|#)")


def contains_any(text, words):
    return text is not None and any(w in text for w in words)


def is_loadable_page(obs):
    url = obs.get("url") or ""
    if not url.strip():
        return False
    low = url.lower()
    return "about:blank" not in low and not low.startswith("chrome-error:")


def is_login_path(url):
    from urllib.parse import urlsplit
    try:
        parts = urlsplit(url or "")
        path, fragment = parts.path, parts.fragment
    except ValueError:
        path, fragment = (url or ""), None
    if matches_login_path(path):
        return True
    return fragment is not None and matches_login_path(
        fragment if fragment.startswith("/") else "/" + fragment)


def matches_login_path(raw):
    if not raw or not raw.strip():
        return False
    low = raw.lower()
    if "callback" in low or "oauth" in low:
        return False
    return bool(LOGIN_PATH.search(low))


def judge(obs):
    """逐行复刻 M2ProfileProbe.judge(Observation) -> Outcome。返回 (verdict, 依据)。"""
    if not is_loadable_page(obs):
        return "UNKNOWN", "isLoadablePage=false"

    title = (obs.get("title") or "").lower()
    nodes = obs.get("nodes") or []

    password_field = False
    names = []
    for node in nodes:
        name = (node.get("name") or "").lower()
        value = (node.get("value") or "").lower()
        tag = (node.get("htmlTag") or "").lower()
        names.append(" " + name + " " + value)
        if tag == "input" and contains_any(name, PASSWORD_WORDS):
            password_field = True
        if (node.get("role") or "").lower() == "textbox" and contains_any(name, PASSWORD_WORDS):
            password_field = True
    node_text = "".join(names)

    vt = obs.get("visibleText")
    visible_text = None if vt is None else vt.lower()

    login_url = is_login_path(obs.get("url") or "")
    login_title = contains_any(title, LOGIN_TITLE_WORDS)
    if login_url or login_title or password_field:
        return "LOGIN_REQUIRED", f"login_url={login_url} login_title={login_title} pwd={password_field}"

    if contains_any(node_text, LOGOUT_WORDS) or contains_any(visible_text, LOGOUT_WORDS):
        return "LOGGED_IN", "命中注销词"

    if contains_any(node_text, LOGIN_TEXT_WORDS) or contains_any(visible_text, LOGIN_TEXT_WORDS):
        return "LOGIN_REQUIRED", "命中登录词"

    meaningful = bool(title.strip()) or len(nodes) > 0 or (visible_text is not None and visible_text.strip() != "")
    return ("LOGGED_IN" if meaningful else "UNKNOWN"), f"兜底 meaningful={meaningful}"


def need(name):
    v = os.environ.get(name)
    if not v:
        print(f"缺环境变量 {name}", file=sys.stderr)
        sys.exit(2)
    return v


def call(method, path, token=None, body=None, project=None, timeout=120):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    if project:
        req.add_header("X-Project-Id", project)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, {"raw": raw[:300]}


def probe(token, pid, site):
    st, sess = call("POST", "/sessions", token=token, project=pid,
                    body={"purpose": "verify", "allowedDomains": [site.split("/")[0]],
                          "recording": {"enabled": False}, "idleTimeoutSeconds": 600})
    if st not in (200, 201):
        return None, f"建会话失败 {st} {json.dumps(sess, ensure_ascii=False)[:200]}"
    sid, ver = sess["sessionId"], sess["control"]["version"]
    try:
        st, obs = call("GET", f"/sessions/{sid}/observation", token=token, project=pid)
        st, r = call("POST", f"/sessions/{sid}/act", token=token, project=pid,
                     body={"action": "navigate", "url": "https://" + site,
                           "observationId": obs["observationId"], "expectedVersion": ver})
        if not r.get("ok"):
            return None, f"导航失败 {json.dumps(r.get('error'), ensure_ascii=False)}"
        time.sleep(4)  # 等页面稳定（导航返回 ≠ 渲染完）
        st, obs = call("GET", f"/sessions/{sid}/observation", token=token, project=pid)
        return obs, None
    finally:
        call("POST", f"/sessions/{sid}/stop", token=token, project=pid)


SITES = [
    ("example.com", "纯展示页，从未登录过任何账号", "NOT_LOGGED_IN"),
    ("passport.bilibili.com/login", "真实登录页", "LOGIN_REQUIRED"),
]

EXPECT = {"NOT_LOGGED_IN": ("UNKNOWN", "LOGIN_REQUIRED")}


def main():
    email, pw = need("M2_EMAIL"), need("M2_PASSWORD")
    pid = need("M2_PROJECT_ID")

    st, tok = call("POST", "/auth/login", body={"email": email, "password": pw})
    if st != 200 or "token" not in tok:
        print(f"登录失败 {st} {tok}", file=sys.stderr)
        sys.exit(2)
    token = tok["token"]

    rows, pass_n = [], 0
    for site, what, expect in SITES:
        print("=" * 64)
        print(f"{site}   （{what}）")
        obs, err = probe(token, pid, site)
        if err:
            print("  ", err, file=sys.stderr)
            rows.append({"site": site, "error": err})
            continue
        verdict, why = judge(obs)
        allowed = EXPECT.get(expect, (expect,))
        ok = verdict in allowed
        pass_n += 1 if ok else 0
        vt = obs.get("visibleText")
        row = {
            "site": site,
            "actual": what,
            "expect": list(allowed),
            "verdict": verdict,
            "why": why,
            "pass": ok,
            "url": obs.get("url"),
            "title": obs.get("title"),
            "nodeCount": len(obs.get("nodes") or []),
            "visibleTextLength": None if vt is None else len(vt),
            "visibleTextHead": (vt or "")[:120].replace("\n", " ") or None,
        }
        rows.append(row)
        print(f"   url={row['url']}")
        print(f"   title={row['title']!r}  nodes={row['nodeCount']}  visibleTextLength={row['visibleTextLength']}")
        print(f"   >>> {verdict}   （{why}）")
        print("   " + ("OK" if ok else f"假通过：期望 {allowed}，实际 {verdict}"))

    got = [r for r in rows if "verdict" in r]
    print()
    print(f"=== 取到 observation 的 {len(got)} 个站点，判对 {pass_n} 个 ===")

    out = {
        "verdict": "DONE" if got else "NO-DATA",
        "note": "judge() 是 M2ProfileProbe.judge 的逐行复刻（词表与分支顺序照抄 main@278f752），不是调用本体",
        "expectNote": "example.com 从没登录过，正确答案是 UNKNOWN 或 LOGIN_REQUIRED，不可能是 LOGGED_IN",
        "baseline": "main@278f752（含 PR #65）",
        "at": datetime.now(timezone.utc).isoformat(),
        "rows": rows,
    }
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                        f"_m2_profile_judge_contrast-{stamp}.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("结果写入", path)
    sys.exit(0 if got else 1)


if __name__ == "__main__":
    main()
