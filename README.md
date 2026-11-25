# 轨道交通企业级 Agent 平台

面向职业教育与轨道交通仿真实训场景的多租户 Agent 平台。业务人员可以通过配置方式搭建实训助教、故障诊断和考培评测 Agent，并由平台统一提供 Prompt 工程、MCP 工具治理、RAG 知识检索、长期记忆、模型路由、评测、可观测和企业治理能力。

本仓库依据 [《Agent 平台架构与数据库设计文档》](docs/Agent平台架构与数据库设计文档.md) v2.1 实现，当前交付的是**可运行、可学习、可继续演进的基线版本**。核心业务接口、管理控制台、数据库脚本、容器化部署和自动化检查均已提供；生产级微服务拆分及外部中间件集成边界见下文“目标架构与当前基线”。

## 功能概览

| 能力域 | 当前实现 |
|---|---|
| 身份与权限 | 多租户登录、不透明 Bearer Token、BCrypt、登录失败锁定、演示 SSO、OAuth2 客户端凭据、功能权限与租户数据边界 |
| Agent 应用 | 应用草稿、发布、不可变版本快照、回滚、会话、消息、反馈、同步执行与 SSE 阶段事件流 |
| Agent 运行时 | 有界工具循环、Token 预算、超时控制、风控检查、配额检查、工具授权、执行轨迹、幂等写入 |
| Prompt 工程 | 模板、片段、版本、变量编译、缺失变量提示、发布与 A/B 实验 |
| 工具与 MCP | MCP 服务与工具目录、工具授权、审批、Schema 参数校验、受控调用、调用日志与幂等控制 |
| RAG 知识库 | PDF、Word 和文本上传、异步解析、分块、词法检索、可选 Python 重排序、引用恢复、签名预览、归档 |
| 工作流 | 文档批量处理、暂停、恢复、取消、进度持久化、失败项记录 |
| 长期记忆 | 用户画像、事实、偏好和摘要记忆，词法召回、重要度、过期与清除 |
| 模型网关 | 模型供应商目录、容量与定价、主备路由元数据、连接测试、健康状态与用量记录 |
| 评测中心 | 评测集、异步评测运行、规则评分、基线对比、人工复核、CSV 导出 |
| 企业治理 | 配额、用量、账单、审批、审计哈希链、风控、生命周期、灾备演练、Webhook、合规与变更记录 |
| 运维与后台 | 工作台指标、运行与工具轨迹、Actuator、OpenAPI、通用资源管理后台 |

> 所有状态流转和授权最终由后端执行。前端权限只控制菜单与按钮显隐，不能替代服务端校验。

## 技术栈

### 当前运行栈

- **后端**：JDK 17、Spring Boot 4.2.0、Spring Security 7、Spring JDBC、Jackson 3、Bean Validation、SpringDoc OpenAPI 3.2.1
- **文档处理**：Apache PDFBox 3.0.8、Apache POI 6.0.0
- **数据库**：H2 内存演示库；MySQL 8.4 与达梦 DM8 配置及生成 SQL
- **Python 边车**：Python 3.12、FastAPI、Pydantic v2、Uvicorn
- **前端**：Vue 3.5、Vite 6、TypeScript 5.7、Pinia、Vue Router、Element Plus、ECharts、MarkdownIt
- **部署**：Docker Compose、Nginx、多阶段 Docker 构建

### 目标架构与当前基线

| 架构文档目标 | 当前仓库实现 |
|---|---|
| JDK 21、Spring AI 2.1、Spring Cloud 2026、Nacos | 使用 JDK 17 与 Spring Boot 模块化单体，保留清晰的控制器、服务、安全和数据边界 |
| 10 个适度微服务 | 当前为一个可独立部署的后端应用，便于本地学习与快速迭代 |
| MySQL 8.4 + DM8 | 提供双数据库 Profile、标准 H2 源结构和生成脚本 |
| Redis 8.x | 尚未接入；配额、限流和幂等当前使用数据库或进程内状态 |
| MinIO 对象存储 | 当前使用本地文件系统，Compose 中使用命名卷保存上传文件 |
| RocketMQ | 当前使用数据库任务与异步执行器，未引入消息中间件 |
| Redis Streams 可恢复 SSE | 当前推送生命周期阶段事件，尚未实现 Token 增量与断线回放 |
| 向量数据库、Embedding、OCR、FastMCP、LangChain | 当前 RAG 为词法检索基线，Python 边车仅提供重排序能力 |
| SkyWalking、Prometheus、Kubernetes | 当前提供 traceId、审计链路、Actuator 与容器健康检查 |

