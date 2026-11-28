-- 由 enterprise-agent-server/src/main/resources/db/demo/schema.sql 生成
-- 轨道交通企业级 Agent 平台：H2 演示环境的权威建表脚本。
-- 请先修改本文件，再由 scripts/prepare_migrations.py 生成 MySQL 和达梦 DM8 脚本。
-- 主键由应用层生成 Snowflake ID，因此无需使用 AUTO_INCREMENT/IDENTITY。
-- 租户数据默认必须同时按 tenant_id 和 del_flag=0 查询；跨租户操作必须经过显式授权。
-- create_time/update_time/create_by/del_flag 是通用审计字段，status=1 通常表示启用。
-- LONGTEXT 是跨数据库的大文本类型，生成 MySQL 脚本时会转换为 LONGTEXT。

-- 租户根节点：保存套餐、生命周期、默认预算和联系人信息。
-- tenant_code 全局唯一；used_tokens 仅用于报表持久化，不是运行时原子限流计数器。
CREATE TABLE IF NOT EXISTS sys_tenant (
 tenant_id BIGINT PRIMARY KEY, tenant_code VARCHAR(64) NOT NULL, tenant_name VARCHAR(128) NOT NULL,
 plan_level VARCHAR(32) NOT NULL DEFAULT 'ENTERPRISE', status INT NOT NULL DEFAULT 1, parent_tenant_id BIGINT,
 sla_level VARCHAR(16) NOT NULL DEFAULT 'STANDARD', monthly_token_limit BIGINT NOT NULL DEFAULT 10000000,
 used_tokens BIGINT NOT NULL DEFAULT 0, qps_limit INT NOT NULL DEFAULT 100, concurrent_run_limit INT NOT NULL DEFAULT 200,
 storage_limit_mb BIGINT NOT NULL DEFAULT 102400, alert_threshold INT NOT NULL DEFAULT 80, contact_name VARCHAR(64),
 contact_phone VARCHAR(32), expire_time DATETIME(3), logo VARCHAR(255), description VARCHAR(512),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_tenant_code UNIQUE (tenant_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 租户下的法人组织，多个组织用于支持集团化部署。
-- parent_org_id 形成可选的组织层级，供管理后台和报表使用。
CREATE TABLE IF NOT EXISTS sys_org (
 org_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, org_name VARCHAR(128) NOT NULL, credit_code VARCHAR(64),
 parent_org_id BIGINT, leader_user_id BIGINT, status INT NOT NULL DEFAULT 1, sort_no INT NOT NULL DEFAULT 0,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_org_tenant ON sys_org(tenant_id, status);

-- 部门层级及物化路径，用于“本部门及下级部门”的数据权限判断。
-- dept_path 例如 /3001/3002，可通过前缀匹配高效完成授权和后代查询。
CREATE TABLE IF NOT EXISTS sys_dept (
 dept_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, org_id BIGINT NOT NULL, dept_name VARCHAR(128) NOT NULL,
 parent_id BIGINT, dept_path VARCHAR(512) NOT NULL, dept_level INT NOT NULL DEFAULT 1, sort_no INT NOT NULL DEFAULT 0,
 leader_user_id BIGINT, status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_dept_path ON sys_dept(tenant_id, dept_path);
CREATE INDEX idx_dept_parent ON sys_dept(tenant_id, parent_id);

-- 用户身份、组织归属、账号来源、锁定状态和登录信息。
-- password 保存带编码器前缀的哈希值，严禁持久化或返回明文密码。
CREATE TABLE IF NOT EXISTS sys_user (
 user_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, org_id BIGINT, dept_id BIGINT, username VARCHAR(64) NOT NULL,
 password VARCHAR(255) NOT NULL, display_name VARCHAR(128) NOT NULL, employee_no VARCHAR(64), email VARCHAR(128),
 phone VARCHAR(32), position VARCHAR(64), account_source VARCHAR(32) NOT NULL DEFAULT 'LOCAL', user_type VARCHAR(32) NOT NULL DEFAULT 'EMPLOYEE',
 status INT NOT NULL DEFAULT 1, avatar VARCHAR(255), tags VARCHAR(512), expire_time DATETIME(3),
 login_fail_count INT NOT NULL DEFAULT 0, locked_until DATETIME(3), last_login_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_user_account UNIQUE (tenant_id, username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_user_dept ON sys_user(tenant_id, dept_id, status);

-- 静态或规则驱动的用户组；match_rule 保存动态成员匹配所需的 JSON。
-- 成员关系物化到 sys_group_member，使权限查询保持关系型并可追踪。
CREATE TABLE IF NOT EXISTS sys_user_group (
 group_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, group_name VARCHAR(128) NOT NULL,
 group_type VARCHAR(16) NOT NULL DEFAULT 'STATIC', match_rule LONGTEXT, description VARCHAR(512), status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 用户与用户组的关联表，并记录成员来源是手动添加还是规则匹配。
-- 复合索引用于加速租户范围内的用户组成员查询。
CREATE TABLE IF NOT EXISTS sys_group_member (
 id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, group_id BIGINT NOT NULL, user_id BIGINT NOT NULL,
 join_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), source VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_group_member ON sys_group_member(tenant_id, group_id);

-- 命名角色，包含默认数据可见范围和系统/内置/自定义分类。
-- 功能权限通过 sys_role_perm 单独分配，避免与数据权限耦合。
CREATE TABLE IF NOT EXISTS sys_role (
 role_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, role_code VARCHAR(64) NOT NULL, role_name VARCHAR(128) NOT NULL,
 role_type VARCHAR(32) NOT NULL DEFAULT 'CUSTOM', description VARCHAR(512), data_scope_default VARCHAR(32) NOT NULL DEFAULT 'SELF',
 status INT NOT NULL DEFAULT 1, create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_role_code UNIQUE (tenant_id, role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 用户角色授权，支持临时提权的过期时间。
-- 唯一约束防止同一租户、用户和角色出现重复授权。
CREATE TABLE IF NOT EXISTS sys_user_role (
 id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, user_id BIGINT NOT NULL, role_id BIGINT NOT NULL,
 grant_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), expire_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_user_role UNIQUE (tenant_id, user_id, role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 全局权限字典，覆盖菜单、按钮和 API 能力。
-- tenant_id=0 表示平台共享权限定义，可复制到各租户的角色授权中。
CREATE TABLE IF NOT EXISTS sys_perm (
 perm_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, perm_code VARCHAR(128) NOT NULL,
 perm_name VARCHAR(128) NOT NULL, module VARCHAR(64) NOT NULL, type VARCHAR(16) NOT NULL DEFAULT 'API', parent_id BIGINT,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_perm_code UNIQUE (perm_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- PermissionService 使用的角色与权限多对多映射。
-- 写入必须经过授权流程；审计员角色按设计不获得任何写能力。
CREATE TABLE IF NOT EXISTS sys_role_perm (
 id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, role_id BIGINT NOT NULL, perm_id BIGINT NOT NULL,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_role_perm UNIQUE (role_id, perm_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 角色级数据范围：租户、组织、部门及下级、用户组或本人。
-- scope_value 根据范围类型保存租户 ID、部门路径、用户组 ID 或用户 ID。
CREATE TABLE IF NOT EXISTS sys_data_scope (
 scope_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, role_id BIGINT NOT NULL,
 scope_type VARCHAR(32) NOT NULL, scope_value VARCHAR(512),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 租户、组织、用户三级配额配置及报表计数器。
-- 当前运行时限流在进程内执行；生产环境必须改用 Redis 原子计数器或 Lua 脚本。
CREATE TABLE IF NOT EXISTS sys_tenant_quota (
 quota_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, org_id BIGINT, user_id BIGINT, scope_level VARCHAR(16) NOT NULL,
 monthly_token_limit BIGINT NOT NULL DEFAULT 1000000, used_tokens BIGINT NOT NULL DEFAULT 0,
 qps_limit INT NOT NULL DEFAULT 20, concurrent_run_limit INT NOT NULL DEFAULT 10, storage_limit_mb BIGINT NOT NULL DEFAULT 10240,
 alert_threshold INT NOT NULL DEFAULT 80, exceed_policy VARCHAR(32) NOT NULL DEFAULT 'BLOCK', status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 访问授权等受控业务变更的审批请求聚合。
-- biz_type/biz_ref 定位受保护资源，state 记录从 PENDING 到终态的流转。
CREATE TABLE IF NOT EXISTS sys_approval (
 approval_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, biz_type VARCHAR(32) NOT NULL, biz_ref VARCHAR(128),
 applicant_id BIGINT NOT NULL, target_id VARCHAR(128), reason VARCHAR(1024), state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 priority VARCHAR(16) NOT NULL DEFAULT 'NORMAL', expire_time DATETIME(3), finish_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_approval_state ON sys_approval(tenant_id, state);
-- 顺序审批节点历史，包含审批人、决定、意见和处理时间。
-- 节点化保存使多级审批可回放、可审计，且不会覆盖历史决定。
CREATE TABLE IF NOT EXISTS sys_approval_node (
 node_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, approval_id BIGINT NOT NULL, seq INT NOT NULL DEFAULT 1,
 approver_id BIGINT NOT NULL, action VARCHAR(16), comment VARCHAR(1024), action_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 用户级工具授权，可设置为临时授权并关联审批单。
-- ToolService 在每次受控调用前检查授权状态和有效期。
CREATE TABLE IF NOT EXISTS sys_tool_grant (
 grant_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, user_id BIGINT NOT NULL, tool_code VARCHAR(128) NOT NULL,
 grant_type VARCHAR(16) NOT NULL DEFAULT 'TEMP', start_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 expire_time DATETIME(3), approval_id BIGINT, status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_tool_grant ON sys_tool_grant(tenant_id, user_id, tool_code, status);

-- 数据导出的不可篡改证据，包含水印、来源 IP 和数据密级。
-- 即使导出文件稍后才下载，执行导出时也必须先写入本记录。
CREATE TABLE IF NOT EXISTS sys_export_log (
 log_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, user_id BIGINT NOT NULL, resource_type VARCHAR(32) NOT NULL,
 resource_id VARCHAR(128), watermark_no VARCHAR(128), file_name VARCHAR(255), ip VARCHAR(64), data_level VARCHAR(16) NOT NULL DEFAULT 'INTERNAL',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 按租户、组织、应用和模型汇总的月度账单，包含 Token 与附加成本。
-- 金额使用 DECIMAL，避免浮点计算产生舍入误差。
CREATE TABLE IF NOT EXISTS sys_bill (
 bill_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, org_id BIGINT, app_id BIGINT, model_code VARCHAR(128),
 stat_month VARCHAR(16) NOT NULL, prompt_tokens BIGINT NOT NULL DEFAULT 0, completion_tokens BIGINT NOT NULL DEFAULT 0,
 retrieval_cost DECIMAL(18,4) NOT NULL DEFAULT 0, tool_cost DECIMAL(18,4) NOT NULL DEFAULT 0,
 amount DECIMAL(18,4) NOT NULL DEFAULT 0, status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_bill_month ON sys_bill(tenant_id, stat_month);
-- 配置变更记录，包含变更前后快照、审批关联和目标环境。
-- 快照支持回滚、职责分离和变更审计。
CREATE TABLE IF NOT EXISTS sys_change_record (
 change_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, change_type VARCHAR(32) NOT NULL, biz_ref VARCHAR(128),
 title VARCHAR(255), before_snapshot LONGTEXT, after_snapshot LONGTEXT, approval_id BIGINT, operator_id BIGINT,
 risk_level VARCHAR(16) NOT NULL DEFAULT 'LOW', state VARCHAR(24) NOT NULL DEFAULT 'DRAFT', environment VARCHAR(16) NOT NULL DEFAULT 'PROD',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 出站事件集成配置，包含签名密钥和投递计数。
-- 生产投递应异步重试并签名；接口返回时必须掩码密钥。
CREATE TABLE IF NOT EXISTS sys_webhook (
 webhook_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, name VARCHAR(128) NOT NULL, url VARCHAR(1024) NOT NULL,
 events VARCHAR(1024) NOT NULL, secret VARCHAR(255), status INT NOT NULL DEFAULT 1, retry_count INT NOT NULL DEFAULT 3,
 success_count INT NOT NULL DEFAULT 0, failed_count INT NOT NULL DEFAULT 0, last_delivery_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- OAuth2 客户端凭据注册及允许的 scope。
-- client_secret 属于敏感凭据，生产环境落库前必须哈希或加密。
CREATE TABLE IF NOT EXISTS sys_oauth_client (
 client_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, client_name VARCHAR(128) NOT NULL, client_code VARCHAR(64) NOT NULL,
 client_secret VARCHAR(255) NOT NULL, grant_types VARCHAR(255) NOT NULL DEFAULT 'client_credentials',
 scopes VARCHAR(1024), redirect_uri VARCHAR(1024), status INT NOT NULL DEFAULT 1, last_used_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_oauth_client UNIQUE (tenant_id, client_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 租户字典值，用于受控界面选项，避免把标签硬编码在前端。
-- dict_type 负责分组，sort_no 保证稳定的展示顺序。
CREATE TABLE IF NOT EXISTS sys_dict (
 dict_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, dict_type VARCHAR(64) NOT NULL, dict_label VARCHAR(128) NOT NULL,
 dict_value VARCHAR(128) NOT NULL, sort_no INT NOT NULL DEFAULT 0, status INT NOT NULL DEFAULT 1, remark VARCHAR(512),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 文档、运行记录、消息等资源的保留、归档和销毁策略。
-- next_run_time 与 affected_count 用于调度观测和合规举证。
CREATE TABLE IF NOT EXISTS sys_lifecycle_policy (
 policy_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, resource_type VARCHAR(32) NOT NULL, retention_days INT NOT NULL,
 archive_after_days INT, action VARCHAR(32) NOT NULL DEFAULT 'ARCHIVE', status INT NOT NULL DEFAULT 1,
 last_run_time DATETIME(3), next_run_time DATETIME(3), affected_count BIGINT NOT NULL DEFAULT 0,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 容灾计划，包含场景、RPO/RTO 目标、策略和最近演练结果。
-- 演示环境的演练仅模拟流程；真实切换需要基础设施预案和备份。
CREATE TABLE IF NOT EXISTS sys_dr_plan (
 plan_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, name VARCHAR(128) NOT NULL, scenario VARCHAR(64) NOT NULL,
 target_rpo_minutes INT NOT NULL DEFAULT 1, target_rto_minutes INT NOT NULL DEFAULT 15, strategy LONGTEXT,
 status VARCHAR(24) NOT NULL DEFAULT 'READY', last_drill_time DATETIME(3), drill_result VARCHAR(32),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 合规控制项、要求、证据、负责人、截止日期和整改跟踪。
-- 基线版本使用文本保存证据；规模化后应迁移到受保护的对象存储。
CREATE TABLE IF NOT EXISTS sys_compliance_item (
 item_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, control_code VARCHAR(64) NOT NULL, control_name VARCHAR(255) NOT NULL,
 category VARCHAR(64), requirement LONGTEXT, evidence LONGTEXT, status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
 risk_level VARCHAR(16) NOT NULL DEFAULT 'MEDIUM', owner_id BIGINT, due_date DATETIME(3), remediation LONGTEXT,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 仅追加的审计事件，通过 prev_hash/cur_hash 形成防篡改链。
-- 校验时必须按稳定顺序逐条重算规范化载荷的哈希。
CREATE TABLE IF NOT EXISTS agt_audit_log (
 log_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, user_id BIGINT NOT NULL, action VARCHAR(64) NOT NULL,
 resource_type VARCHAR(32) NOT NULL, resource_id VARCHAR(128), detail LONGTEXT, source VARCHAR(32) NOT NULL DEFAULT 'web',
 ip VARCHAR(64), user_agent VARCHAR(512), prev_hash VARCHAR(64) NOT NULL, cur_hash VARCHAR(64) NOT NULL,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_audit_user ON agt_audit_log(tenant_id, user_id, create_time);
CREATE INDEX idx_audit_action ON agt_audit_log(action, create_time);
-- 内容风控规则，包含正则/模式、动作、优先级、范围和命中计数。
-- 规则在模型生成前后执行；受保护内容校验失败时应拒绝放行。
CREATE TABLE IF NOT EXISTS agt_risk_rule (
 rule_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, rule_type VARCHAR(16) NOT NULL, rule_name VARCHAR(128) NOT NULL,
 pattern LONGTEXT NOT NULL, action VARCHAR(16) NOT NULL DEFAULT 'BLOCK', priority INT NOT NULL DEFAULT 100,
 scope VARCHAR(32) NOT NULL DEFAULT 'TENANT', status INT NOT NULL DEFAULT 1, hit_count BIGINT NOT NULL DEFAULT 0,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 关联运行记录和用户的风控命中证据，并记录复核与申诉状态。
-- 仅保存排查所需的最小内容片段，且必须脱敏。
CREATE TABLE IF NOT EXISTS agt_risk_hit (
 hit_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, rule_id BIGINT NOT NULL, run_id BIGINT, user_id BIGINT,
 direction VARCHAR(16) NOT NULL, content_snippet LONGTEXT, action VARCHAR(16) NOT NULL, appeal_state VARCHAR(16) NOT NULL DEFAULT 'NONE',
 reviewer_id BIGINT, review_comment VARCHAR(1024),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Agent 定义及运行预算：Prompt、模型、知识、记忆、迭代、Token 和超时。
-- status=0 表示草稿；发布时生成不可变的 agt_app_version 快照。
CREATE TABLE IF NOT EXISTS agt_app (
 app_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, app_code VARCHAR(64) NOT NULL, app_name VARCHAR(128) NOT NULL,
 app_type VARCHAR(32) NOT NULL DEFAULT 'ASSISTANT', icon VARCHAR(64) NOT NULL DEFAULT 'ChatDotRound', category VARCHAR(64),
 description VARCHAR(1024), welcome_message VARCHAR(1024), system_prompt LONGTEXT, prompt_version_id BIGINT,
 model_config_id BIGINT, kb_dataset_ids VARCHAR(1024), memory_policy VARCHAR(16) NOT NULL DEFAULT 'SHORT',
 memory_window INT NOT NULL DEFAULT 10, max_iterations INT NOT NULL DEFAULT 6, token_budget INT NOT NULL DEFAULT 8000,
 timeout_ms INT NOT NULL DEFAULT 60000, concurrency_limit INT NOT NULL DEFAULT 50, temperature DECIMAL(4,2) NOT NULL DEFAULT 0.70,
 max_tokens INT NOT NULL DEFAULT 2048, status INT NOT NULL DEFAULT 0, published_version INT NOT NULL DEFAULT 0,
 config_json LONGTEXT, create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_app_code UNIQUE (tenant_id, app_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_app_status ON agt_app(tenant_id, status);
-- 已发布 Agent 的不可变快照，用于确定性执行和版本回滚。
-- app_id/version_no 唯一，snapshot 保存完整生效配置。
CREATE TABLE IF NOT EXISTS agt_app_version (
 version_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, app_id BIGINT NOT NULL, version_no INT NOT NULL,
 snapshot LONGTEXT NOT NULL, change_note VARCHAR(1024), operator_id BIGINT NOT NULL,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_app_version UNIQUE (app_id, version_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 可复用 Prompt 模板目录；模板用于组织草稿，不直接参与运行。
-- 运行时引用不可变 Prompt 版本，而不是可修改的模板正文。
CREATE TABLE IF NOT EXISTS agt_prompt_template (
 template_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, template_code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL,
 category VARCHAR(64), description VARCHAR(512), content LONGTEXT NOT NULL, variables LONGTEXT, status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_prompt_template UNIQUE (tenant_id, template_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 带 DRAFT/PUBLISHED 生命周期和 Token 估算的 Prompt 版本。
-- 生产 Agent 只能绑定已发布版本。
CREATE TABLE IF NOT EXISTS agt_prompt_version (
 version_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, template_id BIGINT NOT NULL, version_no VARCHAR(32) NOT NULL,
 content LONGTEXT NOT NULL, change_note VARCHAR(1024), state VARCHAR(16) NOT NULL DEFAULT 'DRAFT', token_estimate INT NOT NULL DEFAULT 0,
 published_time DATETIME(3), create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_prompt_version UNIQUE (template_id, version_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 可复用的安全、角色、质量或少样本 Prompt 组件。
-- usage_count 仅作统计；执行前必须先把组件渲染进具体版本。
CREATE TABLE IF NOT EXISTS agt_prompt_fragment (
 fragment_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, fragment_code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL,
 fragment_type VARCHAR(32) NOT NULL DEFAULT 'ROLE', content LONGTEXT NOT NULL, usage_count INT NOT NULL DEFAULT 0, status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- Prompt A/B 实验元数据，包含流量比例、评分和获胜版本。
-- 基线版本记录实验结果，尚未接入运行时流量分配。
CREATE TABLE IF NOT EXISTS agt_prompt_abtest (
 experiment_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, name VARCHAR(128) NOT NULL, app_id BIGINT NOT NULL,
 variant_a BIGINT NOT NULL, variant_b BIGINT NOT NULL, traffic_ratio INT NOT NULL DEFAULT 50, state VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
 metric VARCHAR(64) NOT NULL DEFAULT 'satisfaction', sample_count INT NOT NULL DEFAULT 0, variant_a_score DECIMAL(8,4),
 variant_b_score DECIMAL(8,4), winner VARCHAR(16), start_time DATETIME(3), end_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- MCP 服务注册表，保存端点、传输方式、认证和健康信息。
-- 服务发现不代表已审批；每个暴露的工具仍须独立治理。
CREATE TABLE IF NOT EXISTS agt_mcp_server (
 server_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, server_name VARCHAR(128) NOT NULL, server_code VARCHAR(64) NOT NULL,
 endpoint_url VARCHAR(1024) NOT NULL, protocol VARCHAR(32) NOT NULL DEFAULT 'HTTP_SSE', auth_type VARCHAR(32) NOT NULL DEFAULT 'NONE',
 health_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN', last_heartbeat DATETIME(3), tool_count INT NOT NULL DEFAULT 0,
 status INT NOT NULL DEFAULT 1, description VARCHAR(512),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_server_code UNIQUE (tenant_id, server_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 受控工具定义，包含 JSON Schema、超时、权限、限流和熔断状态。
-- 基线中 tool_code 全局唯一；tenant_id 仍必须用于数据隔离。
CREATE TABLE IF NOT EXISTS agt_tool (
 tool_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, tool_code VARCHAR(128) NOT NULL, tool_name VARCHAR(128) NOT NULL,
 server_id BIGINT, method_name VARCHAR(128), description VARCHAR(1024), schema_json LONGTEXT NOT NULL DEFAULT '{}',
 timeout_ms INT NOT NULL DEFAULT 10000, idempotent_flag INT NOT NULL DEFAULT 1, permission_code VARCHAR(128) NOT NULL,
 rate_limit_qps INT NOT NULL DEFAULT 10, risk_level VARCHAR(16) NOT NULL DEFAULT 'READ', status VARCHAR(24) NOT NULL DEFAULT 'APPROVED',
 health_status VARCHAR(16) NOT NULL DEFAULT 'HEALTHY', fail_count INT NOT NULL DEFAULT 0, circuit_state VARCHAR(16) NOT NULL DEFAULT 'CLOSED',
 invoke_count BIGINT NOT NULL DEFAULT 0, avg_cost_ms INT NOT NULL DEFAULT 0, version VARCHAR(32) NOT NULL DEFAULT '1.0.0',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_tool_code UNIQUE (tool_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- Agent 与工具的显式绑定及展示顺序。
-- enabled=0 仅从可执行目录移除工具，不删除治理历史。
CREATE TABLE IF NOT EXISTS agt_app_tool (
 id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, app_id BIGINT NOT NULL, tool_id BIGINT NOT NULL,
 sort_no INT NOT NULL DEFAULT 0, enabled INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_app_tool UNIQUE (app_id, tool_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 不可变工具执行轨迹，包含输入输出快照、耗时、重试和 trace ID。
-- 敏感参数和结果在落库及控制台回放前都必须脱敏。
CREATE TABLE IF NOT EXISTS agt_tool_invoke_log (
 log_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, run_id BIGINT, app_id BIGINT, user_id BIGINT, tool_code VARCHAR(128) NOT NULL,
 input_json LONGTEXT, output_json LONGTEXT, status VARCHAR(16) NOT NULL, cost_ms INT NOT NULL DEFAULT 0, retry_count INT NOT NULL DEFAULT 0,
 idempotency_key VARCHAR(255), error_code VARCHAR(64), trace_id VARCHAR(64),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_tool_log_run ON agt_tool_invoke_log(run_id, create_time);

-- 按租户、应用和用户隔离的会话，包含渠道及可选设备上下文。
-- last_active_time 用于过期判断和最近会话排序。
CREATE TABLE IF NOT EXISTS agt_session (
 session_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, app_id BIGINT NOT NULL, user_id BIGINT NOT NULL,
 title VARCHAR(255) NOT NULL DEFAULT 'New conversation', msg_count INT NOT NULL DEFAULT 0, status INT NOT NULL DEFAULT 1,
 channel VARCHAR(32) NOT NULL DEFAULT 'WEB', device_context LONGTEXT, last_active_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 expire_time DATETIME(3), create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_session_user ON agt_session(tenant_id, user_id, last_active_time);
-- 有序会话消息，包含角色、正文、引用、反馈和可选运行记录关联。
-- session_id/seq 保证确定性的回放顺序。
CREATE TABLE IF NOT EXISTS agt_message (
 msg_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, session_id BIGINT NOT NULL, run_id BIGINT,
 role VARCHAR(16) NOT NULL, content LONGTEXT NOT NULL, content_type VARCHAR(32) NOT NULL DEFAULT 'TEXT',
 token_count INT NOT NULL DEFAULT 0, seq INT NOT NULL DEFAULT 1, citations LONGTEXT, feedback INT NOT NULL DEFAULT 0,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_message_session ON agt_message(session_id, seq);
-- Agent 执行聚合，包含状态、迭代、Token、耗时、错误和模型信息。
-- parent_run_id 可表示嵌套或子运行；trace_id 串联 API、模型和工具日志。
CREATE TABLE IF NOT EXISTS agt_run (
 run_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, app_id BIGINT NOT NULL, session_id BIGINT, user_id BIGINT NOT NULL,
 parent_run_id BIGINT, run_type VARCHAR(16) NOT NULL DEFAULT 'SYNC', input_text LONGTEXT, output_text LONGTEXT,
 state VARCHAR(24) NOT NULL DEFAULT 'INIT', iterations INT NOT NULL DEFAULT 0, prompt_tokens INT NOT NULL DEFAULT 0,
 completion_tokens INT NOT NULL DEFAULT 0, cost_ms INT NOT NULL DEFAULT 0, error_code VARCHAR(64), error_msg VARCHAR(512),
 trace_id VARCHAR(64), model_code VARCHAR(128), start_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), end_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_run_session ON agt_run(session_id, start_time);
CREATE INDEX idx_run_state ON agt_run(state, start_time);
-- 单次运行中检索、工具、模型调用和收尾阶段的执行检查点。
-- 输入输出快照支持续跑和排障，但必须配套保留与脱敏策略。
CREATE TABLE IF NOT EXISTS agt_step (
 step_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, run_id BIGINT NOT NULL, seq INT NOT NULL,
 step_type VARCHAR(24) NOT NULL, input_snapshot LONGTEXT, output_snapshot LONGTEXT, status VARCHAR(16) NOT NULL DEFAULT 'OK',
 cost_ms INT NOT NULL DEFAULT 0, create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_step_run ON agt_step(run_id, seq);
-- 长耗时批量任务，包含条目计数、进度、载荷和终态。
-- 知识解析使用该任务 ID 支持轮询、暂停、恢复和取消。
CREATE TABLE IF NOT EXISTS agt_workflow_task (
 task_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, task_type VARCHAR(32) NOT NULL, biz_ref VARCHAR(128),
 total_items INT NOT NULL DEFAULT 0, done_items INT NOT NULL DEFAULT 0, failed_items INT NOT NULL DEFAULT 0,
 state VARCHAR(24) NOT NULL DEFAULT 'INIT', progress INT NOT NULL DEFAULT 0, payload LONGTEXT, result_path VARCHAR(1024),
 operator_id BIGINT, start_time DATETIME(3), end_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 持久化用户记忆，包含类型、重要度、来源运行、命中次数和过期时间。
-- 当前“语义召回”实际为词法匹配；vector_id 预留给未来的向量实现。
CREATE TABLE IF NOT EXISTS agt_memory (
 memory_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, user_id BIGINT NOT NULL, app_id BIGINT,
 memory_type VARCHAR(16) NOT NULL DEFAULT 'FACT', content LONGTEXT NOT NULL, vector_id VARCHAR(128),
 importance DECIMAL(3,2) NOT NULL DEFAULT 0.50, source_run_id BIGINT, hit_count INT NOT NULL DEFAULT 0,
 last_hit_time DATETIME(3), expire_time DATETIME(3), status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_memory_user ON agt_memory(tenant_id, user_id, memory_type);

-- 知识集合配置：可见性、向量模型、切分、Top-K 和融合权重。
-- 生产环境 vector_collection 指向向量库；基线使用关系表块和词法评分。
CREATE TABLE IF NOT EXISTS kb_dataset (
 dataset_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, dataset_code VARCHAR(64) NOT NULL, name VARCHAR(128) NOT NULL,
 description VARCHAR(1024), visibility VARCHAR(32) NOT NULL DEFAULT 'TENANT', embedding_model VARCHAR(128) NOT NULL DEFAULT 'bge-m3',
 chunk_strategy VARCHAR(32) NOT NULL DEFAULT 'PARENT_CHILD', chunk_size INT NOT NULL DEFAULT 300,
 overlap INT NOT NULL DEFAULT 50, top_k INT NOT NULL DEFAULT 5, threshold DECIMAL(5,4) NOT NULL DEFAULT 0.3000,
 hybrid_weight DECIMAL(4,2) NOT NULL DEFAULT 0.70, vector_collection VARCHAR(128), version INT NOT NULL DEFAULT 1,
 status INT NOT NULL DEFAULT 1, doc_count INT NOT NULL DEFAULT 0, chunk_count BIGINT NOT NULL DEFAULT 0,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_dataset_code UNIQUE (tenant_id, dataset_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 上传文档元数据、解析状态、校验和、密级、保留策略和存储路径。
-- task_id 关联异步解析任务；可运行基线使用 local_path 保存文件。
CREATE TABLE IF NOT EXISTS kb_document (
 doc_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, dataset_id BIGINT NOT NULL, task_id BIGINT, file_name VARCHAR(255) NOT NULL,
 file_type VARCHAR(32), file_size BIGINT NOT NULL DEFAULT 0, minio_path VARCHAR(1024), local_path VARCHAR(1024),
 parse_status VARCHAR(24) NOT NULL DEFAULT 'PENDING', parse_msg VARCHAR(1024), chunk_count INT NOT NULL DEFAULT 0,
 version INT NOT NULL DEFAULT 1, hash_md5 VARCHAR(64), data_level VARCHAR(16) NOT NULL DEFAULT 'INTERNAL',
 review_status VARCHAR(24) NOT NULL DEFAULT 'APPROVED', expire_time DATETIME(3), archive_status VARCHAR(24) NOT NULL DEFAULT 'HOT',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_doc_hash UNIQUE (dataset_id, hash_md5)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_doc_dataset ON kb_document(dataset_id, parse_status);
CREATE INDEX idx_doc_task ON kb_document(task_id, parse_status);
-- 可检索文本块，包含可选父子关系、页码/章节元数据和向量引用。
-- 即使文本块有效，只要父文档为机密级，也必须排除检索。
CREATE TABLE IF NOT EXISTS kb_chunk (
 chunk_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, doc_id BIGINT NOT NULL, dataset_id BIGINT NOT NULL,
 parent_chunk_id BIGINT, content LONGTEXT NOT NULL, token_count INT NOT NULL DEFAULT 0, vector_id VARCHAR(128),
 meta_json LONGTEXT, page_no INT, section VARCHAR(255), status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_chunk_doc ON kb_chunk(doc_id, parent_chunk_id);
-- 知识归档或销毁证据，包含目标、原因、路径和操作人。
-- 归档操作必须支持幂等且可审计。
CREATE TABLE IF NOT EXISTS kb_archive_log (
 archive_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, resource_type VARCHAR(32) NOT NULL, resource_id BIGINT NOT NULL,
 action VARCHAR(32) NOT NULL, reason VARCHAR(1024), archive_path VARCHAR(1024), operator_id BIGINT,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 模型提供方端点、上下文/价格/并发限制及持久化健康状态。
-- api_key_ref 是环境变量或密钥引用，严禁保存 Provider 明文密钥。
CREATE TABLE IF NOT EXISTS agt_model_config (
 model_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, model_code VARCHAR(128) NOT NULL, model_name VARCHAR(128) NOT NULL,
 provider VARCHAR(64) NOT NULL, base_url VARCHAR(1024), model_version VARCHAR(64), model_type VARCHAR(32) NOT NULL DEFAULT 'CHAT',
 context_window INT NOT NULL DEFAULT 128000, input_price DECIMAL(12,6) NOT NULL DEFAULT 0, output_price DECIMAL(12,6) NOT NULL DEFAULT 0,
 max_concurrency INT NOT NULL DEFAULT 50, health_status VARCHAR(16) NOT NULL DEFAULT 'HEALTHY', status INT NOT NULL DEFAULT 1,
 api_key_ref VARCHAR(255), description VARCHAR(512),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0,
 CONSTRAINT uk_model_code UNIQUE (model_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 按任务类型路由模型，包含主模型、备模型和成本/延迟/质量权重。
-- 基线采用确定性降级；生产评分可接入 Provider 实时指标。
CREATE TABLE IF NOT EXISTS agt_model_route (
 route_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, route_name VARCHAR(128) NOT NULL, task_type VARCHAR(64) NOT NULL,
 tenant_level VARCHAR(32), position_level VARCHAR(64), primary_model_id BIGINT NOT NULL, fallback_model_ids VARCHAR(1024),
 cost_weight INT NOT NULL DEFAULT 30, latency_weight INT NOT NULL DEFAULT 40, quality_weight INT NOT NULL DEFAULT 30,
 status INT NOT NULL DEFAULT 1, hit_count BIGINT NOT NULL DEFAULT 0,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 单次运行/模型的 Token 与成本事实，用于配额、账单和仪表盘。
-- stat_date 预计算为 YYYY-MM-DD，便于日聚合走索引。
CREATE TABLE IF NOT EXISTS agt_token_usage (
 usage_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, app_id BIGINT, org_id BIGINT, run_id BIGINT, user_id BIGINT,
 model_code VARCHAR(128) NOT NULL, prompt_tokens INT NOT NULL DEFAULT 0, completion_tokens INT NOT NULL DEFAULT 0,
 retrieval_cost DECIMAL(18,4) NOT NULL DEFAULT 0, tool_cost DECIMAL(18,4) NOT NULL DEFAULT 0,
 cost_amount DECIMAL(18,4) NOT NULL DEFAULT 0, stat_date VARCHAR(16) NOT NULL,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE INDEX idx_usage_date ON agt_token_usage(tenant_id, stat_date);

-- 评测输入，包含期望答案/工具、评分规则、标签和数据集分组。
-- 期望输出必须版本化，确保回归结果可解释。
CREATE TABLE IF NOT EXISTS agt_eval_case (
 case_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, dataset_name VARCHAR(128) NOT NULL DEFAULT 'default',
 category VARCHAR(64), question LONGTEXT NOT NULL, expected_answer LONGTEXT, expected_tools LONGTEXT, rubric LONGTEXT,
 tags VARCHAR(512), source VARCHAR(32) NOT NULL DEFAULT 'MANUAL', status INT NOT NULL DEFAULT 1,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 异步评测批次，包含进度、汇总评分、成本和基线关联。
-- 状态按 CREATED -> RUNNING -> SUCCESS/FAILED 流转；单 case 失败保留在结果表。
CREATE TABLE IF NOT EXISTS agt_eval_run (
 eval_run_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, name VARCHAR(128) NOT NULL, app_id BIGINT NOT NULL,
 prompt_version_id BIGINT, model_code VARCHAR(128), state VARCHAR(24) NOT NULL DEFAULT 'CREATED', total_cases INT NOT NULL DEFAULT 0,
 done_cases INT NOT NULL DEFAULT 0, avg_score DECIMAL(8,4), accuracy DECIMAL(8,4), tool_accuracy DECIMAL(8,4),
 avg_latency_ms INT NOT NULL DEFAULT 0, total_cost DECIMAL(18,4) NOT NULL DEFAULT 0, baseline_run_id BIGINT,
 start_time DATETIME(3), end_time DATETIME(3),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- 单 case 评测输出，包含规则/裁判/最终评分、人工标签和失败原因。
-- 基线中 judge_score 仅为兼容字段，不代表独立 LLM 裁判评分。
CREATE TABLE IF NOT EXISTS agt_eval_result (
 result_id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, eval_run_id BIGINT NOT NULL, case_id BIGINT NOT NULL,
 actual_answer LONGTEXT, actual_tools LONGTEXT, rule_score DECIMAL(8,4), judge_score DECIMAL(8,4), final_score DECIMAL(8,4),
 passed INT NOT NULL DEFAULT 0, latency_ms INT NOT NULL DEFAULT 0, cost_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
 human_label VARCHAR(32), human_comment VARCHAR(1024), failure_reason VARCHAR(512),
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 create_by BIGINT NOT NULL DEFAULT 0, del_flag INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
