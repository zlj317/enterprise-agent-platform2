# Enterprise Agent 平台

面向职业教育与轨道交通仿真实训场景的多租户 Agent 平台。业务人员可以通过配置方式搭建实训助教、故障诊断和考培评测 Agent，并由平台统一提供 Prompt 工程、MCP 工具治理、RAG 知识检索、长期记忆、模型路由、评测、可观测和企业治理能力。

本仓库同时交付**单体版**和**微服务版**。两套系统保留同一业务语义和对外 API 契约，但拥有独立的构建入口、运行时进程、端口、数据库和容器项目；可以单独部署，也可以同时运行。

## 双系统架构

![Enterprise Agent 双系统架构](docs/images/architecture.svg)

## 功能地图

![Enterprise Agent 功能地图](docs/images/capabilities.svg)

## 两种交付形态

| 对比项 | 单体版 | 微服务版 |
|---|---|---|
| 前端 | `enterprise-vue` | `microservices-vue` |
| 后端入口 | `enterprise-agent-server` | `enterprise-agent-gateway` |
| 运行单元 | 1 个 Spring Boot 进程 + 1 个 Python RAG 边车 | 9 个 Java 进程 + 1 个 Python RAG 边车，共 10 个运行单元 |
| 业务边界 | 模块化单体，保留原 Java 业务包 | 8 个领域服务，按唯一写入域拆分 |
| 本地演示数据库 | H2 内存库 | 每个服务独立 H2 内存库 |
| Compose 数据库 | H2 内存库 + 上传命名卷 | MySQL 8.4 + Redis 8 + Nacos + RocketMQ + MinIO |
| 可观测 | traceId、审计链、Actuator、日志 | 在单体能力基础上增加 SkyWalking、Prometheus、Grafana |
| 前端端口 | `5173` | `5174` |
| API 端口 | `8080`，可通过 `SERVER_PORT` 或 `MONOLITH_PORT` 覆盖 | 网关 `18080` |
| Compose 文件 | `docker-compose.yml` | `docker-compose.microservices.yml` |
| 适用场景 | 快速演示、学习、小型独立部署 | 领域扩展、独立伸缩、生产中间件联调 |

> `enterprise-agent-contract` 与 `enterprise-agent-framework` 是共享构建模块，不是独立运行进程。Python 边车只承担无状态 RAG/MCP 旁路能力，不注册为独立业务域。

## 命名规范

所有正式模块使用根目录中的 `enterprise` 作为产品前缀，不再使用 `railway-agent-*`。Java 后端统一采用 `enterprise-agent-<领域>` 三段式结构；前端突出 Vue 框架，使用更短的两段式名称。

| 层级 | 正式名称 | 说明 |
|---|---|---|
| 产品显示名 | `Enterprise Agent` | 文档与界面统一名称 |
| 根聚合工程 | `enterprise-agent-workspace` | 一次构建单体与微服务 Reactor |
| 微服务父/BOM | `enterprise-agent-dependencies` | 统一 Spring Cloud、Nacos、RocketMQ、MinIO 版本 |
| 单体服务 | `enterprise-agent-server` | 独立构建与部署 |
| 公共契约 | `enterprise-agent-contract` | `CallContext`、领域事件、统一响应等 |
| 自研框架 | `enterprise-agent-framework` | JDBC、幂等、Outbox、Inbox、内部调用等 |
| 网关 | `enterprise-agent-gateway` | 对外路由、限流、身份上下文 |
| 身份域 | `enterprise-agent-iam` | 登录、租户、组织权限、审批 |
| Agent 核心域 | `enterprise-agent-core` | 应用、会话、运行、记忆、Prompt、评测 |
| 工具域 | `enterprise-agent-mcp` | MCP 注册、Schema、授权、工具调用 |
| 知识域 | `enterprise-agent-rag` | 文档、分块、检索、引用、对象存储 |
| 模型域 | `enterprise-agent-llm` | 模型池、路由、流式契约、Token 用量 |
| 审计域 | `enterprise-agent-audit` | 审计哈希链、风控、脱敏、合规 |
| 配额域 | `enterprise-agent-quota` | 配额预占、结算、账单、聚合投影 |
| 调度域 | `enterprise-agent-scheduler` | 工作流、生命周期、Webhook、看板投影 |
| Python 边车 | `enterprise-rag-python` | 明确体现 Python 与 RAG |
| 单体前端 | `enterprise-vue` | Vue 3 管理控制台 |
| 微服务前端 | `microservices-vue` | 复用单体前端组件，独立代理网关 |