这些差异不影响演示、联调和核心治理流程，但生产上线前必须按架构文档完成对应基础设施与压测验证。

## 架构示意

```text
浏览器 Vue 3 控制台
        │
        │ 同源 HTTP / fetch SSE
        ▼
Nginx（Compose）或 Vite 开发代理
        │
        ▼
Spring Boot 4.2 模块化应用
├── 认证、租户与权限
├── Agent 编排与工作流
├── Prompt / 工具 / 模型 / 记忆
├── RAG / 评测 / 治理 / 审计
├── JDBC 数据访问与幂等
        │
        ├── H2 / MySQL / DM8
        │
        └── FastAPI RAG 能力边车
                │
                └── 无状态词法重排序
```

Java 始终负责租户身份、授权、配额、审计、状态流转和编排。Python 边车不保存租户数据、数据库连接或会话状态，任意副本都可以处理请求。

## 目录结构

```text
.
├── backend/                         # Spring Boot 后端
│   ├── src/main/java/com/railway/agent/
│   │   ├── api/                     # HTTP 边界与 DTO
│   │   ├── security/                # 认证、权限、审计、密码编码
│   │   ├── service/                 # 业务编排与领域服务
│   │   ├── common/                  # 统一响应、分页、ID、追踪、幂等
│   │   └── config/                  # 异步与序列化配置
│   ├── src/main/resources/
│   │   ├── application.yml          # demo / mysql / dm 配置
│   │   └── db/                      # 标准 H2 结构与生成 SQL
│   └── src/test/java/               # 单元与接口测试
├── frontend/                        # Vue 3 管理控制台
│   ├── src/api/                     # 统一请求与认证 Token
│   ├── src/components/              # 通用管理组件
│   ├── src/layouts/                 # 已认证应用框架
│   ├── src/router/                  # 路由与前端导航守卫
│   ├── src/stores/                  # Pinia 认证状态
│   └── src/views/                   # 各业务工作区
├── rag-service/                     # 无状态 Python RAG 边车
│   ├── app.py
│   └── tests/test_app.py
├── scripts/
│   ├── prepare_migrations.py        # 生成 MySQL / DM8 SQL
│   └── smoke_test.py                # 端到端冒烟检查
├── docs/
│   └── Agent平台架构与数据库设计文档.md
├── docker-compose.yml
└── README.md
```

## 快速启动

### 方式一：Docker Compose

前置要求：Docker Engine 与 Docker Compose Plugin。

```bash
docker compose up --build -d
docker compose ps
```

启动成功后访问：

| 服务 | 地址 |
|---|---|
| 管理控制台 | <http://localhost:5173> |
| 后端 API | <http://localhost:8080> |
| Swagger UI | <http://localhost:8080/swagger-ui.html> |
| OpenAPI 规范 | <http://localhost:8080/v3/api-docs> |
| 后端健康检查 | <http://localhost:8080/actuator/health> |
| 前端健康检查 | <http://localhost:5173/healthz> |

Compose 中的 Python 边车只暴露给后端网络，不映射到宿主机端口。后端首次初始化可能需要数十秒，前端会等待后端健康检查通过。

常用命令：

```bash
docker compose logs -f backend
docker compose logs -f rag
docker compose logs -f frontend
docker compose down
```

`docker compose down` 会保留命名上传卷；演示 H2 数据库本身保存在内存中，容器重建后不会保留。

### 方式二：本地开发

前置要求：

- JDK 17+
- Maven 3.9+
- Python 3.11+，推荐 3.12
- Node.js 20+，推荐 22 或 24
- pnpm 10+

#### 1. 启动后端

```bash
cd backend
mvn spring-boot:run
```

默认启用 `demo` Profile，自动创建内存 H2 数据库并加载演示数据。

#### 2. 启动 Python 边车（可选）

```powershell
cd rag-service
python -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -r requirements.txt
uvicorn app:app --reload --host 127.0.0.1 --port 8000
```

如果 PowerShell 禁止运行激活脚本，可直接调用虚拟环境解释器：

