# server 镜像：编译用 JDK 17，运行用 JRE 17，减小体积
#
# 关于 `--mount=type=cache,target=/root/.m2`：
# 没有它的时候，每一次构建都要把整棵 Spring Boot 依赖树从 Maven Central 重新拉一遍。
# 实测冷缓存首次构建光 `mvn package` 一步就跑了 25 分钟以上还没结束——而这笔开销
# 每次改一行 Java 都要再付一遍，改一个 Controller 等半小时，Week1 根本推不动。
# 挂上之后依赖落在 BuildKit 的缓存里（**不进镜像、不占镜像体积**），第二次构建这一步
# 通常十几秒。这不是优化，是把构建从"不可用"变成"可用"。
#
# 这里刻意**不写** `# syntax=docker/dockerfile:1`：BuildKit 内置的 dockerfile 前端
# 本来就支持 RUN --mount，加那一行反而会再去 Docker Hub 拉一个 frontend 镜像——
# 而本项目所在网络拉公共镜像本来就不稳（MinIO 镜像就是这么拉不下来的）。

FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

# 先把两个 pom 单独拷进来、先只下依赖：这样改 Java 源码时，依赖层仍然命中缓存
COPY pom.xml ./pom.xml
COPY apps/server/pom.xml ./apps/server/pom.xml
RUN --mount=type=cache,target=/root/.m2 \
    mvn -q -B -f apps/server/pom.xml -DskipTests dependency:go-offline

COPY apps/server/src ./apps/server/src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -q -B -f apps/server/pom.xml -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/apps/server/target/server-0.1.0-SNAPSHOT.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
