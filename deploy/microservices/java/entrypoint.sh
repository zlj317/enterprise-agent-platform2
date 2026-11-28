#!/bin/sh
set -eu
# SkyWalking Agent 默认关闭；设置 ENABLE_SKYWALKING=true 时才注入 JVM 参数。
if [ "${ENABLE_SKYWALKING:-false}" = "true" ]; then
  JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -javaagent:/opt/skywalking/agent/skywalking-agent.jar -Dskywalking.agent.service_name=${SW_AGENT_NAME:-enterprise-agent-service} -Dskywalking.collector.backend_service=${SW_COLLECTOR_BACKEND_SERVICE:-skywalking-oap:11800}"
  export JAVA_TOOL_OPTIONS
fi
# 使用 exec 让 Java 成为容器主进程，正确接收停止信号并转发退出码。
exec java -jar /app/app.jar