命名契约同时覆盖 Maven 目录、`artifactId`、JAR 文件名、Spring `spring.application.name`、Nacos 服务名与 dataId、Compose 服务名、`lb://` 路由、Prometheus target、SkyWalking 服务名、本地进程名和前端包名。

Java 业务包继续使用 `com.railway.agent.*`；铁路业务数据标识如 `railway-local`、`rail.fault.query` 保持不变。`MODEL_GATEWAY_URL`、`MODEL_URI` 等环境变量暂保留兼容名。第三方中间件服务名不强制添加产品前缀。

## 功能概览

| 能力域 | 已实现能力 |
|---|---|
| 身份与权限 | 多租户登录、不透明 Bearer Token、BCrypt、登录失败锁定、演示 SSO、OAuth2 客户端凭据、功能权限与租户数据边界 |
| Agent 应用 | 应用草稿、发布、不可变版本快照、回滚、会话、消息、反馈、同步执行与 SSE 阶段事件流 |
| Agent 运行时 | 有界工具循环、Token 预算、超时控制、风控检查、配额预占、工具授权、执行轨迹、幂等写入 |
| Prompt 工程 | 模板、片段、版本、变量编译、缺失变量提示、发布与 A/B 实验 |
| 工具与 MCP | MCP 服务与工具目录、工具授权、审批、Schema 参数校验、受控调用、调用日志与幂等控制 |
| RAG 知识库 | PDF、Word、Excel 和文本上传、异步解析、分块、词法检索、Python 重排序、引用恢复、签名预览、归档 |
| 工作流 | 文档批量处理、暂停、恢复、取消、进度持久化、失败项记录、重试与代次隔离 |
| 长期记忆 | 用户画像、事实、偏好和摘要记忆，词法召回、重要度、过期与清除 |
| 模型网关 | 模型供应商目录、容量与定价、主备路由元数据、连接测试、健康状态与用量记录 |
| 评测中心 | 评测集、异步评测运行、规则评分、基线对比、人工复核、CSV 导出 |
| 企业治理 | 配额、用量、账单、审批、审计哈希链、风控、生命周期、灾备演练、Webhook、合规与变更记录 |
| 运维与后台 | 工作台指标、运行与工具轨迹、Actuator、OpenAPI、部署拓扑、通用资源管理后台 |
| 双语界面 | 中文、英文即时切换，刷新后保持语言选择 |

所有状态流转和授权最终由后端执行。前端权限只控制菜单与按钮显隐，不能替代服务端校验。

## 微服务边界与一致性

- `enterprise-agent-core` 是唯一 Agent 编排主控，其他领域通过内部只读接口或事件协作。
- 共享数据库，但一张表只有一个写入域；跨域查询不直接 JOIN 其他域业务表。
- 强一致操作留在单服务本地事务；跨域写采用 Outbox、Inbox、幂等和补偿，保证最终一致。
- 审批状态归 IAM，工具授权归 MCP；工作流任务归调度域，RAG 不直接写任务表。
- `agt_token_usage` 明细唯一归 LLM 域，配额域只维护配额、预占、账单和聚合投影。
- Prompt 与评测内聚 Agent Core；看板由调度域消费事件生成聚合读模型。
- 统一 `CallContext` 贯穿 HTTP、内部调用、线程池、RocketMQ、SSE 和 Python 边车。
- 对外保留 `/api/v1`；异步运行、取消和回放使用 `/api/v2`。

## 技术栈

### 公共技术栈

- JDK 17、Maven 3.9+
- Spring Boot 4.2.0、Spring Security 7、Spring JDBC、Jackson 3、Bean Validation
- H2 内存演示库、MySQL 8.4、达梦 DM8 兼容 Profile
- Python 3.12、FastAPI、Pydantic v2、Uvicorn
- Vue 3.5、Vite 6、TypeScript 5.7、Pinia、Vue Router、Element Plus、ECharts、MarkdownIt、Vue I18n
- Docker Compose、Nginx、多阶段 Docker 构建

