-- 达梦 DM8 微服务扩展表；必须在目标 DM8 版本上完成回归验证后再用于生产。
-- 领域表由 enterprise-agent-server 的 DM V1/V2 脚本初始化，扩展表保持与 MySQL 相同的业务约束。
CREATE TABLE IF NOT EXISTS ms_outbox_event (
 event_id VARCHAR(64) PRIMARY KEY,
 event_type VARCHAR(128) NOT NULL,
 aggregate_id VARCHAR(128) NOT NULL,
 tenant_id BIGINT NOT NULL,
 trace_id VARCHAR(128),
 payload CLOB NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 retry_count INT NOT NULL DEFAULT 0,
 last_error VARCHAR(1000),
 published_time TIMESTAMP(3),
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_ms_outbox_pending ON ms_outbox_event(status, create_time);

CREATE TABLE IF NOT EXISTS ms_inbox_event (
 consumer VARCHAR(128) NOT NULL,
 event_id VARCHAR(64) NOT NULL,
 event_type VARCHAR(128) NOT NULL,
 process_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(consumer, event_id)
);

CREATE TABLE IF NOT EXISTS ms_request_dedup (
 request_key VARCHAR(255) PRIMARY KEY,
 request_hash VARCHAR(64) NOT NULL,
 response_json CLOB,
 state VARCHAR(16) NOT NULL DEFAULT 'PROCESSING',
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 expire_time TIMESTAMP(3) NOT NULL
);
CREATE INDEX idx_ms_dedup_expire ON ms_request_dedup(expire_time);

CREATE TABLE IF NOT EXISTS agt_run_event (
 event_id BIGINT PRIMARY KEY,
 run_id BIGINT NOT NULL,
 tenant_id BIGINT NOT NULL,
 seq BIGINT NOT NULL,
 event_type VARCHAR(64) NOT NULL,
 payload CLOB NOT NULL,
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT uk_run_event_seq UNIQUE(run_id, seq)
);
CREATE INDEX idx_run_event_replay ON agt_run_event(run_id, seq);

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
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_quota_reservation_run UNIQUE(tenant_id, run_id)
);
CREATE INDEX idx_quota_reservation_state ON ms_quota_reservation(tenant_id, state, create_time);

CREATE UNIQUE INDEX uk_message_session_seq ON agt_message(session_id, seq);
CREATE UNIQUE INDEX uk_step_run_seq ON agt_step(run_id, seq);

CREATE TABLE IF NOT EXISTS ms_tool_invocation (
 request_key VARCHAR(255) PRIMARY KEY,
 request_hash VARCHAR(64) NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PROCESSING',
 response_json CLOB,
 error_code VARCHAR(64),
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 expire_time TIMESTAMP(3) NOT NULL
);
CREATE INDEX idx_tool_invocation_expire ON ms_tool_invocation(expire_time, state);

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
 update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT uk_dashboard_metric UNIQUE(tenant_id, stat_date, metric_type, dimension_key)
);
CREATE INDEX idx_dashboard_metric_date ON ms_dashboard_metric(tenant_id, stat_date);

CREATE TABLE IF NOT EXISTS ms_webhook_delivery (
 delivery_id BIGINT PRIMARY KEY,
 webhook_id BIGINT NOT NULL,
 tenant_id BIGINT NOT NULL,
 event_id VARCHAR(64) NOT NULL,
 event_type VARCHAR(128) NOT NULL,
 payload CLOB NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 attempts INT NOT NULL DEFAULT 0,
 max_attempts INT NOT NULL DEFAULT 3,
 next_retry_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 lease_until TIMESTAMP(3),
 last_error VARCHAR(1000),
 delivered_time TIMESTAMP(3),
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 CONSTRAINT uk_webhook_delivery UNIQUE(webhook_id, event_id)
);
CREATE INDEX idx_webhook_delivery_due ON ms_webhook_delivery(state, next_retry_time, lease_until);

CREATE UNIQUE INDEX uk_tool_grant_approval ON sys_tool_grant(tenant_id, approval_id);

CREATE TABLE IF NOT EXISTS ms_workflow_retry (
 task_id BIGINT PRIMARY KEY,
 tenant_id BIGINT NOT NULL,
 retry_event_id VARCHAR(64) NOT NULL,
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_workflow_retry_tenant ON ms_workflow_retry(tenant_id, task_id);
