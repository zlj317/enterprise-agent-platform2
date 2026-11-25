# 构建阶段解析并测试依赖，然后打包可执行的 Spring Boot JAR。
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /build
# 在复制频繁变更的源码前缓存依赖解析结果。
COPY pom.xml .
RUN mvn -B -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -B -DskipTests package

# 运行阶段仅包含 JRE 和应用产物，不包含 Maven 或源码。
FROM eclipse-temurin:17-jre
# 让 JVM 按容器资源比例使用堆内存，同时为元空间和本地内存开销预留空间。
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
WORKDIR /app
# 使用固定非 root 用户运行，并预先创建可写的上传目录。
RUN useradd --create-home --uid 10001 appuser && mkdir -p /app/data/uploads && chown -R appuser:appuser /app
COPY --from=build /build/target/enterprise-agent-platform-1.0.0.jar app.jar
# 启动 Java 前放弃 root 权限；8080 是内部 HTTP 与 SSE 端口。
USER appuser
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s CMD wget -qO- http://127.0.0.1:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "app.jar"]