### 微服务技术栈

- Spring Cloud Gateway 2026.0.0、Spring Cloud 2026.0.0、Spring Cloud Alibaba 2025.0.0.0
- Nacos 3.3.0、Redis 8、RocketMQ 5.5.0、MinIO
- SkyWalking 11.1.0、BanyanDB 0.11.0、Prometheus 3.5.0、Grafana 12.0.2
- OpenFeign、RestClient、JDK HttpClient、WebClient
- JUnit 6.1.3、Mockito、Spring Boot Test

## 目录结构

```text
.
├── enterprise-agent-server/                         # 单体 Spring Boot 服务
│   ├── src/main/java/com/railway/agent/             # 保留单体 Java 业务包
│   ├── src/main/resources/                          # demo / mysql / dm 配置与 SQL
│   └── src/test/java/                               # 单体单元与接口测试
├── enterprise-vue/                                  # 单体 Vue 3 前端
├── microservices-vue/                               # 微服务 Vue 3 前端
├── enterprise-rag-python/                           # Python RAG/MCP 边车
├── microservices/
│   ├── enterprise-agent-contract/                   # 公共契约
│   ├── enterprise-agent-framework/                  # 共享基础设施
│   ├── enterprise-agent-gateway/                    # 网关
│   ├── enterprise-agent-iam/                        # 身份与审批
│   ├── enterprise-agent-core/                       # Agent 编排主控
│   ├── enterprise-agent-mcp/                        # 工具治理
│   ├── enterprise-agent-rag/                        # 知识工程
│   ├── enterprise-agent-llm/                        # 模型与用量
│   ├── enterprise-agent-audit/                      # 审计与风控
│   ├── enterprise-agent-quota/                      # 配额与账单
│   └── enterprise-agent-scheduler/                  # 调度与投影
├── deploy/microservices/                            # Nacos、RocketMQ、MinIO、监控配置
├── shared/                                          # 双前端共享语言包
├── scripts/
│   ├── local_runtime.py                             # 本地双系统进程管理
│   ├── test_local_runtime.py                        # 本地运行时回归测试
│   ├── smoke_test.py                                # 单体 HTTP 冒烟
│   ├── smoke_test_microservices.py                  # 微服务 HTTP 冒烟
│   └── prepare_migrations.py                        # 生成 MySQL / DM8 SQL
├── docs/
│   ├── Agent平台架构与数据库设计文档.md
│   ├── 双语微服务化改造计划.md
│   ├── 实施进度与待办功能清单.md
│   └── images/
├── docker-compose.yml
├── docker-compose.microservices.yml
└── pom.xml
```

## 快速启动

### 方式一：本地同时运行双系统

适合不需要 Docker 和外部中间件的开发验证。脚本使用已经构建的 JAR 与 Vite 开发服务器，默认采用 H2 demo 数据。

前置要求：

- JDK 17+
- Maven 3.9+
- Node.js 20+，推荐 22 或 24
- pnpm 10+
- Python 3.11+，推荐 3.12

#### 1. 安装依赖并构建

```powershell
mvn clean verify
pnpm --dir enterprise-vue install --frozen-lockfile
pnpm --dir microservices-vue install --frozen-lockfile
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r enterprise-rag-python/requirements.txt
```

#### 2. 启动 13 个本地进程

```powershell
.\.venv\Scripts\python.exe scripts/local_runtime.py start
```

默认启动：

- 单体后端 1 个、Python 边车 1 个、微服务 Java 进程 9 个、Vue 前端 2 个，共 13 个进程。
- 单体 API 默认 `8080`；微服务网关默认 `18080`；Python 边车默认 `18000`。
- 两个前端分别使用 `5173` 与 `5174`，严格固定端口。

如果本机 `8080` 已被其他项目占用，可在 PowerShell 中覆盖单体端口：

```powershell
$env:MONOLITH_PORT="8081"
.\.venv\Scripts\python.exe scripts/local_runtime.py start
```

Linux/macOS 等价写法：

```bash
MONOLITH_PORT=8081 .venv/bin/python scripts/local_runtime.py start
```

#### 3. 查看状态与停止

