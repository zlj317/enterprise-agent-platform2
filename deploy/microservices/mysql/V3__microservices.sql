-- 微服务独立数据库扩展表；领域表由 enterprise-agent-server 的 MySQL V1/V2 脚本初始化。
-- 所有服务共享同一数据库，但必须遵守一表一写入域，不能跨域直接更新业务表。
CREATE TABLE IF NOT EXISTS ms_outbox_event (
 event_id VARCHAR(64) PRIMARY KEY,
 event_type VARCHAR(128) NOT NULL,
 aggregate_id VARCHAR(128) NOT NULL,
 tenant_id BIGINT NOT NULL,
 trace_id VARCHAR(128),
 payload LONGTEXT NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 retry_count INT NOT NULL DEFAULT 0,
 last_error VARCHAR(1000),
 published_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_ms_outbox_pending ON ms_outbox_event(status, create_time);

-- 同一事件被不同领域消费时分别记录 Inbox，确保至少一次投递下只生效一次。
CREATE TABLE IF NOT EXISTS ms_inbox_event (
 consumer VARCHAR(128) NOT NULL,
 event_id VARCHAR(64) NOT NULL,
 event_type VARCHAR(128) NOT NULL,
 process_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(consumer, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 写接口幂等记录保存请求哈希和首次响应，防止重试产生重复副作用。
CREATE TABLE IF NOT EXISTS ms_request_dedup (
 request_key VARCHAR(255) PRIMARY KEY,
 request_hash VARCHAR(64) NOT NULL,
 response_json LONGTEXT,
 state VARCHAR(16) NOT NULL DEFAULT 'PROCESSING',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 expire_time DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_ms_dedup_expire ON ms_request_dedup(expire_time);

-- Agent 运行事件按 run_id + seq 严格排序，支持 SSE 续收和持久化回放。
CREATE TABLE IF NOT EXISTS agt_run_event (
 event_id BIGINT PRIMARY KEY,
 run_id BIGINT NOT NULL,
 tenant_id BIGINT NOT NULL,
 seq BIGINT NOT NULL,
 event_type VARCHAR(64) NOT NULL,
 payload LONGTEXT NOT NULL,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 CONSTRAINT uk_run_event_seq UNIQUE(run_id, seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_run_event_replay ON agt_run_event(run_id, seq);

-- 配额预占与租户配额行锁配合，防止并发运行超卖；同一租户的 run_id 只能预占一次。
CREATE TABLE IF NOT EXISTS ms_quota_reservation (
 reservation_id BIGINT PRIMARY KEY,
 tenant_id BIGINT NOT NULL,
 app_id BIGINT NOT NULL,
 run_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 estimated_tokens BIGINT NOT NULL,
 prompt_tokens BIGINT NOT NULL DEFAULT 0,
 completion_tokens BIGINT NOT NULL DEFAULT 0,
 cost_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
 model_code VARCHAR(128),
 state VARCHAR(16) NOT NULL,
 reason VARCHAR(500),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_quota_reservation_run UNIQUE(tenant_id, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_quota_reservation_state ON ms_quota_reservation(tenant_id, state, create_time);

-- 消息和步骤序号唯一约束把并发分配冲突暴露为可重试错误。
CREATE UNIQUE INDEX uk_message_session_seq ON agt_message(session_id, seq);
CREATE UNIQUE INDEX uk_step_run_seq ON agt_step(run_id, seq);

-- MCP 工具执行幂等：COMPLETED 返回首次输出，PROCESSING 拒绝并发重复，FAILED 允许安全重试。
CREATE TABLE IF NOT EXISTS ms_tool_invocation (
 request_key VARCHAR(255) PRIMARY KEY,
 request_hash VARCHAR(64) NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PROCESSING',
 response_json LONGTEXT,
 error_code VARCHAR(64),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 expire_time DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_tool_invocation_expire ON ms_tool_invocation(expire_time, state);

-- 调度服务消费事件生成看板聚合读模型，业务看台不再跨领域拼接 SQL。
CREATE TABLE IF NOT EXISTS ms_dashboard_metric (
 metric_id BIGINT PRIMARY KEY,
 tenant_id BIGINT NOT NULL,
 stat_date VARCHAR(16) NOT NULL,
 metric_type VARCHAR(64) NOT NULL,
 dimension_key VARCHAR(128) NOT NULL DEFAULT '',
 run_count BIGINT NOT NULL DEFAULT 0,
 success_count BIGINT NOT NULL DEFAULT 0,
 failed_count BIGINT NOT NULL DEFAULT 0,
 item_count BIGINT NOT NULL DEFAULT 0,
 token_count BIGINT NOT NULL DEFAULT 0,
 cost_amount DECIMAL(18,6) NOT NULL DEFAULT 0,
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 CONSTRAINT uk_dashboard_metric UNIQUE(tenant_id, stat_date, metric_type, dimension_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_dashboard_metric_date ON ms_dashboard_metric(tenant_id, stat_date);

-- Webhook 投递事实表配合短期租约和指数退避，防止多实例重复发送。
CREATE TABLE IF NOT EXISTS ms_webhook_delivery (
 delivery_id BIGINT PRIMARY KEY,
 webhook_id BIGINT NOT NULL,
 tenant_id BIGINT NOT NULL,
 event_id VARCHAR(64) NOT NULL,
 event_type VARCHAR(128) NOT NULL,
 payload LONGTEXT NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 attempts INT NOT NULL DEFAULT 0,
 max_attempts INT NOT NULL DEFAULT 3,
 next_retry_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 lease_until DATETIME(3),
 last_error VARCHAR(1000),
 delivered_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 CONSTRAINT uk_webhook_delivery UNIQUE(webhook_id, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_webhook_delivery_due ON ms_webhook_delivery(state, next_retry_time, lease_until);

-- 微服务 Compose 中 Python 边车服务名为 enterprise-rag-python，避免误指向 Java RAG 服务。
-- 同时兼容历史版本已写入的边车地址，保证既有数据库执行升级脚本后能迁移到最终命名。
UPDATE agt_mcp_server
SET endpoint_url = 'http://enterprise-rag-python:8000/mcp'
WHERE server_code = 'RAG_PARSER' AND endpoint_url IN (
    'http://rag-service:8000/mcp',
    'http://rag-sidecar:8000/mcp',
    'http://railway-agent-rag-sidecar:8000/mcp',
    'http://enterprise-agent-rag-python:8000/mcp'
);

-- 审批单与临时工具授权一对一，防止跨服务事件重投产生重复授权。
CREATE UNIQUE INDEX uk_tool_grant_approval ON sys_tool_grant(tenant_id, approval_id);

-- 调度服务记录工作流重试代次，旧文档回执不能覆盖新任务状态。
CREATE TABLE IF NOT EXISTS ms_workflow_retry (
 task_id BIGINT PRIMARY KEY,
 tenant_id BIGINT NOT NULL,
 retry_event_id VARCHAR(64) NOT NULL,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_workflow_retry_tenant ON ms_workflow_retry(tenant_id, task_id);
