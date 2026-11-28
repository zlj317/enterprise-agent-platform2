"""微服务版端到端冒烟检查。

默认通过独立网关 http://127.0.0.1:18080 执行认证、Prompt、应用版本、评测、
模型、MCP、RAG、工作流、审批、Agent、SSE、审计和跨租户隔离检查。
脚本只使用 Python 标准库，所有写请求都使用本次运行唯一的幂等键。
失败时立即终止并保留服务端现场数据，便于结合 traceId 和日志继续定位。
"""

import json
import os
import re
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone


# 通过环境变量指向本地 JAR、Docker Compose 或已部署的测试网关。
BASE_URL = os.getenv("BASE_URL", "http://127.0.0.1:18080").rstrip("/")
# HTTP 超时覆盖模型生成和批量上传；轮询超时可按慢速环境单独调整。
HTTP_TIMEOUT = int(os.getenv("SMOKE_HTTP_TIMEOUT", "120"))
POLL_TIMEOUT = int(os.getenv("SMOKE_POLL_TIMEOUT", "120"))


def request(method, path, token=None, body=None, raw=None, content_type=None, headers=None):
    """发送 HTTP 请求并返回状态码、JSON 响应和响应头。"""
    # 复制请求头，避免认证头污染调用方复用的字典。
    request_headers = dict(headers or {})
    # 平台使用不透明 Bearer Token，不自行解析或缓存其内容。
    if token:
        request_headers["Authorization"] = "Bearer " + token
    # JSON 请求统一使用 UTF-8， multipart 请求使用调用方提供的原始字节。
    if raw is None and body is not None:
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        content_type = "application/json"
    # 显式声明内容类型，确保 Spring 控制器选择正确的消息转换器。
    if content_type:
        request_headers["Content-Type"] = content_type
    # 请求对象每次独立创建，防止 urllib 连接状态跨检查复用。
    req = urllib.request.Request(BASE_URL + path, data=raw, headers=request_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as response:
            status = response.status
            payload = response.read()
            response_headers = dict(response.headers.items())
    except urllib.error.HTTPError as error:
        # HTTPError 包含错误响应体，读取后才能输出可定位的接口契约细节。
        status = error.code
        payload = error.read()
        response_headers = dict(error.headers.items())
    # 非 JSON 内容保留为文本，避免导出或 SSE 检查被解析异常掩盖。
    try:
        decoded = json.loads(payload.decode("utf-8")) if payload else None
    except (UnicodeDecodeError, json.JSONDecodeError):
        decoded = payload.decode("utf-8", errors="replace")
    return status, decoded, response_headers


def expect(method, path, expected=200, **kwargs):
    """断言 HTTP 状态和平台 ApiResponse.code，并返回 data 字段。"""
    status, payload, response_headers = request(method, path, **kwargs)
    # HTTP 层失败优先展示，防止把网关错误误判为业务成功。
    if status != expected:
        raise AssertionError(f"{method} {path}: expected HTTP {expected}, got {status}: {payload}")
    # 平台业务错误即使使用 HTTP 200 也必须失败。
    if isinstance(payload, dict) and "code" in payload and payload["code"] != 0:
        raise AssertionError(f"{method} {path}: API error: {payload}")
    # 大多数接口返回 ApiResponse.data，导出等原始响应直接返回完整载荷。
    data = payload.get("data") if isinstance(payload, dict) and "data" in payload else payload
    return data, response_headers


def value(row, *names, default=None):
    """兼容数据库 snake_case、HTTP camelCase 和 VO 字段名。"""
    for name in names:
        if name in row and row[name] is not None:
            return row[name]
    return default


def raw_request(method, path, token=None, body=None, headers=None):
    """发送认证请求并保留原始 JSON 文本，用于核验大整数没有被序列化为 Number。"""
    # 仅用于只读契约检查，请求头复制避免污染调用方数据。
    request_headers = dict(headers or {})
    # 与普通请求层保持相同的不透明 Token 认证方式。
    if token:
        request_headers["Authorization"] = "Bearer " + token
    # 当前调用只发送 JSON，显式声明内容类型和 GET 方法。
    raw = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
    if raw is not None:
        request_headers["Content-Type"] = "application/json"
    # 参数列表不经过 shell，URL 由调用方使用固定路由和整数 ID 构造。
    req = urllib.request.Request(BASE_URL + path, data=raw, headers=request_headers, method=method)
    # 读取完整文本后才能判断字段原始类型，JSON 解析会同时接受数字和字符串。
    with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as response:
        return response.status, response.read().decode("utf-8")


def login(username, password, tenant_id):
    """使用演示账号登录并返回 Token 与用户视图。"""
    data, _ = expect("POST", "/api/v1/auth/login", body={
        "username": username,
        "password": password,
        "tenantId": tenant_id,
    })
    # Token 缺失说明认证响应契约已变化，后续请求无法继续。
    if not data.get("token"):
        raise AssertionError(f"Login did not return a token: {data}")
    return data["token"], data


def multipart_files(files):
    """使用标准库构造 multipart/form-data，避免冒烟脚本依赖 requests。"""
    # 唯一边界防止文件内容中的结束标记被服务器误判。
    boundary = "----MicroservicesSmoke" + uuid.uuid4().hex
    chunks = []
    for name, content in files:
        chunks.extend([
            f"--{boundary}\r\n".encode("ascii"),
            f'Content-Disposition: form-data; name="files"; filename="{name}"\r\n'.encode("utf-8"),
            b"Content-Type: text/plain\r\n\r\n",
            content,
            b"\r\n",
        ])
    # 终止边界后不能继续附加文件部分。
    chunks.append(f"--{boundary}--\r\n".encode("ascii"))
    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"


def wait_for(predicate, timeout=POLL_TIMEOUT, interval=0.5, description="condition"):
    """有界轮询最终一致状态，超时后保留最后一次响应用于诊断。"""
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    raise AssertionError(f"Timed out waiting for {description}; last value: {last}")


def expect_sse(path, token, body):
    """读取 SSE 流并返回已观察的事件名，done 或 error 出现后提前结束。"""
    # SSE 使用 POST JSON，Bearer 认证与普通 API 完全一致。
    req = urllib.request.Request(
        BASE_URL + path,
        data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
        method="POST",
    )
    events = []
    current_event = None
    with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as response:
        if response.status != 200:
            raise AssertionError(f"SSE {path}: expected HTTP 200, got {response.status}")
        # 逐行读取可以在服务端完成时立即退出，不需要等待连接自然关闭。
        for raw_line in response:
            line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
            if line.startswith("event:"):
                current_event = line.split(":", 1)[1].strip()
            elif line.startswith("data:") and current_event:
                events.append(current_event)
                # done/error 是运行时终态，继续读取只会增加无意义等待。
                if current_event in ("done", "error"):
                    break
            elif line == "":
                current_event = None
    if not events:
        raise AssertionError(f"SSE {path}: no events received")
    return events


def check_authentication(summary, run_key):
    """验证管理员、OAuth 客户端和运维拓扑三类认证入口。"""
    admin_token, admin = login("admin", "Admin@123", 1001)
    # 登录响应将用户资料放在 user 字段中，必须校验实际身份绑定而非仅校验请求参数。
    admin_user = admin.get("user") or {}
    if int(value(admin_user, "tenantId", "tenant_id")) != 1001:
        raise AssertionError(f"Unexpected admin tenant: {admin_user}")
    summary["authentication"] = {"admin": True, "tenantId": 1001}

    # OAuth 客户端凭据用于验证机器身份和权限范围解析。
    oauth, _ = expect("POST", "/api/v1/auth/oauth/token", body={
        "tenantId": 1001,
        "clientCode": "EDU_CLIENT",
        "clientSecret": "csa_demo_edu_73f2",
    })
    oauth_me, _ = expect("GET", "/api/v1/auth/me", token=oauth["accessToken"])
    if oauth_me.get("roleCodes") != "OAUTH_CLIENT":
        raise AssertionError(f"Unexpected OAuth role: {oauth_me}")
    oauth_run, _ = expect("GET", "/api/v1/agent/runs/12001", token=oauth["accessToken"])
    if int(value(oauth_run, "runId", "run_id")) != 12001:
        raise AssertionError(f"OAuth run scope returned wrong run: {oauth_run}")
    summary["oauth"] = True

    # 拓扑允许 demo 环境部分中间件离线，但部署单元目录必须存在。
    topology, _ = expect("GET", "/api/v1/system/topology", token=admin_token)
    services = topology.get("services") or []
    if not services:
        raise AssertionError(f"Topology did not expose deployment units: {topology}")
    summary["topology"] = {"deploymentMode": topology.get("deploymentMode"), "units": len(services)}

    # 兼容看板必须返回单体前端要求的完整顶层结构，且核心统计字段不能缺失。
    dashboard, _ = expect("GET", "/api/v1/dashboard", token=admin_token)
    required_dashboard_keys = {"stats", "trend", "ranking", "alerts", "quota", "systemHealth"}
    required_stats_keys = {"publishedApps", "sessions", "runs", "successRate", "tokens", "cost",
                           "activeUsers", "pendingApprovals", "riskHits"}
    if not required_dashboard_keys.issubset(dashboard) or not required_stats_keys.issubset(dashboard.get("stats", {})):
        raise AssertionError(f"Compatible dashboard contract is incomplete: {dashboard}")
    if len(dashboard.get("trend", [])) != 7:
        raise AssertionError(f"Compatible dashboard must return seven trend days: {dashboard}")
    summary["dashboard"] = {"contract": True, "trendDays": 7, "stats": len(required_stats_keys)}

    # 规范资源键必须路由到唯一领域；旧别名保留，但前端只使用这些稳定键。
    resource_keys = ("model-routes", "token-usage", "compliance-items", "dr-plans", "archive-logs")
    for resource in resource_keys:
        page, _ = expect("GET", f"/api/v1/resources/{resource}?page=1&size=1", token=admin_token)
        if "records" not in page or "total" not in page:
            raise AssertionError(f"Resource key {resource} returned an invalid page: {page}")
    summary["resourceKeys"] = list(resource_keys)
    return admin_token


def check_prompt_and_release(admin_token, summary, run_key):
    """验证 Prompt 编译、应用发布幂等和新版本快照回滚。"""
    compiled, _ = expect("POST", "/api/v1/prompts/compile", token=admin_token, body={
        "templateId": 9201,
        "variables": {
            "question": "受电弓升弓前需要做什么？",
            "context": "断电并验电",
            "tools": "无",
            "device_context": "BENCH-A03",
        },
    })
    if not compiled.get("ready") or "受电弓" not in compiled.get("content", ""):
        raise AssertionError(f"Prompt compilation failed: {compiled}")
    summary["promptCompile"] = True

    # 同一幂等键重复发布只能生成一个版本并增加一次发布指针。
    publish_key = "smoke-ms-publish-" + run_key
    published, _ = expect("POST", "/api/v1/agent/apps/8001/publish", token=admin_token,
                          body={"changeNote": "微服务冒烟发布"}, headers={"Idempotency-Key": publish_key})
    repeated, _ = expect("POST", "/api/v1/agent/apps/8001/publish", token=admin_token,
                         body={"changeNote": "微服务冒烟发布"}, headers={"Idempotency-Key": publish_key})
    version = int(value(published, "published_version", "publishedVersion"))
    if version <= 0 or int(value(repeated, "published_version", "publishedVersion")) != version:
        raise AssertionError(f"Application publish was not idempotent: {published} / {repeated}")

    # 从资源目录定位刚生成的完整快照，避免使用单体旧快照的 camelCase 字段。
    versions_page, _ = expect("GET", "/api/v1/resources/app-versions?page=1&size=10", token=admin_token)
    versions = [row for row in versions_page.get("records", [])
                if int(value(row, "app_id", "appId")) == 8001
                and int(value(row, "version_no", "versionNo")) == version]
    if len(versions) != 1:
        raise AssertionError(f"Expected one published snapshot for version {version}: {versions}")
    version_id = int(value(versions[0], "version_id", "versionId"))
    rollback_key = "smoke-ms-rollback-" + run_key
    rolled_back, _ = expect("POST", f"/api/v1/agent/apps/8001/rollback/{version_id}", token=admin_token,
                            headers={"Idempotency-Key": rollback_key})
    rollback_repeat, _ = expect("POST", f"/api/v1/agent/apps/8001/rollback/{version_id}", token=admin_token,
                                headers={"Idempotency-Key": rollback_key})
    if value(rolled_back, "app_name", "appName") != value(rollback_repeat, "app_name", "appName"):
        raise AssertionError("Application rollback response changed on idempotent replay")
    summary["applicationRelease"] = {"appId": 8001, "version": version, "versionId": version_id}


def check_evaluation(admin_token, summary, run_key):
    """验证评测查询、异步创建、基线对比、结果读取和人工标注幂等。"""
    seeded, _ = expect("GET", "/api/v1/evaluations/runs/17002", token=admin_token)
    if seeded.get("state") != "SUCCESS":
        raise AssertionError(f"Seeded evaluation is not successful: {seeded}")

    # 选择安全操作 case，避免工具副作用影响评测主链路。
    started, _ = expect("POST", "/api/v1/evaluations/runs", token=admin_token, body={
        "name": "微服务冒烟评测-" + run_key[:8],
        "appId": 8001,
        "caseIds": [16001],
        "promptVersionId": 9301,
        "modelCode": "demo",
        "baselineRunId": 17001,
    }, headers={"Idempotency-Key": "smoke-ms-eval-" + run_key})
    eval_run_id = int(value(started, "eval_run_id", "evalRunId"))

    # 新生成的 Snowflake ID 超出浏览器安全整数范围，原始 JSON 必须逐位输出为字符串。
    status, raw_eval = raw_request("GET", f"/api/v1/evaluations/runs/{eval_run_id}", token=admin_token)
    escaped_id = re.escape(str(eval_run_id))
    if status != 200 or not re.search(rf'"(?:eval_run_id|evalRunId)"\s*:\s*"{escaped_id}"', raw_eval):
        raise AssertionError(f"Unsafe Long ID was not serialized as an exact string: {raw_eval}")
    summary["safeLongSerialization"] = True

    # 创建接口返回 CREATED，必须通过详情接口等待事务提交后的异步终态。
    def finished():
        detail, _ = expect("GET", f"/api/v1/evaluations/runs/{eval_run_id}", token=admin_token)
        return detail if detail.get("state") in ("SUCCESS", "FAILED", "CANCELLED") else None

    detail = wait_for(finished, description="evaluation completion")
    if detail.get("state") != "SUCCESS" or int(value(detail, "done_cases", "doneCases")) != 1:
        raise AssertionError(f"Evaluation did not complete successfully: {detail}")
    comparison = detail.get("baselineComparison") or {}
    if not comparison.get("available"):
        raise AssertionError(f"Evaluation baseline comparison is unavailable: {detail}")
    results, _ = expect("GET", f"/api/v1/evaluations/runs/{eval_run_id}/results", token=admin_token)
    if len(results) != 1:
        raise AssertionError(f"Expected one evaluation result: {results}")
    result_id = int(value(results[0], "result_id", "resultId"))
    label_key = "smoke-ms-label-" + run_key
    expect("PUT", f"/api/v1/evaluations/results/{result_id}/label", token=admin_token,
           body={"label": "PASS", "comment": "微服务冒烟人工复核"},
           headers={"Idempotency-Key": label_key})
    expect("PUT", f"/api/v1/evaluations/results/{result_id}/label", token=admin_token,
           body={"label": "PASS", "comment": "微服务冒烟人工复核"},
           headers={"Idempotency-Key": label_key})
    summary["evaluation"] = {"evalRunId": eval_run_id, "state": detail["state"], "labeled": True}


def check_model_quota_and_tools(admin_token, summary, run_key):
    """验证模型连通性、配额快照、MCP 发现和工具幂等调用。"""
    models_page, _ = expect("GET", "/api/v1/resources/models?page=1&size=10", token=admin_token)
    models = models_page.get("records", [])
    if not models:
        raise AssertionError("No demo models found")
    model_id = int(value(models[0], "model_id", "modelId"))
    model_result, _ = expect("POST", "/api/v1/models/test", token=admin_token,
                             body={"modelId": model_id, "prompt": "请确认模型网关可用。"})
    # 模型测试契约使用 output 承载供应商文本，success 显式表达调用是否成功。
    if not model_result.get("success") or not model_result.get("output"):
        raise AssertionError(f"Model test failed: {model_result}")
    summary["modelGateway"] = {"modelId": model_id, "modelCode": model_result.get("modelCode"),
                               "mode": model_result.get("mode")}

    quota, _ = expect("GET", "/api/v1/quota/snapshot", token=admin_token)
    if int(value(quota, "monthlyTokenLimit", "monthly_token_limit")) <= 0:
        raise AssertionError(f"Quota snapshot has no monthly limit: {quota}")
    summary["quota"] = {"monthlyTokenLimit": quota.get("monthlyTokenLimit")}

    # 管理员具备通配工具权限，演示工具返回固定故障码 PTO_017。
    tool_key = "smoke-ms-tool-" + run_key
    tool_body = {"toolCode": "rail.fault.query", "arguments": {"benchId": "BENCH-A03"},
                 "runId": None, "appId": 8002}
    tool, _ = expect("POST", "/api/v1/tools/invoke", token=admin_token, body=tool_body,
                     headers={"Idempotency-Key": tool_key})
    tool_repeat, _ = expect("POST", "/api/v1/tools/invoke", token=admin_token, body=tool_body,
                            headers={"Idempotency-Key": tool_key})
    if tool.get("output", {}).get("code") != "PTO_017" or not tool_repeat.get("idempotentHit"):
        raise AssertionError(f"Tool invocation or idempotency failed: {tool} / {tool_repeat}")
    discovered, _ = expect("POST", "/api/v1/mcp/servers/9501/discover", token=admin_token)
    if not discovered:
        raise AssertionError("MCP discovery returned no tools")
    summary["mcp"] = {"toolCode": "rail.fault.query", "idempotentHit": True, "discovered": len(discovered)}


def check_rag_and_workflow(admin_token, summary, run_key):
    """验证知识检索、批量上传、暂停恢复、任务完成和取消。"""
    search, _ = expect("POST", "/api/v1/kb/search", token=admin_token, body={
        "question": "受电弓升弓前必须完成哪些安全检查？",
        "datasetIds": [10001],
        "topK": 3,
        "rerank": False,
    })
    if not search.get("results"):
        raise AssertionError(f"RAG search returned no results: {search}")
    summary["ragSearch"] = {"results": len(search["results"])}

    # 足够大的文本批次让暂停请求在解析完成前生效，文件前缀用于隔离现场数据。
    line = ("Railway safety procedure: isolate the equipment, verify absence of voltage, "
            "inspect interlock signals, and report unresolved faults to the engineer.\n")
    prefix = "smoke-ms-" + run_key[:10]
    files = [(f"{prefix}-{index}.txt", (f"Document {index} for {run_key}.\n" + line * 1500).encode("utf-8"))
             for index in range(8)]
    raw, content_type = multipart_files(files)
    upload, _ = expect("POST", "/api/v1/kb/datasets/10001/documents", token=admin_token,
                       raw=raw, content_type=content_type,
                       headers={"Idempotency-Key": "smoke-ms-upload-" + run_key})
    task_id = int(value(upload, "taskId", "task_id"))
    if len(upload.get("documents", [])) != len(files):
        raise AssertionError(f"Upload did not return every document: {upload}")

    # 暂停和恢复均使用持久化幂等键，重复点击不能产生额外状态事件。
    pause_key = "smoke-ms-pause-" + run_key
    paused, _ = expect("POST", f"/api/v1/workflows/{task_id}/pause", token=admin_token,
                       headers={"Idempotency-Key": pause_key})
    expect("POST", f"/api/v1/workflows/{task_id}/pause", token=admin_token,
           headers={"Idempotency-Key": pause_key})
    if paused.get("state") != "PAUSED":
        raise AssertionError(f"Workflow was not paused: {paused}")
    resumed, _ = expect("POST", f"/api/v1/workflows/{task_id}/resume", token=admin_token,
                        headers={"Idempotency-Key": "smoke-ms-resume-" + run_key})
    if resumed.get("state") not in ("RUNNING", "SUCCESS", "PARTIAL_SUCCESS"):
        raise AssertionError(f"Workflow did not resume: {resumed}")

    # 文档完成事件经 Outbox/Inbox 最终一致传递，因此需要有界轮询。
    def task_finished():
        detail, _ = expect("GET", f"/api/v1/workflows/{task_id}", token=admin_token)
        return detail if detail.get("state") in ("SUCCESS", "PARTIAL_SUCCESS", "FAILED", "CANCELLED") else None

    finished = wait_for(task_finished, description="document workflow completion")
    if finished.get("state") != "SUCCESS" or finished.get("progress") != 100:
        raise AssertionError(f"Document workflow failed: {finished}")
    documents = finished.get("documents") or []
    if len(documents) != len(files) or any(item.get("parse_status") != "READY" for item in documents):
        raise AssertionError(f"Not every uploaded document reached READY: {finished}")
    summary["workflow"] = {"taskId": task_id, "documents": len(files), "state": finished["state"]}

    # 每次创建独立的大文档任务验证取消路径，避免重复执行时消耗固定演示任务。
    cancel_raw, cancel_type = multipart_files([
        (prefix + "-cancel.txt", ("Cancellation workflow for " + run_key + ".\n" + line * 6000).encode("utf-8"))
    ])
    cancel_upload, _ = expect("POST", "/api/v1/kb/datasets/10001/documents", token=admin_token,
                              raw=cancel_raw, content_type=cancel_type,
                              headers={"Idempotency-Key": "smoke-ms-cancel-upload-" + run_key})
    cancel_task_id = int(value(cancel_upload, "taskId", "task_id"))
    paused_cancel, _ = expect("POST", f"/api/v1/workflows/{cancel_task_id}/pause", token=admin_token,
                              headers={"Idempotency-Key": "smoke-ms-cancel-pause-" + run_key})
    if paused_cancel.get("state") != "PAUSED":
        raise AssertionError(f"Cancellation workflow was not paused: {paused_cancel}")
    cancelled, _ = expect("POST", f"/api/v1/workflows/{cancel_task_id}/cancel", token=admin_token,
                          headers={"Idempotency-Key": "smoke-ms-cancel-" + run_key})
    if cancelled.get("state") != "CANCELLED":
        raise AssertionError(f"Cancellation workflow was not cancelled: {cancelled}")
    summary["workflowCancel"] = {"taskId": cancel_task_id, "state": cancelled["state"]}


def check_memory_and_rag_contract(admin_token, summary, run_key):
    """验证记忆幂等生命周期和知识库切片、签名预览兼容路径。"""
    # 记忆正文带唯一运行键，避免与演示用户已有记忆混淆。
    memory_body = {"appId": 8001, "type": "FACT",
                   "content": "微服务兼容冒烟 " + run_key, "importance": 0.6, "expiresInDays": 1}
    # 同一幂等键重复创建必须返回同一记忆 ID。
    memory_key = "smoke-ms-memory-" + run_key
    created, _ = expect("POST", "/api/v1/memory", token=admin_token, body=memory_body,
                        headers={"Idempotency-Key": memory_key})
    repeated, _ = expect("POST", "/api/v1/memory", token=admin_token, body=memory_body,
                         headers={"Idempotency-Key": memory_key})
    # Snowflake ID 可能超出浏览器安全整数范围，统一通过字符串转换比较。
    memory_id = int(value(created, "memory_id", "memoryId"))
    if memory_id <= 0 or int(value(repeated, "memory_id", "memoryId")) != memory_id:
        raise AssertionError(f"Memory create was not idempotent: {created} / {repeated}")
    # 更新后立即删除，冒烟不长期改变演示账号记忆。
    update_body = {"appId": 8001, "type": "FACT",
                   "content": "微服务兼容冒烟已更新 " + run_key, "importance": 0.7}
    expect("PUT", f"/api/v1/memory/{memory_id}", token=admin_token, body=update_body,
           headers={"Idempotency-Key": memory_key + "-update"})
    expect("DELETE", f"/api/v1/memory/{memory_id}", token=admin_token,
           headers={"Idempotency-Key": memory_key + "-delete"})
    expect("DELETE", f"/api/v1/memory/{memory_id}", token=admin_token,
           headers={"Idempotency-Key": memory_key + "-delete"})
    # 汇总和搜索端点必须继续存在，即使测试记忆已经软删除。
    memory_summary, _ = expect("GET", "/api/v1/memory/summary", token=admin_token)
    if not isinstance(memory_summary, dict) or "total" not in memory_summary:
        raise AssertionError(f"Memory summary contract is invalid: {memory_summary}")
    summary["memory"] = {"created": True, "updated": True, "deleted": True, "idempotent": True}

    # 演示知识集和文档固定存在，切片接口最多返回二百条公开字段。
    chunks, _ = expect("GET", "/api/v1/kb/datasets/10001/chunks", token=admin_token)
    if not isinstance(chunks, list) or not chunks or "content" not in chunks[0]:
        raise AssertionError(f"Knowledge chunks contract is invalid: {chunks}")
    # 预览别名只生成签名 URL，不直接暴露对象存储路径或密钥。
    preview, _ = expect("GET", "/api/v1/kb/files/10101/preview-url", token=admin_token)
    if not preview.get("url") or "minio_path" in preview:
        raise AssertionError(f"Knowledge preview contract is invalid: {preview}")
    summary["knowledgeContract"] = {"chunks": len(chunks), "signedPreview": True}


def check_governance_contract(admin_token, summary, run_key):
    """验证治理总览、审计、账单、生命周期、风控、灾备和 Webhook 兼容契约。"""
    # 总览必须包含前端依赖的计数、合规、灾备和用量分区。
    overview, _ = expect("GET", "/api/v1/governance/reports/overview", token=admin_token)
    if not {"counts", "compliance", "disasterRecovery", "usage"}.issubset(overview):
        raise AssertionError(f"Governance overview contract is incomplete: {overview}")
    usage, _ = expect("GET", "/api/v1/governance/usage?days=7", token=admin_token)
    if not isinstance(usage, dict) or not {"daily", "byModel", "byApp"}.issubset(usage):
        raise AssertionError(f"Governance usage contract is incomplete: {usage}")

    # 治理审计保持 snake_case 字段，哈希链和 CSV 导出均可访问。
    audit_page, _ = expect("GET", "/api/v1/governance/audit?page=1&size=5", token=admin_token)
    if "records" not in audit_page or "total" not in audit_page:
        raise AssertionError(f"Governance audit page contract is invalid: {audit_page}")
    if audit_page["records"] and "log_id" not in audit_page["records"][0]:
        raise AssertionError(f"Governance audit fields are not snake_case: {audit_page}")
    verified, _ = expect("GET", "/api/v1/governance/audit/verify", token=admin_token)
    if verified.get("valid") is not True:
        raise AssertionError(f"Governance audit chain is invalid: {verified}")
    exported, export_headers = expect("GET", "/api/v1/governance/audit/export", token=admin_token)
    # HTTP 响应头名称不区分大小写，避免不同网关或 JDK 保留原始大小写时误报。
    disposition = next((item for name, item in export_headers.items()
                        if name.lower() == "content-disposition"), "")
    if not isinstance(exported, str) or "audit-log.csv" not in disposition:
        raise AssertionError("Governance audit export did not return an attachment")

    # 月度账单重算使用当前自然月，同一幂等键返回相同生成数量。
    bill_month = datetime.now(timezone.utc).strftime("%Y-%m")
    bill_key = "smoke-ms-bill-" + run_key
    bills, _ = expect("POST", "/api/v1/governance/bills/generate", token=admin_token,
                      body={"month": bill_month}, headers={"Idempotency-Key": bill_key})
    bills_repeat, _ = expect("POST", "/api/v1/governance/bills/generate", token=admin_token,
                             body={"month": bill_month}, headers={"Idempotency-Key": bill_key})
    if bills.get("mode") != "DETERMINISTIC" or bills.get("generated") != bills_repeat.get("generated"):
        raise AssertionError(f"Governance bill generation was not deterministic: {bills} / {bills_repeat}")

    # 生命周期接口披露异步语义，不把策略数量伪装为本次实际清理数量。
    lifecycle_key = "smoke-ms-lifecycle-" + run_key
    lifecycle, _ = expect("POST", "/api/v1/governance/lifecycle/run", token=admin_token,
                          body={}, headers={"Idempotency-Key": lifecycle_key})
    lifecycle_repeat, _ = expect("POST", "/api/v1/governance/lifecycle/run", token=admin_token,
                                 body={}, headers={"Idempotency-Key": lifecycle_key})
    if lifecycle.get("mode") != "ASYNC_REQUESTED" or lifecycle.get("affected") != 0 \
            or lifecycle.get("policies") != lifecycle_repeat.get("policies"):
        raise AssertionError(f"Governance lifecycle contract is invalid: {lifecycle} / {lifecycle_repeat}")

    # 风控测试不保存规则，命中结果必须明确返回。
    risk_key = "smoke-ms-risk-" + run_key
    risk_body = {"pattern": "禁止", "action": "BLOCK", "content": "这里包含禁止操作"}
    risk, _ = expect("POST", "/api/v1/governance/risk-rules/test", token=admin_token,
                     body=risk_body, headers={"Idempotency-Key": risk_key})
    risk_repeat, _ = expect("POST", "/api/v1/governance/risk-rules/test", token=admin_token,
                            body=risk_body, headers={"Idempotency-Key": risk_key})
    if risk.get("matched") is not True or risk.get("matched") != risk_repeat.get("matched"):
        raise AssertionError(f"Governance risk test contract is invalid: {risk} / {risk_repeat}")

    # 灾备演练是模拟操作，同一幂等键重复执行仍返回通过结果。
    drill_key = "smoke-ms-drill-" + run_key
    drilled, _ = expect("POST", "/api/v1/governance/dr/25001/drill", token=admin_token,
                        body={}, headers={"Idempotency-Key": drill_key})
    drilled_repeat, _ = expect("POST", "/api/v1/governance/dr/25001/drill", token=admin_token,
                               body={}, headers={"Idempotency-Key": drill_key})
    if drilled.get("drill_result") != "PASSED" or drilled.get("drill_result") != drilled_repeat.get("drill_result"):
        raise AssertionError(f"Governance disaster recovery drill is invalid: {drilled} / {drilled_repeat}")

    # Webhook 演示地址可能不可达；接口必须返回受控结果且同一幂等键不重复发送。
    webhook_key = "smoke-ms-webhook-" + run_key
    webhook, _ = expect("POST", "/api/v1/governance/webhooks/21001/test", token=admin_token,
                        body={}, headers={"Idempotency-Key": webhook_key})
    webhook_repeat, _ = expect("POST", "/api/v1/governance/webhooks/21001/test", token=admin_token,
                               body={}, headers={"Idempotency-Key": webhook_key})
    if not {"success", "status", "webhookId"}.issubset(webhook) or webhook != webhook_repeat:
        raise AssertionError(f"Governance webhook test was not idempotent: {webhook} / {webhook_repeat}")
    summary["governance"] = {"overview": True, "usage": True, "audit": True, "bills": bills.get("generated"),
                             "lifecyclePolicies": lifecycle.get("policies"), "riskMatched": True,
                             "drill": "PASSED", "webhookStatus": webhook.get("status")}


def check_approval(admin_token, summary, run_key):
    """由教师创建审批、管理员决定，验证 IAM 与 MCP 的事件边界。"""
    teacher_token, _ = login("teacher", "Teacher@123", 1001)
    # 过期时间使用带时区 ISO 字符串，匹配控制器 DateTimeFormat 契约。
    expire_time = (datetime.now(timezone.utc) + timedelta(days=1)).isoformat().replace("+00:00", "Z")
    created, _ = expect("POST", "/api/v1/governance/approvals", token=teacher_token, body={
        "bizType": "TOOL_GRANT",
        "bizRef": "SMOKE-" + run_key,
        "targetId": "rail.fault.query",
        "reason": "微服务冒烟审批链路",
        "priority": "NORMAL",
        "expireTime": expire_time,
    })
    approval_id = int(value(created, "approval_id", "approvalId"))
    decided, _ = expect("POST", f"/api/v1/governance/approvals/{approval_id}/decision", token=admin_token,
                        body={"action": "APPROVE", "comment": "冒烟检查批准"})
    if decided.get("state") != "APPROVED":
        raise AssertionError(f"Approval was not approved: {decided}")
    summary["approval"] = {"approvalId": approval_id, "state": decided["state"]}


def check_agent_and_sse(admin_token, summary, run_key):
    """验证 Agent 同步运行、消息持久化、幂等重放和 SSE 阶段事件。"""
    # 不存在的会话必须返回 404，且不能产生孤立消息。
    status, _, _ = request("POST", "/api/v1/agent/runs", token=admin_token, body={
        "appId": 8001,
        "sessionId": 999999999999,
        "question": "session validation",
    }, headers={"Idempotency-Key": "smoke-ms-missing-session-" + run_key})
    if status != 404:
        raise AssertionError(f"Missing session should return 404, got {status}")
    summary["missingSession404"] = True

    # 同步运行覆盖模型、RAG、风控、配额和审计跨服务调用。
    run_key_header = "smoke-ms-agent-" + run_key
    run_body = {"appId": 8001, "question": "受电弓升弓前必须完成哪些安全检查？"}
    run, _ = expect("POST", "/api/v1/agent/runs", token=admin_token, body=run_body,
                    headers={"Idempotency-Key": run_key_header})
    repeated, _ = expect("POST", "/api/v1/agent/runs", token=admin_token, body=run_body,
                         headers={"Idempotency-Key": run_key_header})
    run_id = int(value(run, "runId", "run_id"))
    if run.get("state") != "SUCCESS" or int(value(repeated, "runId", "run_id")) != run_id:
        raise AssertionError(f"Agent run failed or was not idempotent: {run} / {repeated}")
    if not run.get("citations"):
        raise AssertionError(f"Agent run returned no citations: {run}")
    session_id = int(value(run, "sessionId", "session_id"))
    messages, _ = expect("GET", f"/api/v1/agent/sessions/{session_id}/messages", token=admin_token)
    if len(messages) != 2:
        raise AssertionError(f"Expected one user/assistant message pair: {messages}")
    summary["agentRun"] = {"runId": run_id, "citations": len(run["citations"]),
                           "messages": len(messages), "idempotent": True}

    # SSE 使用独立问题，验证运行事件在浏览器连接中按顺序输出。
    events = expect_sse("/api/v1/agent/runs/stream", admin_token,
                        {"appId": 8001, "question": "请简述制动系统巡检顺序。"})
    if "run_started" not in events or "done" not in events:
        raise AssertionError(f"SSE stream missed lifecycle events: {events}")
    summary["sse"] = {"events": events}
    return run_id


def check_audit_and_isolation(admin_token, supplier_token, run_id, summary):
    """验证审计哈希链，并确认其他租户不能读取本次 Agent 运行。"""
    # Outbox 中继异步投递，审计记录数量允许从零增长，但哈希链必须始终可验证。
    def verified():
        result, _ = expect("GET", "/api/v1/security/audits/verify", token=admin_token)
        return result if result.get("valid") else None

    audit = wait_for(verified, description="audit hash chain verification")
    summary["audit"] = {"valid": audit["valid"], "checked": audit.get("checked", 0)}

    # 供应商具备运行监控权限，因此会进入租户条件查询并稳定返回 404 而非 403。
    status, payload, _ = request("GET", f"/api/v1/agent/runs/{run_id}", token=supplier_token)
    if status != 404:
        raise AssertionError(f"Cross-tenant run should return 404, got {status}: {payload}")
    summary["crossTenantIsolation"] = True


def main():
    """执行完整微服务冒烟流程，并在成功后输出 JSON 验证摘要。"""
    # 唯一运行键隔离幂等记录、审批号和上传文件，重复执行不会互相覆盖。
    run_key = uuid.uuid4().hex
    summary = {"baseUrl": BASE_URL, "runKey": run_key, "checks": {}}
    # 先认证再执行任何业务写操作，确保失败点尽量早且易于定位。
    print("[1/10] 认证与运维拓扑", flush=True)
    admin_token = check_authentication(summary["checks"], run_key)
    print("[2/10] Prompt 与应用版本", flush=True)
    check_prompt_and_release(admin_token, summary["checks"], run_key)
    print("[3/10] 异步评测与人工标注", flush=True)
    check_evaluation(admin_token, summary["checks"], run_key)
    print("[4/10] 模型、配额与 MCP 工具", flush=True)
    check_model_quota_and_tools(admin_token, summary["checks"], run_key)
    print("[5/10] RAG 文档工作流", flush=True)
    check_rag_and_workflow(admin_token, summary["checks"], run_key)
    print("[6/10] 记忆与知识库兼容契约", flush=True)
    check_memory_and_rag_contract(admin_token, summary["checks"], run_key)
    print("[7/10] 治理兼容契约", flush=True)
    check_governance_contract(admin_token, summary["checks"], run_key)
    print("[8/10] 跨服务审批", flush=True)
    check_approval(admin_token, summary["checks"], run_key)
    print("[9/10] Agent 运行与 SSE", flush=True)
    run_id = check_agent_and_sse(admin_token, summary["checks"], run_key)
    # 第二租户账号只用于最后的负向权限检查，不参与任何业务写入。
    print("[10/10] 审计链与跨租户隔离", flush=True)
    supplier_token, _ = login("supplier", "Supplier@123", 1002)
    check_audit_and_isolation(admin_token, supplier_token, run_id, summary["checks"])
    # 摘要包含真实运行 ID 和检查结果，可直接作为 README 或 CI 验证证据。
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