```powershell
.\.venv\Scripts\python.exe scripts/local_runtime.py status
.\.venv\Scripts\python.exe scripts/local_runtime.py stop
```

所有日志与 PID 状态保存在被 Git 忽略的 `.runtime/`。停止脚本只操作状态文件中且已验证创建时间身份的 PID，不扫描或终止其他 Java/Node 进程。

本地访问地址：

| 系统 | 地址 |
|---|---|
| 单体前端 | <http://127.0.0.1:5173> |
| 单体 API | <http://127.0.0.1:8080>，端口覆盖后为 `8081` |
| 微服务前端 | <http://127.0.0.1:5174> |
| 微服务网关 | <http://127.0.0.1:18080> |
| Python 边车 | <http://127.0.0.1:18000/health> |

### 方式二：单体版 Docker Compose

```powershell
docker compose up --build -d
docker compose ps
docker compose logs -f enterprise-agent-server
docker compose logs -f enterprise-rag-python
docker compose logs -f enterprise-vue
```

访问：

| 服务 | 地址 |
|---|---|
| 管理控制台 | <http://localhost:5173> |
| 后端 API | <http://localhost:8080> |
| Swagger UI | <http://localhost:8080/swagger-ui.html> |
| OpenAPI 规范 | <http://localhost:8080/v3/api-docs> |
| 后端健康检查 | <http://localhost:8080/actuator/health> |

单体 Compose 使用内存 H2 数据库，上传文件保存在 `enterprise-agent-uploads` 命名卷中。`docker compose down` 默认保留卷；`down -v` 会删除卷。

### 方式三：微服务版 Docker Compose

微服务 Compose 使用独立项目名 `enterprise-agent-microservices`，与单体版的端口、数据库、卷和容器项目完全隔离。

建议为 Docker 分配至少 16 GB 可用内存。首次构建会分别编译 9 个 Java 服务，耗时较长。

```powershell
docker compose -f docker-compose.microservices.yml up --build -d
docker compose -f docker-compose.microservices.yml ps
docker compose -f docker-compose.microservices.yml logs -f enterprise-agent-gateway
docker compose -f docker-compose.microservices.yml logs -f enterprise-agent-core
docker compose -f docker-compose.microservices.yml down
```

主要访问地址：

| 服务 | 默认地址 |
|---|---|
| 微服务前端 | <http://localhost:5174> |
| API 网关 | <http://localhost:18080> |
| Nacos 控制台 | <http://localhost:18848/nacos> |
| MySQL | `localhost:13306` |
| Redis | `localhost:16379` |
| MinIO API | <http://localhost:19000> |
| MinIO 控制台 | <http://localhost:19001> |
| RocketMQ NameServer | `localhost:19876` |
| SkyWalking UI | <http://localhost:18081> |
| SkyWalking OAP gRPC | `localhost:11800` |
| Prometheus | <http://localhost:19090> |
| Grafana | <http://localhost:13000> |
| Python RAG 边车 | <http://localhost:18000/health> |

> Compose 中的数据库密码、Redis 密码、MinIO 密码、服务签名密钥和 Grafana 密码均带有演示默认值，仅用于本地评估。生产部署必须全部替换，并限制中间件端口的外部访问。当前 Nacos 为关闭认证的单机模式，RocketMQ 为单 Broker 异步刷盘，不应直接作为生产高可用配置。

## 微服务运行单元

| 服务 | 职责 | 本地/Compose 端口 |
|---|---|---|
| `enterprise-agent-gateway` | 对外路由、限流、请求上下文、错误映射 | `18080` |
| `enterprise-agent-iam` | 登录、租户组织权限、审批、服务身份内省 | `18101` |
| `enterprise-agent-core` | Agent 编排、会话、运行、Prompt、记忆、评测 | `18102` |
| `enterprise-agent-mcp` | 工具注册、Schema、授权、受控调用 | `18103` |
| `enterprise-agent-rag` | 文档、分块、检索、引用、MinIO 与 Python 旁路 | `18104` |
| `enterprise-agent-llm` | 模型池、路由降级、流式契约、Token 用量 | `18105` |
| `enterprise-agent-audit` | 审计哈希链、风控、脱敏、水印、合规 | `18106` |
| `enterprise-agent-quota` | 配额预占、结算、释放、Redis 计数、账单 | `18107` |
| `enterprise-agent-scheduler` | 工作流、生命周期、Webhook、看板聚合、补偿 | `18108` |
| `enterprise-rag-python` | 无状态文档处理与重排序旁路 | 本地 `18000`，单体 Compose 内部 `8000` |

