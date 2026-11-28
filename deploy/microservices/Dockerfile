# 所有 Java 微服务共用构建模板；Compose 通过构建参数选择模块和可执行 JAR。
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /build
# enterprise-agent-framework 构建时会从单体资源目录复制领域 SQL，不引用任何单体 Java 包。
COPY pom.xml ./
COPY microservices ./microservices
COPY enterprise-agent-server/src/main/resources/db/demo ./enterprise-agent-server/src/main/resources/db/demo
ARG SERVICE_MODULE
ARG SERVICE_JAR
RUN mvn -B -q -f microservices/pom.xml -pl "${SERVICE_MODULE}" -am -DskipTests package \
    && test -f "microservices/${SERVICE_MODULE}/target/${SERVICE_JAR}"

# 运行镜像只保留 JRE、Agent 和启动脚本；健康检查使用轻量 wget。
FROM eclipse-temurin:17-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends wget \
    && rm -rf /var/lib/apt/lists/*
# SkyWalking 11.1.0 Java Agent 由官方 Apache 归档提供，运行时通过开关启用。
ADD https://archive.apache.org/dist/skywalking/11.1.0/apache-skywalking-apm-11.1.0-bin.tar.gz /tmp/skywalking.tar.gz
RUN mkdir -p /opt/skywalking \
    && tar -xzf /tmp/skywalking.tar.gz -C /opt/skywalking --strip-components=1 \
    && rm /tmp/skywalking.tar.gz
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
WORKDIR /app
COPY deploy/microservices/java/entrypoint.sh /opt/enterprise-agent/entrypoint.sh
RUN chmod 755 /opt/enterprise-agent/entrypoint.sh \
    && useradd --create-home --uid 10001 appuser \
    && mkdir -p /app/data/rag /app/logs \
    && chown -R appuser:appuser /app
ARG SERVICE_MODULE
ARG SERVICE_JAR
COPY --from=build /build/microservices/${SERVICE_MODULE}/target/${SERVICE_JAR} app.jar
USER appuser
ARG SERVER_PORT=18080
ENV SERVER_PORT=${SERVER_PORT}
EXPOSE ${SERVER_PORT}
HEALTHCHECK --interval=20s --timeout=5s --start-period=45s --retries=12 CMD wget -qO- "http://127.0.0.1:${SERVER_PORT}/actuator/health" || exit 1
ENTRYPOINT ["/opt/enterprise-agent/entrypoint.sh"]
