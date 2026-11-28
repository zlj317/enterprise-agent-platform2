#!/usr/bin/env python3
"""通过 Nacos Open API 导入本目录 YAML；仅使用 Python 标准库。"""
from pathlib import Path
import base64
import os
from urllib.parse import urlencode
from urllib.request import Request, urlopen

# 配置文件目录固定在脚本旁边，保证从任意工作目录启动结果一致。
CONFIG_DIR = Path(__file__).resolve().parent
# 默认使用 Nacos 公开命名空间和 DEFAULT_GROUP，可通过环境变量覆盖。
SERVER = os.getenv("NACOS_SERVER_ADDR", "http://nacos:8848").rstrip("/")
NAMESPACE = os.getenv("NACOS_NAMESPACE", "")
GROUP = os.getenv("NACOS_GROUP", "DEFAULT_GROUP")
USERNAME = os.getenv("NACOS_USERNAME", "")
PASSWORD = os.getenv("NACOS_PASSWORD", "")


def publish(path: Path) -> None:
    """以文件名作为 dataId 发布单个 YAML 配置。"""
    # Nacos 表单接口要求 application/x-www-form-urlencoded 编码。
    fields = {
        "dataId": path.name,
        "group": GROUP,
        "namespaceId": NAMESPACE,
        "content": path.read_text(encoding="utf-8"),
        "type": "yaml",
    }
    headers = {"Content-Type": "application/x-www-form-urlencoded"}
    # 开启 Nacos 鉴权时使用 Basic Auth；默认演示部署不启用鉴权。
    if USERNAME:
        credentials = base64.b64encode(f"{USERNAME}:{PASSWORD}".encode()).decode()
        headers["Authorization"] = f"Basic {credentials}"
    request = Request(f"{SERVER}/nacos/v1/cs/configs", data=urlencode(fields).encode(), headers=headers)
    # 非 2xx 立即失败，让 Compose 初始化任务保持非零退出码。
    with urlopen(request, timeout=15) as response:
        if response.status != 200:
            raise RuntimeError(f"Nacos publish failed: {path.name} HTTP {response.status}")
    print(f"Imported {path.name}")


def main() -> None:
    """按文件名顺序导入全部配置，便于日志定位失败项。"""
    for config in sorted(CONFIG_DIR.glob("*.yaml")):
        publish(config)


if __name__ == "__main__":
    main()
