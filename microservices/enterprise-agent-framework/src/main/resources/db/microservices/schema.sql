-- 微服务扩展表：Outbox、Inbox、持久化幂等和运行事件均由服务-common 统一初始化。
-- event_id 全局唯一；消费者以 consumer + event_id 建立复合主键实现至少一次投递下的幂等处理。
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
CREATE INDEX IF NOT EXISTS idx_ms_outbox_pending ON ms_outbox_event(status, create_time);

-- 同一事件被不同服务消费时分别记录 Inbox，避免一个服务的处理结果影响另一个服务。
CREATE TABLE IF NOT EXISTS ms_inbox_event (
 consumer VARCHAR(128) NOT NULL,
 event_id VARCHAR(64) NOT NULL,
 event_type VARCHAR(128) NOT NULL,
 process_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(consumer, event_id)
);

-- 写接口幂等记录保存请求哈希和原始响应，重试时返回首次结果而不重复产生副作用。
CREATE TABLE IF NOT EXISTS ms_request_dedup (
 request_key VARCHAR(255) PRIMARY KEY,
 request_hash VARCHAR(64) NOT NULL,
 response_json CLOB,
 state VARCHAR(16) NOT NULL DEFAULT 'PROCESSING',
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 expire_time TIMESTAMP(3) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ms_dedup_expire ON ms_request_dedup(expire_time);

-- Agent 运行事件按 run_id + seq 严格排序，支持 Last-Event-ID 续收和持久化回放。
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
CREATE INDEX IF NOT EXISTS idx_run_event_replay ON agt_run_event(run_id, seq);

-- 配额预占与租户配额行锁配合，避免并发运行在月度预算内超卖。
-- 同一租户的 run_id 只能有一条预占记录，重试请求据此返回首次结果。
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
CREATE INDEX IF NOT EXISTS idx_quota_reservation_state ON ms_quota_reservation(tenant_id, state, create_time);

-- 消息和步骤序号由各写入域维护；唯一索引把并发分配冲突暴露为可重试错误。
CREATE UNIQUE INDEX IF NOT EXISTS uk_message_session_seq ON agt_message(session_id, seq);
CREATE UNIQUE INDEX IF NOT EXISTS uk_step_run_seq ON agt_step(run_id, seq);

-- MCP 工具执行幂等：请求键包含租户、用户、运行、应用、工具和规范化参数哈希。
-- COMPLETED 记录直接返回首次输出；PROCESSING 拒绝并发重复；FAILED 允许后续安全重试。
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
CREATE INDEX IF NOT EXISTS idx_tool_invocation_expire ON ms_tool_invocation(expire_time, state);

-- 调度服务的事件聚合读模型；唯一键保证同一租户、日期、指标和维度只累加一次。
-- 运行、配额和审批事件通过 Inbox 幂等消费后写入本表，看板不再跨六个领域拼 SQL。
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
CREATE INDEX IF NOT EXISTS idx_dashboard_metric_date ON ms_dashboard_metric(tenant_id, stat_date);

-- Webhook 投递事实表；webhook_id + event_id 唯一，避免事件重投造成重复通知。
-- PROCESSING 状态配合短期租约防止多实例同时发送；失败按指数退避进入 RETRY。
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
CREATE INDEX IF NOT EXISTS idx_webhook_delivery_due ON ms_webhook_delivery(state, next_retry_time, lease_until);

-- 审批单与临时工具授权一对一，防止跨服务事件重投产生重复授权。
CREATE UNIQUE INDEX IF NOT EXISTS uk_tool_grant_approval ON sys_tool_grant(tenant_id, approval_id);

-- 调度服务记录当前工作流重试代次；文档完成事件必须携带相同代次，旧解析结果不会覆盖新任务状态。
CREATE TABLE IF NOT EXISTS ms_workflow_retry (
 task_id BIGINT PRIMARY KEY,
 tenant_id BIGINT NOT NULL,
 retry_event_id VARCHAR(64) NOT NULL,
 create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
 update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_workflow_retry_tenant ON ms_workflow_retry(tenant_id, task_id);
