# 浏览器 Worker 镜像：Playwright Java + Chromium
#
# 边界：一容器一浏览器；浏览器版本与 pom.xml 中 playwright.version 必须匹配。
#
# 这一层的构建成本比 server 高一个数量级：除了 Maven 依赖，还要下一个 Chromium
# （约 170MB）。所以这里挂**两个** cache mount：
#   - /root/.m2                          依赖，第二次构建十几秒
#   - /root/.cache/ms-playwright         浏览器包，第二次构建不用重下
#
# 一个坑：**cache mount 的内容对后续 stage 不可见**，所以不能把浏览器直接装进 cache
# 目录然后 `COPY --from=build /root/.cache/ms-playwright`——那样拷贝出来是空的，
# 报错会是一句莫名其妙的 "/root/.cache/ms-playwright: not found"，看起来像 install 失败。
# 正确做法是在**同一个 RUN 里**装完再从 cache 目录拷进普通层（/ms-playwright），
# 这样既享受缓存，又能被 COPY 出来。
#
# 不写 `# syntax=docker/dockerfile:1`：理由同 server/Dockerfile 顶部注释。

FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

COPY pom.xml ./pom.xml
COPY apps/browser-worker/pom.xml ./apps/browser-worker/pom.xml
RUN --mount=type=cache,target=/root/.m2 \
    mvn -q -B -f apps/browser-worker/pom.xml -DskipTests dependency:go-offline

COPY apps/browser-worker/src ./apps/browser-worker/src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -q -B -f apps/browser-worker/pom.xml -DskipTests package

# 单独一层装浏览器：装进 cache 目录（享受缓存），再拷到 /ms-playwright（可被 COPY）。
# 两个阶段分开，改 Java 源码时这一层直接命中缓存，不会重下 170MB。
RUN --mount=type=cache,target=/root/.m2 \
    --mount=type=cache,target=/root/.cache/ms-playwright \
    mvn -q -B -f apps/browser-worker/pom.xml exec:java \
       -Dexec.mainClass=com.microsoft.playwright.CLI \
       -Dexec.args="install chromium" \
 && mkdir -p /ms-playwright \
 && cp -a /root/.cache/ms-playwright/. /ms-playwright/

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/apps/browser-worker/target/browser-worker-0.1.0-SNAPSHOT.jar app.jar
# Chromium 二进制由构建阶段安装后拷入；运行环境只补系统库
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright
COPY --from=build /ms-playwright /ms-playwright

# 这串库不是"看着加一点"，是 Chromium 在 debian 上启动的硬依赖。少一个就是
# "error while loading shared libraries: libXXX.so.N"，而这行错误要到容器真的
# 起来、真的去 launch 浏览器时才出现——构建阶段完全不会报错。
#
# libxkbcommon0 / libxshmfence1 / libxrender1 / libxcursor1 是后补的四个：
# 它们**可能**被 libgtk-3-0 传递带进来，但"可能"不足以作为依据——不同 base 镜像
# 的依赖解析结果不一样，Week2 换 base 时这种传递依赖随时会消失。
# 显式写出来，代价是几 MB，收益是这个错误再也不会出现。
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates fonts-liberation fonts-unifont libasound2 libatk-bridge2.0-0 \
    libatk1.0-0 libcups2 libdrm2 libgbm1 libgtk-3-0 libnss3 libnspr4 \
    libx11-6 libx11-xcb1 libxcb1 libxcomposite1 libxdamage1 \
    libxext6 libxfixes3 libxi6 libxkbcommon0 libxrandr2 libxrender1 \
    libxcursor1 libxshmfence1 libxtst6 \
    libfontconfig1 libfreetype6 libdbus-1-3 libexpat1 \
    libpango-1.0-0 libcairo2 xdg-utils \
    && rm -rf /var/lib/apt/lists/*

EXPOSE 8081

# 一容器一浏览器，Playwright 的 shared memory 需求靠 compose 的 shm_size 满足（已设 2gb）。
# 启动参数里的 --no-sandbox / --disable-dev-shm-usage 在 BrowserSessionService 里给，不在这里。
ENTRYPOINT ["java", "-jar", "app.jar"]