```powershell
.\.venv\Scripts\python.exe -m uvicorn app:app --reload --host 127.0.0.1 --port 8000
```

后端默认使用本地词法排序。需要启用边车重排序时，在启动后端前设置：

```powershell
$env:RAG_SIDECAR_ENABLED="true"
$env:RAG_SIDECAR_URL="http://127.0.0.1:8000"
```

边车不可用时会自动回退到本地排序，不会阻断知识检索主流程。

#### 3. 启动前端

```powershell
cd frontend
corepack enable
pnpm install --frozen-lockfile
pnpm dev
```

访问 <http://localhost:5173>。Vite 默认把 `/api` 和 `/files` 代理到 `http://127.0.0.1:8080`，可通过 `BACKEND_URL` 覆盖。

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

## 数据库配置

### H2 演示环境

- 启动时自动执行 `backend/src/main/resources/db/demo/schema.sql` 和 `data.sql`。
- 数据保存在内存中，应用重启后重置。
- 上传文件默认保存在 `./data/uploads`；Compose 使用命名卷持久化上传文件。

### MySQL 8.4

标准结构源文件是 `db/demo/schema.sql`。修改结构后重新生成迁移脚本：

```bash
python scripts/prepare_migrations.py
```

生成文件：

- `backend/src/main/resources/db/migration/mysql/V1__init.sql`
- `backend/src/main/resources/db/migration/mysql/V2__demo_data.sql`

生产环境应先人工审核并在目标数据库执行脚本。默认 `DB_INIT_MODE=never`，应用启动不会自动执行迁移。

```powershell
$env:SPRING_PROFILES_ACTIVE="mysql"
$env:DB_URL="jdbc:mysql://localhost:3306/agent_platform?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai"
$env:DB_USERNAME="your_database_user"
$env:DB_PASSWORD="your_database_password"
cd backend
mvn spring-boot:run
```

### 达梦 DM8

```powershell
$env:SPRING_PROFILES_ACTIVE="dm"
$env:DM_URL="jdbc:dm://localhost:5236/AGENT_PLATFORM"
$env:DM_USERNAME="your_dm_user"
$env:DM_PASSWORD="your_dm_password"
cd backend
mvn -Pdm-driver spring-boot:run
```

DM8 脚本属于兼容性基线，发布前必须针对实际 DM8 版本完成建表、索引、字符集、时间类型和事务回归。

## 常用配置

| 环境变量 | 说明 | 默认值 |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | 数据库 Profile：`demo`、`mysql`、`dm` | `demo` |
| `SERVER_PORT` | 后端端口 | `8080` |
| `APP_DEMO_MODE` | 是否启用演示行为 | 由 Profile 决定 |
| `APP_UPLOAD_DIR` | 上传文件目录 | `./data/uploads` |
| `PREVIEW_SIGNING_SECRET` | 文档签名预览密钥 | 演示 Profile 提供固定值 |
| `RAG_SIDECAR_ENABLED` | 是否启用 Python 重排序 | `false` |
| `RAG_SIDECAR_URL` | Python 边车地址 | `http://localhost:8000` |
| `CORS_ALLOWED_ORIGINS` | 允许的跨域来源 | 本地 5173 |
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | MySQL 连接配置 | 无生产默认值 |
| `DM_URL` / `DM_USERNAME` / `DM_PASSWORD` | DM8 连接配置 | 无生产默认值 |
| `BACKEND_URL` | Vite 开发代理目标 | `http://127.0.0.1:8080` |
| `VITE_API_BASE_URL` | 独立前端部署时的 API 网关地址 | 空，使用同源 |

非演示模式会拒绝空签名密钥、已知默认密钥和过短密钥。生产凭据应通过密钥管理系统注入，不能写入镜像、代码仓库或前端构建变量。

## 构建与验证

### 后端

```bash
cd backend
mvn test
mvn package
```

### Python 边车

在已安装 `rag-service/requirements.txt` 的 Python 环境中，从仓库根目录执行：

```bash
python -m unittest discover -s rag-service/tests -v
```

### 前端

```bash
cd frontend
pnpm build
```

`pnpm build` 会先执行 `vue-tsc --noEmit` 类型检查，再生成 `dist/` 生产资源。

### 端到端冒烟

先启动已加载演示数据的后端，再执行：