## 演示账号

以下账号仅用于本地演示，**不得初始化到生产环境**。

| 租户 ID | 用户名 | 密码 | 角色 |
|---|---|---|---|
| 1001 | `admin` | `Admin@123` | 超级管理员 |
| 1001 | `teacher` | `Teacher@123` | 组织管理员、Agent 开发者 |
| 1001 | `student` | `Student@123` | 业务用户 |
| 1001 | `auditor` | `Audit@123` | 只读审计员 |
| 1001 | `ops` | `Ops@123` | 运维管理员 |
| 1001 | `finance` | `Finance@123` | 财务运营 |
| 1002 | `supplier` | `Supplier@123` | 供应商用户 |

登录页也提供固定演示 SSO 代码。该功能不是生产 OIDC 联邦认证，仅用于验证不同角色的界面和权限边界。

## 数据库与存储

### H2 演示环境

- 单体启动时自动执行 `enterprise-agent-server/src/main/resources/db/demo/schema.sql` 和 `data.sql`。
- 本地微服务每个进程使用独立 H2 内存库，避免共享本地演示状态。
- 上传文件默认保存在 `./data/uploads`；Compose 使用命名卷持久化上传文件。

### MySQL 8.4

单体标准结构源文件是 `db/demo/schema.sql`。修改结构后重新生成迁移脚本：

```powershell
python scripts/prepare_migrations.py
```

生成文件：

- `enterprise-agent-server/src/main/resources/db/migration/mysql/V1__init.sql`
- `enterprise-agent-server/src/main/resources/db/migration/mysql/V2__demo_data.sql`

微服务 Compose 额外执行 `deploy/microservices/mysql/V3__microservices.sql`，并设置 `SPRING_SQL_INIT_MODE=never`，由 MySQL 入口统一初始化，避免应用启动时重复执行 H2 SQL。

单体 MySQL Profile 示例：

```powershell
$env:SPRING_PROFILES_ACTIVE="mysql"
$env:DB_URL="jdbc:mysql://localhost:3306/enterprise_agent_server?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
$env:DB_USERNAME="your_database_user"
$env:DB_PASSWORD="your_database_password"
mvn -f enterprise-agent-server/pom.xml spring-boot:run
```

### 达梦 DM8

```powershell
$env:SPRING_PROFILES_ACTIVE="dm"
$env:DM_URL="jdbc:dm://localhost:5236/ENTERPRISE_AGENT_SERVER"
$env:DM_USERNAME="your_dm_user"
$env:DM_PASSWORD="your_dm_password"
mvn -f enterprise-agent-server/pom.xml -Pdm-driver spring-boot:run
```

DM8 脚本属于兼容性基线，发布前必须针对实际 DM8 版本完成建表、索引、字符集、时间类型和事务回归。

### MinIO 与 Redis

- 微服务 Compose 默认将 RAG 文档写入 MinIO 私有桶 `rag-documents`，本地目录作为可选降级模式。
- MinIO 镜像由 `deploy/microservices/minio/Dockerfile` 从固定官方源码 release 构建，避免依赖已停止公开分发的第三方镜像。
- Redis 保存会话、限流窗口、幂等和临时计数，并启用 AOF 持久化。
- 本地 H2 演示运行时不需要 Redis、Nacos、RocketMQ 或 MinIO。

## 中间件版本与下载入口

Compose 固定以下版本，便于复现构建和审计。手工安装时应优先选择与 Compose 相同的版本。

