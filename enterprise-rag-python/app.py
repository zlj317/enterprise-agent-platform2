"""
供 Java 平台使用的可选无状态 RAG 能力边车。

当前基线仅提供词法重排序，刻意不保存租户数据、数据库连接或会话状态，
因此任意副本都可以处理请求。OCR、文档解析、向量嵌入、向量存储和 FastMCP
传输仍属于架构文档规划的后续能力；授权、配额和审计始终由 Java 平台负责。
"""

import os
import re

from fastapi import FastAPI
from pydantic import BaseModel, Field

# FastAPI 提供请求校验、OpenAPI 文档和 ASGI 服务入口。
app = FastAPI(title="Enterprise Agent RAG Python Sidecar", version="1.0.0")


class RerankRequest(BaseModel):
    """经过校验的重排序请求体，边界限制与 Java 边车客户端保持一致。"""

    # 在开始评分前拒绝空问题或超出长度限制的问题。
    query: str = Field(min_length=1, max_length=8000)
    # 每个请求使用独立列表，避免共享可变默认值；80 是传输层的候选文档上限。
    documents: list[str] = Field(default_factory=list, max_length=80)
    # 至少返回一条、最多返回二十条重排序结果。
    top_n: int = Field(default=5, ge=1, le=20)


def tokenize(text: str) -> list[str]:
    """将文本转为小写，并拆分 ASCII 单词、数字或单个中日韩字符。"""
    # 中文没有词间空格，因此使用字符词元构建简单的词法检索基线。
    return re.findall(r"[a-z0-9]+|[\u4e00-\u9fff]", text.lower())


def score(query: str, document: str) -> float:
    """基于词项重合和短语加分计算有范围的词法相关度。"""
    # 使用集合忽略词频，避免重复词语主导评分结果。
    query_tokens = set(tokenize(query))
    document_tokens = set(tokenize(document))
    if not query_tokens or not document_tokens:
        # 空文本不提供相关证据，同时必须避免除零错误。
        return 0.0
    overlap = len(query_tokens & document_tokens)
    # 召回率衡量查询覆盖率；精确率用于惩罚内容很长但相关性很弱的文档。
    recall = overlap / len(query_tokens)
    precision = overlap / len(document_tokens)
    # 完整短语包含关系在独立词项重合之外提供少量加分。
    phrase = 0.1 if query.lower() in document.lower() else 0.0
    # 加权证据上限为一，使所有响应处于可预测的评分范围。
    return min(1.0, 0.7 * recall + 0.2 * precision + phrase)


@app.get("/health")
def health():
    """Docker Compose 使用的存活探针，不检查任何下游依赖。"""
    return {"status": "UP", "service": "enterprise-rag-python"}


@app.post("/rerank")
def rerank(request: RerankRequest):
    """对候选文本排序并返回原始索引，供 Java 侧恢复来源信息。"""
    ranked = sorted(
        # 保留每个候选的原始位置，而不是返回模型生成的文本。
        enumerate(request.documents),
        # 先按相关度降序、再按原始索引升序排列，确保同分结果稳定。
        key=lambda item: (-score(request.query, item[1]), item[0]),
    )[: request.top_n]
    return {
        "results": [
            # 保留四位小数足以展示排序，并能减少响应中的无效精度。
            {"index": index, "relevance_score": round(score(request.query, document), 4)}
            for index, document in ranked
        ]
    }


if __name__ == "__main__":
    # 本地开发入口；容器通过 Dockerfile 显式启动 Uvicorn。
    import uvicorn

    # 监听所有网卡以便容器访问，同时允许通过部署环境覆盖主机和端口。
    uvicorn.run(app, host=os.getenv("HOST", "0.0.0.0"), port=int(os.getenv("PORT", "8000")))