```powershell
$env:BASE_URL="http://127.0.0.1:8080"
python scripts/smoke_test.py
```

冒烟脚本覆盖登录、OAuth 权限范围、Prompt 编译、评测、配额、文档工作流暂停/恢复/取消、Agent 运行幂等、引用与消息持久化、审计链验证。

脚本会创建唯一命名的测试文档，并刻意保留上传记录，便于失败后检查现场。请勿对生产租户执行演示冒烟脚本。

## 学习与调试入口

建议按以下顺序阅读代码：

1. [后端启动类](backend/src/main/java/com/railway/agent/EnterpriseAgentApplication.java)
2. [SecurityConfig](backend/src/main/java/com/railway/agent/security/SecurityConfig.java) 与 [AuthFilter](backend/src/main/java/com/railway/agent/security/AuthFilter.java)
3. [AgentController](backend/src/main/java/com/railway/agent/api/AgentController.java) 与 [AgentRuntimeService](backend/src/main/java/com/railway/agent/service/AgentRuntimeService.java)
4. [KnowledgeService](backend/src/main/java/com/railway/agent/service/KnowledgeService.java) 与 [RagSidecarClient](backend/src/main/java/com/railway/agent/service/RagSidecarClient.java)
5. [ResourceController](backend/src/main/java/com/railway/agent/api/ResourceController.java) 与 [JdbcRepository](backend/src/main/java/com/railway/agent/common/JdbcRepository.java)
6. [前端统一请求层](frontend/src/api/http.ts) 与 [ChatView](frontend/src/views/ChatView.vue)
7. [通用资源管理组件](frontend/src/components/ResourceManager.vue)

代码中的说明注释统一使用中文，重点解释安全边界、状态流转、持久化、失败兜底和演示版本与生产目标之间的差异。

## 安全说明

- 租户隔离、资源归属、权限、保留字段和密钥脱敏由后端最终裁决。
- 用户密码使用 BCrypt；兼容历史演示数据中的 `{noop}` 与原始 BCrypt 格式，生产初始化必须替换为安全哈希。
- API 密钥只保存环境变量引用，不在浏览器或业务响应中暴露真实值。
- 写接口支持服务端幂等键，Agent 重复请求会重放原运行而不是重复计费。
- 文档预览使用签名 URL，上传文件不直接暴露为公共静态目录。
- 审计日志使用 SHA-256 哈希链，可通过治理接口校验完整性。
- Markdown 渲染禁用原始 HTML，模型输出通过文本插值展示。
- SSE 使用 `fetch` 和 `AbortController`，避免浏览器 `EventSource` 无法携带 Authorization 请求头的问题。

## 已知边界与生产演进

| 边界 | 当前行为 | 生产演进方向 |
|---|---|---|
| SSE | 推送检索、工具、模型和回答等生命周期阶段 | Token 增量、Redis Streams、`Last-Event-ID` 回放 |
| RAG | 本地词法检索与可选边车重排序 | Embedding、混合检索、向量数据库、OCR |
| 配额与限流 | 数据库或进程内状态 | Redis 原子计数、Lua、分布式令牌桶 |
| 缓存 | 基础进程内缓存 | Cache Aside、主动失效、延迟双删和 TTL |
| 工作流 | 数据库任务与异步执行器 | RocketMQ、幂等消息、补偿与跨服务最终一致性 |
| 文件存储 | 本地目录与命名卷 | MinIO、生命周期、版本与跨区域复制 |
| 容灾 | 模拟演练与结果记录 | 真实主备切换、RTO/RPO 验证与定期演练 |
| 评测 | 词法与规则评分 | 独立 LLM 裁判、人工抽检、分布式评测执行器 |
| 可观测 | traceId、日志、审计链和 Actuator | OpenTelemetry、SkyWalking、Prometheus、Grafana |
| 部署 | 单后端容器与 Python 边车 | Kubernetes、Nacos、服务网格与多副本治理 |

完整的 151 条需求、40 张表设计、10 个目标服务边界、接口约定、缓存 Key、部署高可用和验收标准请查阅 [架构文档](docs/Agent平台架构与数据库设计文档.md)。

## 许可证

本项目当前未声明开源许可证。用于企业内部学习、演示和二次开发前，请由项目维护者补充适用的许可证与使用范围。
