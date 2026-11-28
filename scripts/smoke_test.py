#!/usr/bin/env python3
"""
针对正在运行的演示后端执行端到端冒烟检查。

通过 BASE_URL 指向刚完成初始化的演示实例。脚本仅使用 Python 标准库，
创建唯一命名的测试文档，验证认证、OAuth 权限范围、提示词编译、工作流控制、
Agent 幂等和审计完整性，最后输出 JSON。
脚本刻意不清理上传记录，以便失败后仍能检查现场数据。
"""

import json
import os
import time
import urllib.error
import urllib.request
import uuid


# 同一套检查可指向本地、Docker Compose 或已部署的测试环境。
BASE_URL = os.getenv("BASE_URL", "http://127.0.0.1:8080").rstrip("/")


def request(method, path, token=None, body=None, raw=None, content_type=None, headers=None):
    """发送一次 HTTP 请求，并返回状态码以及解析后的 JSON 或备用文本。"""
    # 复制调用方请求头，避免添加认证信息时修改可复用的字典。
    request_headers = dict(headers or {})
    if token:
        request_headers["Authorization"] = "Bearer " + token
    if raw is None and body is not None:
        # JSON 请求体使用 UTF-8；多文件上传优先使用传入的原始字节。
        raw = json.dumps(body).encode("utf-8")
        content_type = "application/json"
    if content_type:
        request_headers["Content-Type"] = content_type
    req = urllib.request.Request(BASE_URL + path, data=raw, headers=request_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=90) as response:
            payload = response.read()
            status = response.status
    except urllib.error.HTTPError as error:
        # HTTPError 同样包含响应，读取其响应体以便断言失败时展示接口详情。
        status = error.code
        payload = error.read()
    try:
        return status, json.loads(payload.decode("utf-8")) if payload else None
    except json.JSONDecodeError:
        return status, payload.decode("utf-8", errors="replace")


def expect(method, path, expected=200, **kwargs):
    """断言 HTTP 与 API 调用成功，并拆解平台 ApiResponse.data 响应外壳。"""
    status, payload = request(method, path, **kwargs)
    if status != expected:
        raise AssertionError(f"{method} {path}: expected HTTP {expected}, got {status}: {payload}")
    if isinstance(payload, dict) and "code" in payload and payload["code"] != 0:
        raise AssertionError(f"{method} {path}: API error: {payload}")
    return payload.get("data") if isinstance(payload, dict) and "data" in payload else payload


def multipart_files(files):
    """不依赖第三方 HTTP 库，构建符合标准的多部分请求体。"""
    # 使用唯一边界，避免本次请求内容与其他请求的结束标记意外匹配。
    boundary = "----AgentPlatformSmoke" + uuid.uuid4().hex
    chunks = []
    for name, content in files:
        chunks.extend(
            [
                f"--{boundary}\r\n".encode(),
                f'Content-Disposition: form-data; name="files"; filename="{name}"\r\n'.encode(),
                b"Content-Type: text/plain\r\n\r\n",
                content,
                b"\r\n",
            ]
        )
    # 结束边界后不再附加 Content-Disposition 文件部分。
    chunks.append(f"--{boundary}--\r\n".encode())
    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"


def wait_for(predicate, timeout=60, interval=0.5, description="condition"):
    """轮询最终一致条件，直到条件成立或有界等待时间耗尽。"""
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    raise AssertionError(f"Timed out waiting for {description}; last value: {last}")


