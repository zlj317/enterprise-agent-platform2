"""
可选 RAG 重排序边车的单元测试。

测试直接调用纯 Python 函数，因此无需 Uvicorn 或正在运行的 Java 后端。
覆盖范围包括双语分词、评分边界、稳定排序和请求限制。
"""

import sys
import unittest
from pathlib import Path

from pydantic import ValidationError

# 允许从仓库根目录执行“python -m unittest discover”，无需安装为软件包。
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import RerankRequest, health, rerank, score, tokenize  # noqa: E402


class TokenizationTests(unittest.TestCase):
    """验证中英文输入共用的词法分词器。"""

    def test_tokenizes_english_and_chinese_text(self):
        # ASCII 单词和数字保持完整，每个中文字符单独成为一个词元。
        self.assertEqual(tokenize("Bench A03 受电弓"), ["bench", "a03", "受", "电", "弓"])

    def test_empty_text_has_no_tokens(self):
        self.assertEqual(tokenize(""), [])


class ScoringTests(unittest.TestCase):
    """验证相关性排序、评分边界和空输入安全性。"""

    def test_relevant_document_scores_higher(self):
        query = "pantograph interlock isolation"
        relevant = "Pantograph interlock requires isolation and verification."
        irrelevant = "The cafeteria opens at noon."

        # 相关术语的评分必须高于无关文本，并且保持在归一化范围内。
        self.assertGreater(score(query, relevant), score(query, irrelevant))
        self.assertLessEqual(score(query, relevant), 1.0)

    def test_empty_inputs_score_zero(self):
        # 任意一侧为空都不存在重合证据，并且不能触发除零错误。
        self.assertEqual(score("", "document"), 0.0)
        self.assertEqual(score("query", ""), 0.0)


class RerankTests(unittest.TestCase):
    """验证接口行为、确定性排序和 Pydantic 请求边界。"""

    def test_reranks_by_relevance_and_returns_original_indexes(self):
        request = RerankRequest(
            query="isolation interlock",
            documents=["unrelated text", "interlock isolation", "isolation interlock"],
            top_n=2,
        )

        results = rerank(request)["results"]

        # 完整短语获得短语加分；返回的索引仍指向输入文档的原始位置。
        self.assertEqual([item["index"] for item in results], [2, 1])
        self.assertGreaterEqual(results[0]["relevance_score"], results[1]["relevance_score"])

    def test_health_reports_service_identity(self):
        self.assertEqual(health(), {"status": "UP", "service": "enterprise-rag-python"})

    def test_request_bounds_are_enforced(self):
        # 空查询、top_n 大于 20 或文档超过 80 篇时，模型校验都必须失败。
        with self.assertRaises(ValidationError):
            RerankRequest(query="", documents=[])
        with self.assertRaises(ValidationError):
            RerankRequest(query="q", documents=[], top_n=21)
        with self.assertRaises(ValidationError):
            RerankRequest(query="q", documents=["document"] * 81)


if __name__ == "__main__":
    unittest.main()
