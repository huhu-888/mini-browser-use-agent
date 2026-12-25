# syntax=docker/dockerfile:1.7
# 浏览器 Worker 镜像：Playwright Java + Chromium
# 边界：一容器一浏览器；浏览器版本与 pom.xml 中 playwright.version 必须匹配
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml ./pom.xml
COPY apps/browser-worker/pom.xml ./apps/browser-worker/pom.xml
COPY apps/browser-worker/src ./apps/browser-worker/src

# ---- 为什么这里要挂宿主 Maven 仓库（2026-12-09 实测）----
# com.microsoft.playwright:driver-bundle:1.48.0 是 165MB 的**单文件 jar**，容器内直连
# Maven Central 会在 13MB 处断流（Premature end of Content-Length delimited message body）。
# 所以不靠容器内下载：把宿主的 ~/.m2/repository 当种子灌进 cache 挂载点，命中即不联网。
# 实测结果：整个 maven 阶段 0 次下载。
# 种子为空时（CI / 别人机器没配 M2_REPO）退化成联网下载——能跑通，只是慢，不盖死构建。
#
# ---- 为什么 Chromium 也走 cache 挂载 ----
# 它不在 maven 里，是 playwright CLI 从 azureedge CDN 拉的 165MB；首个 CDN 30s 超时后
# 会自动切 akamai 镜像，实测约 8 分钟。放进 cache 后，改代码重建不用再下一遍。
# 注意：cache 挂载点不落进镜像层，所以装完必须 cp 到 /opt/ms-playwright，供下一阶段 COPY。
RUN --mount=type=bind,from=m2repo,source=.,target=/m2seed,readonly \
    --mount=type=cache,target=/root/.m2/repository \
    --mount=type=cache,target=/pw-browsers \
    if [ -z "$(ls -A /root/.m2/repository 2>/dev/null)" ]; then \
      cp -a /m2seed/. /root/.m2/repository/ \
        || echo "[build] 种子复制失败，退化为联网下载"; \
    fi \
    && mvn -q -f apps/browser-worker/pom.xml -DskipTests package \
    && PLAYWRIGHT_BROWSERS_PATH=/pw-browsers mvn -q -f apps/browser-worker/pom.xml exec:java \
       -Dexec.mainClass=com.microsoft.playwright.CLI \
       -Dexec.args="install chromium" \
    && mkdir -p /opt/ms-playwright \
    && cp -a /pw-browsers/. /opt/ms-playwright/

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/apps/browser-worker/target/browser-worker-0.1.0-SNAPSHOT.jar app.jar
# Chromium 二进制由构建阶段安装后拷入；运行环境只补系统库
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright
COPY --from=build /opt/ms-playwright /ms-playwright

# ---- 为什么系统库不写死单一名字 ----
# eclipse-temurin:17-jre 是**浮动 tag**：2026-12-09 构建时它已经指向 Ubuntu 25.10，
# 那里 libasound2 改名 libasound2t64（libglib2.0-0、libatspi2.0-0 同理），
# 写死旧名的 apt-get 直接 exit 100。这里固定名的先装，改过名的逐个试，
# 哪个名字存在就装哪个，发行版换代不再需要改这个文件。
RUN set -eux; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
      ca-certificates fonts-liberation xdg-utils \
      libatk1.0-0 libatk-bridge2.0-0 libcups2 libdrm2 libgbm1 \
      libgtk-3-0 libnss3 libnspr4 libx11-6 libx11-xcb1 libxcb1 \
      libxcomposite1 libxdamage1 libxext6 libxfixes3 libxi6 \
      libxrandr2 libxtst6 libfontconfig1 libfreetype6 libdbus-1-3 \
      libexpat1 libpango-1.0-0 libcairo2 libxkbcommon0 libxrender1 libxshmfence1; \
    for pkg in libasound2t64 libasound2 libglib2.0-0t64 libglib2.0-0 \
               libatspi2.0-0t64 libatspi2.0-0; do \
      if apt-get install -y --no-install-recommends "$pkg" >/dev/null 2>&1; then \
        echo "[deps] installed $pkg"; \
      fi; \
    done; \
    for fnt in fonts-noto-cjk fonts-wqy-zenhei fonts-arphic-uming; do \
      if apt-get install -y --no-install-recommends "$fnt" >/dev/null 2>&1; then \
        echo "[fonts] installed $fnt"; \
      else \
        echo "[fonts] $fnt unavailable, trying next"; \
      fi; \
    done; \
    fc-cache -f >/dev/null 2>&1 || true; \
    echo "[fonts] CJK available: $(fc-list 2>/dev/null | grep -ci 'cjk\|wqy\|uming' || echo 0)"; \
    rm -rf /var/lib/apt/lists/*

# ---- 为什么必须装中文字体（2026-12-24 实测踩到）----
# 基础镜像里的 20 个字体全是拉丁文，一个中文字都没有。后果不是"不好看"：
# 2026-12-24 让 agent 打开猎聘，页面渲染出来所有汉字都是 □（豆腐块），
# 于是证据截图、回放录像里全是方块，验收时无法判断它到底看见了什么。
# 模型本身不受影响（它读的是 DOM 里的字符串），受影响的**全部是人看的东西**：
# 截图、回放、以及任何未来接多模态模型的场景。
# 装 3 个包名逐个试，理由同上面的 libasound2：浮动 tag 会换发行版，包名会变。

# ---- 为什么必须关掉运行期自动安装浏览器 ----
# Playwright Java 在 Playwright.create() 时若发现 browsers 目录不“完整”，会自己去补装
# 没装的内核。本镜像只装 Chromium，于是它每次建会话都先去下 86.7MB 的 Firefox，
# 首个 CDN 30s 超时后建会话直接失败（server 侧 15s 判 worker-unavailable）。
# 代码里只用 playwright.chromium()，关掉即可，不装的那两个内核本来也用不到。
ENV PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1

EXPOSE 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