| 中间件 | 固定版本 | Compose 镜像/构建 | 官方入口 |
|---|---|---|---|
| MySQL | 8.4 | `mysql:8.4` | [MySQL 8.4 下载](https://dev.mysql.com/downloads/mysql/8.4.html) |
| Redis | 8 | `redis:8-alpine` | [Redis 下载](https://redis.io/downloads/) |
| Nacos | 3.3.0 | `nacos/nacos-server:v3.3.0` | [Nacos 3.3.0 Release](https://github.com/alibaba/nacos/releases/tag/3.3.0) |
| RocketMQ | 5.5.0，客户端 5.5.1 | `apache/rocketmq:5.5.0` | [RocketMQ 官方下载](https://rocketmq.apache.org/download/) |
| MinIO | `RELEASE.2025-09-07T16-13-09Z` | 从官方源码固定 tag 构建 | [MinIO Release](https://github.com/minio/minio/releases/tag/RELEASE.2025-09-07T16-13-09Z) |
| SkyWalking OAP | 11.1.0 | `apache/skywalking-oap-server:11.1.0-java21` | [SkyWalking 下载](https://skywalking.apache.org/download/) |
| SkyWalking UI | Horizon 1.0.0 | `apache/skywalking-ui:horizon-1.0.0` | [SkyWalking 11.1.0 发布说明](https://skywalking.apache.org/events/release-apache-skywalking-apm-11.1.0/) |
| BanyanDB | 0.11.0 | `apache/skywalking-banyandb:0.11.0` | [BanyanDB Releases](https://github.com/apache/skywalking-banyandb/releases) |
| Prometheus | 3.5.0 | `prom/prometheus:v3.5.0` | [Prometheus 下载](https://prometheus.io/download/) |
| Grafana | 12.0.2 | `grafana/grafana:12.0.2` | [Grafana 12.0.2 下载](https://grafana.com/grafana/download/12.0.2?edition=oss) |

## 常用配置

| 环境变量 | 适用系统 | 说明 | 默认值 |
|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | 单体/微服务 | `demo`、`mysql`、`dm` 或 `prod` | 单体 `demo`，微服务 Compose `prod` |
| `SERVER_PORT` | Java 服务 | HTTP 端口 | 单体 `8080`，微服务按服务固定 |
| `MONOLITH_PORT` | 本地运行脚本 | 覆盖单体端口 | `8080` |
| `APP_DEMO_MODE` | 单体 | 演示行为开关 | 由 Profile 决定 |
| `APP_UPLOAD_DIR` | 单体 | 上传文件目录 | `./data/uploads` |
| `PREVIEW_SIGNING_SECRET` | 单体 | 文档签名预览密钥 | 演示 Profile 提供固定值 |
| `RAG_SIDECAR_ENABLED` | 单体/RAG | 是否启用 Python 重排序 | `false` |
| `RAG_SIDECAR_URL` | 单体/RAG | Python 边车地址 | 单体 `http://localhost:8000`，微服务 `http://127.0.0.1:18000` |
| `CORS_ALLOWED_ORIGINS` | 单体 | 允许的跨域来源 | 本地 `5173` |
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | MySQL | 数据库连接配置 | 无生产默认值 |
| `DM_URL` / `DM_USERNAME` / `DM_PASSWORD` | DM8 | 达梦连接配置 | 无生产默认值 |
| `BACKEND_URL` | `enterprise-vue` | Vite 开发代理目标 | `http://127.0.0.1:8080` |
| `GATEWAY_URL` | `microservices-vue` | Vite 开发代理目标 | `http://127.0.0.1:18080` |
| `VITE_API_BASE_URL` | 前端 | 独立部署时的 API 基础地址 | 空，使用同源 |
| `NACOS_SERVER_ADDR` | 微服务 | Nacos 地址 | `127.0.0.1:8848` |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | 微服务 | Redis 连接配置 | 本地默认 |
| `ROCKETMQ_NAMESRV` | 微服务 | RocketMQ NameServer | `127.0.0.1:9876` |
| `RAG_STORAGE_MODE` | RAG | `local` 或 `minio` | 本地 `local`，Compose `minio` |
| `SERVICE_SIGNING_SECRET` | 微服务 | 内部服务签名密钥 | 演示默认值 |
| `MODEL_MODE` | LLM | `demo` 或 `live` | `demo` |
| `MCP_MODE` | MCP | `demo` 或 `live` | `demo` |

非演示模式会拒绝空签名密钥、已知默认密钥和过短密钥。生产凭据应通过密钥管理系统注入，不能写入镜像、代码仓库或前端构建变量。

## 构建与验证

### 后端全量构建

```powershell
mvn clean verify
```

根 `pom.xml` 会依次构建单体、微服务父/BOM、公共契约、公共框架和全部 9 个 Java 运行单元。

### Python 边车

```powershell
python -m unittest discover -s enterprise-rag-python/tests -v
```

### 前端

```powershell
pnpm --dir enterprise-vue build
pnpm --dir microservices-vue build
```

`build` 会先执行 `vue-tsc --noEmit` 类型检查，再生成 `dist/` 生产资源。

### 本地运行时回归

```powershell
python -m unittest discover -s scripts -p test_local_runtime.py
```

### Compose 配置校验

```powershell
docker compose -f docker-compose.yml config --quiet
docker compose -f docker-compose.microservices.yml config --quiet
```

### HTTP 冒烟

先启动对应系统，再执行：

```powershell
$env:BASE_URL="http://127.0.0.1:8080"
python scripts/smoke_test.py

$env:BASE_URL="http://127.0.0.1:18080"
python scripts/smoke_test_microservices.py
```

单体冒烟覆盖登录、OAuth 权限范围、Prompt 编译、评测、配额、文档工作流、Agent 幂等、引用与审计链。微服务冒烟额外覆盖拓扑、看板兼容契约、资源键路由、应用发布回滚、安全 Long 序列化、模型、MCP、RAG、工作流取消、SSE、审批、审计和跨租户隔离。

冒烟脚本会创建唯一命名的测试文档，并刻意保留上传记录，便于失败后检查现场。请勿对生产租户执行演示冒烟脚本。

### 本轮验证记录

| 检查项 | 结果 |
|---|---|
| 调度域 `SchedulerServiceTest` 全类 27 项 | 通过 |
| 本地运行时回归 34 项 | 通过 |
| Python RAG 边车测试 7 项 | 通过 |
| `enterprise-vue` 类型检查与生产构建 | 通过 |
| `microservices-vue` 类型检查与生产构建 | 通过 |
| 双系统浏览器功能回归 7 项 | 通过 |
| 登录页与 Prompt 页 Vue I18n HTML 警告 | 未捕获 |
| 两套 Compose 配置校验 | 通过 |
| README 本地链接与截图资产 | 通过，6 张全页截图均存在 |
| `git diff --check` | 通过 |
| 根 Maven 全量构建 | 通过，14/14 个 Reactor 模块成功 |
| 构建后单体 HTTP 冒烟 | 通过，连续执行 2 次均成功 |
| 构建后微服务 HTTP 冒烟 | 通过，10/10 阶段全部成功 |

浏览器复验覆盖登录标题与强调样式、中英文切换并刷新、顶栏待审批角标、治理页统计、知识库文档状态、Prompt 页警告和控制台错误。当前可读取的浏览器控制台 error 0、warning 0。

## 界面截图

以下 6 张图片均由本机 Chrome 无头模式实际登录对应系统后捕获，使用 1440×1000 浏览器视口并捕获完整页面高度；不是 SVG 示意图、占位图或静态 Mock。两套系统均覆盖工作台、治理中心和知识与 RAG 页面。本轮截图过程中浏览器控制台 error 0、warning 0，失败 HTTP 请求 0。

### 单体版 `enterprise-vue`

**工作台**

![单体版工作台全页截图](docs/images/monolith-dashboard.png)

**治理中心**

![单体版治理中心全页截图](docs/images/monolith-governance.png)

**知识与 RAG**

![单体版知识与 RAG 全页截图](docs/images/monolith-knowledge.png)

### 微服务版 `microservices-vue`

**工作台**

![微服务版工作台全页截图](docs/images/microservices-dashboard.png)

**治理中心**

![微服务版治理中心全页截图](docs/images/microservices-governance.png)

**知识与 RAG**

![微服务版知识与 RAG 全页截图](docs/images/microservices-knowledge.png)


## 安全说明

- 租户隔离、资源归属、权限、保留字段和密钥脱敏由后端最终裁决。
- 用户密码使用 BCrypt；兼容历史演示数据中的 `{noop}` 与原始 BCrypt 格式，生产初始化必须替换为安全哈希。
- API 密钥只保存环境变量引用，不在浏览器或业务响应中暴露真实值。
- 写接口支持服务端幂等键，Agent 重复请求会重放原运行而不是重复计费。
- 文档预览使用签名 URL，上传文件不直接暴露为公共静态目录。
- 审计日志使用 SHA-256 哈希链，可通过治理接口校验完整性。
- Markdown 渲染禁用原始 HTML，模型输出通过文本插值展示；登录标题使用分段插值保留强调样式。
- SSE 使用 `fetch` 和 `AbortController`，避免浏览器 `EventSource` 无法携带 Authorization 请求头的问题。
- Webhook 默认禁止回环和私有地址，演示测试显式开启；发送过程不自动跟随重定向。

## 已知边界与生产演进

| 边界 | 当前行为 | 生产演进方向 |
|---|---|---|
| 本地演示 | H2 内存库、内部 HTTP 模拟事件总线、确定性模型/MCP | 使用 Compose 或外部生产中间件 |
| 生产中间件 | 已提供 MySQL、Redis、Nacos、RocketMQ、MinIO、SkyWalking、Prometheus、Grafana 配置 | 完成真实环境联调、压测和高可用验证 |
| SSE | 推送检索、工具、模型和回答等生命周期阶段 | Token 增量、Redis Streams、`Last-Event-ID` 回放 |
| RAG | 本地词法检索与可选边车重排序 | Embedding、混合检索、向量数据库、OCR |
| 模型与 MCP | `demo` 模式返回确定性结果，`live` 模式访问外部服务 | 供应商鉴权、熔断、配额、灰度与安全审计 |
| Nacos | 单机 standalone、本地演示关闭认证 | 集群、认证、权限、外部数据库 |
| RocketMQ | 单 Broker、异步刷盘 | 主备、ACL、独立 Namesrv、同步刷盘 |
| 容灾 | 模拟演练与结果记录 | 真实主备切换、RTO/RPO 验证与定期演练 |
| DM8 | 提供兼容 Profile 与生成 SQL | 在真实 DM8 上完成兼容性与性能回归 |
| 部署 | 本地脚本与 Docker Compose | Kubernetes、服务网格、多副本与滚动发布 |
| 性能 | 功能与契约回归 | 压测、容量规划、故障注入与恢复演练 |

## 文档与学习入口

- [Agent 平台架构与数据库设计文档](docs/Agent平台架构与数据库设计文档.md)
- [双语微服务化改造计划](docs/双语微服务化改造计划.md)
- [实施进度与待办功能清单](docs/实施进度与待办功能清单.md)
- [历史暂停收尾与待实现任务清单](docs/暂停收尾与待实现任务详细清单.md)

建议按以下顺序阅读代码：

1. [单体启动类](enterprise-agent-server/src/main/java/com/railway/agent/EnterpriseAgentApplication.java)
2. [SecurityConfig](enterprise-agent-server/src/main/java/com/railway/agent/security/SecurityConfig.java) 与 [AuthFilter](enterprise-agent-server/src/main/java/com/railway/agent/security/AuthFilter.java)
3. [AgentController](enterprise-agent-server/src/main/java/com/railway/agent/api/AgentController.java) 与 [AgentRuntimeService](enterprise-agent-server/src/main/java/com/railway/agent/service/AgentRuntimeService.java)
4. [微服务核心启动类](microservices/enterprise-agent-core/src/main/java/com/railway/agent/core/AgentCoreApplication.java)
5. [SchedulerService](microservices/enterprise-agent-scheduler/src/main/java/com/railway/agent/scheduler/service/SchedulerService.java) 与 [SchedulerServiceImpl](microservices/enterprise-agent-scheduler/src/main/java/com/railway/agent/scheduler/service/impl/SchedulerServiceImpl.java)
6. [前端统一请求层](enterprise-vue/src/api/http.ts) 与 [ChatView](enterprise-vue/src/views/ChatView.vue)
7. [微服务前端布局](microservices-vue/src/layouts/MicroservicesShell.vue)

代码中的说明注释统一使用中文，重点解释安全边界、状态流转、持久化、失败兜底和演示版本与生产目标之间的差异。

## 许可证

本项目当前未声明开源许可证。用于企业内部学习、演示和二次开发前，请由项目维护者补充适用的许可证与使用范围。