def main():
    """按顺序执行演示冒烟流程，首个接口契约失败时立即终止。"""
    # 唯一幂等键和文件名使重复执行不会与已有幂等记录或上传文档冲突。
    run_key = uuid.uuid4().hex
    summary = {}

    # 调用特权接口前先验证管理员密码认证。
    login = expect(
        "POST",
        "/api/v1/auth/login",
        body={"username": "admin", "password": "Admin@123", "tenantId": 1001},
    )
    admin_token = login["token"]
    summary["login"] = True

    # 验证客户端凭据认证，以及机器账号在权限范围内的运行可见性。
    oauth = expect(
        "POST",
        "/api/v1/auth/oauth/token",
        body={"tenantId": 1001, "clientCode": "EDU_CLIENT", "clientSecret": "csa_demo_edu_73f2"},
    )
    oauth_me = expect("GET", "/api/v1/auth/me", token=oauth["accessToken"])
    assert oauth_me["roleCodes"] == "OAUTH_CLIENT"
    oauth_run = expect("GET", "/api/v1/agent/runs/12001", token=oauth["accessToken"])
    assert oauth_run["run_id"] == 12001
    summary["oauth"] = True

    # 第二个 OAuth 客户端用于验证 usage:read 可访问治理用量接口。
    bi = expect(
        "POST",
        "/api/v1/auth/oauth/token",
        body={"tenantId": 1001, "clientCode": "BI_CLIENT", "clientSecret": "csa_demo_bi_29d1"},
    )
    usage = expect("GET", "/api/v1/governance/usage?days=7", token=bi["accessToken"])
    assert "daily" in usage
    summary["oauthScopes"] = True

    # 提示词预览应解析已存储变量，但不能发布版本或修改版本数据。
    compiled = expect(
        "POST",
        "/api/v1/prompts/compile",
        token=admin_token,
        body={
            "templateId": 9201,
            "variables": {
                "question": "受电弓升弓前需要做什么？",
                "context": "断电并验电",
                "tools": "无",
                "device_context": "BENCH-A03",
            },
        },
    )
    assert compiled["ready"] is True and "受电弓" in compiled["content"]
    summary["promptCompile"] = True

    evaluation = expect("GET", "/api/v1/evaluations/runs/17002", token=admin_token)
    assert evaluation["state"] == "SUCCESS"
    summary["evaluation"] = True

    quota = expect("GET", "/api/v1/governance/quota", token=admin_token)
    assert quota["monthly_token_limit"] > 0
    summary["quota"] = True

    # 为每份文档生成足够文本，让异步解析保持运行，便于验证暂停和恢复。
    line = (
        "Railway training safety procedure: confirm isolation, verify absence of voltage, "
        "inspect interlock signals, and report unresolved faults to the equipment engineer. "
    )
    files = []
    prefix = f"smoke-{run_key[:10]}"
    for index in range(16):
        content = (f"Document {index} for {run_key}.\n" + line * 1200).encode("utf-8")
        files.append((f"{prefix}-{index}.txt", content))
    raw, content_type = multipart_files(files)
    # 单次幂等批量上传创建可持久化的任务，后续可独立控制该任务。
    upload = expect(
        "POST",
        "/api/v1/kb/datasets/10001/documents",
        token=admin_token,
        raw=raw,
        content_type=content_type,
        headers={"Idempotency-Key": "smoke-upload-" + run_key},
    )
    task_id = upload["taskId"]
    assert len(upload["documents"]) == len(files)

    paused = expect(
        "POST",
        f"/api/v1/workflows/{task_id}/pause",
        token=admin_token,
        headers={"Idempotency-Key": "smoke-pause-" + run_key},
    )
    assert paused["state"] == "PAUSED", paused

    def parsing_stopped():
        page = expect(
            "GET",
            "/api/v1/kb/datasets/10001/documents?page=1&size=100",
            token=admin_token,
        )
        documents = [item for item in page["records"] if str(item.get("file_name", "")).startswith(prefix)]
        # 等待暂停请求生效，确保没有上传文档仍处于解析或索引状态。
        active = [item for item in documents if item.get("parse_status") in ("PARSING", "INDEXING")]
        return None if active else documents

    documents = wait_for(parsing_stopped, timeout=15, description="paused document parsing")
    assert len(documents) == len(files)
    assert all(str(item.get("task_id")) == str(task_id) for item in documents)

    # 恢复后任务可能很快完成，因此响应中可能直接出现终态。
    resumed = expect(
        "POST",
        f"/api/v1/workflows/{task_id}/resume",
        token=admin_token,
        headers={"Idempotency-Key": "smoke-resume-" + run_key},
    )
    assert resumed["state"] in ("RUNNING", "SUCCESS", "PARTIAL_SUCCESS")

    def task_finished():
        detail = expect("GET", f"/api/v1/workflows/{task_id}", token=admin_token)
        return detail if detail["state"] in ("SUCCESS", "PARTIAL_SUCCESS", "FAILED", "CANCELLED") else None

    finished = wait_for(task_finished, timeout=90, description="document task completion")
    assert finished["state"] == "SUCCESS", finished
    assert finished["progress"] == 100
    assert all(item["parse_status"] == "READY" for item in finished["documents"])
    summary["workflow"] = {"taskId": task_id, "documents": len(files), "state": finished["state"]}

    # 每次创建独立的大文档任务验证取消路径，避免重复执行时消耗固定演示任务。
    cancel_raw, cancel_type = multipart_files([
        (prefix + "-cancel.txt", ("Cancellation workflow for " + run_key + ".\n" + line * 6000).encode("utf-8"))
    ])
    cancel_upload = expect(
        "POST",
        "/api/v1/kb/datasets/10001/documents",
        token=admin_token,
        raw=cancel_raw,
        content_type=cancel_type,
        headers={"Idempotency-Key": "smoke-cancel-upload-" + run_key},
    )
    cancel_task_id = cancel_upload["taskId"]
    paused_cancel = expect(
        "POST",
        f"/api/v1/workflows/{cancel_task_id}/pause",
        token=admin_token,
        headers={"Idempotency-Key": "smoke-cancel-pause-" + run_key},
    )
    assert paused_cancel["state"] == "PAUSED", paused_cancel
    cancelled = expect(
        "POST",
        f"/api/v1/workflows/{cancel_task_id}/cancel",
        token=admin_token,
        headers={"Idempotency-Key": "smoke-cancel-" + run_key},
    )
    assert cancelled["state"] == "CANCELLED"
    summary["workflowCancel"] = {"taskId": cancel_task_id, "state": cancelled["state"]}

    # 创建运行时传入不存在的会话必须返回 404，不能产生孤立消息。
    missing_session_status, _ = request(
        "POST",
        "/api/v1/agent/runs",
        token=admin_token,
        body={"appId": 8001, "sessionId": 999999999999, "question": "session validation"},
        headers={"Idempotency-Key": "smoke-missing-session-" + run_key},
    )
    assert missing_session_status == 404, missing_session_status
    summary["missingSession404"] = True

    # 执行真实 Agent 运行，并要求返回引用以及已持久化的用户与助手消息对。
    run = expect(
        "POST",
        "/api/v1/agent/runs",
        token=admin_token,
        body={"appId": 8001, "question": "受电弓升弓前必须完成哪些安全检查？"},
        headers={"Idempotency-Key": "smoke-agent-" + run_key},
    )
    assert run["state"] == "SUCCESS", run
    assert run["citations"], run
    messages = expect(
        "GET",
        f"/api/v1/agent/sessions/{run['sessionId']}/messages",
        token=admin_token,
    )
    assert len(messages) == 2, messages
    # 相同用户、应用和幂等键重复请求时必须重放原运行，不能重复计费。
    repeated = expect(
        "POST",
        "/api/v1/agent/runs",
        token=admin_token,
        body={"appId": 8001, "question": "受电弓升弓前必须完成哪些安全检查？"},
        headers={"Idempotency-Key": "smoke-agent-" + run_key},
    )
    assert repeated["runId"] == run["runId"]
    summary["agentRun"] = {
        "runId": run["runId"],
        "citations": len(run["citations"]),
        "messages": len(messages),
        "idempotent": True,
    }

    # 所有前置写入完成后，重新计算整个租户的审计链。
    audit = expect("GET", "/api/v1/governance/audit/verify", token=admin_token)
    assert audit["valid"] is True, audit
    summary["audit"] = {"valid": audit["valid"], "checked": audit["checked"]}

    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
