#!/bin/sh
set -eu
# 所有领域事件共用单一主题，通过 eventType tag 分流；四个队列提供基础并发能力。
# 官方镜像工作目录已经包含 mqadmin；显式 ROCKETMQ_HOME 时使用版本化目录。
if [ -n "${ROCKETMQ_HOME:-}" ]; then
  MQADMIN="${ROCKETMQ_HOME}/bin/mqadmin"
else
  MQADMIN="mqadmin"
fi
sh "${MQADMIN}" updateTopic \
  -n "${ROCKETMQ_NAMESRV:-rocketmq-namesrv:9876}" \
  -c "${ROCKETMQ_CLUSTER:-enterprise-agent-cluster}" \
  -t enterprise-agent-events
  -r 4 \
  -w 4
