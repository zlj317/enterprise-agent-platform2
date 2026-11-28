#!/usr/bin/env python3
"""
从作为标准源的 H2 演示结构生成 MySQL 和 DM8 SQL 资源文件。

演示结构是唯一需要编辑的源文件。本脚本仅执行保守的文本级方言适配和索引去重，
不能替代发布前在真实 MySQL 8.4 与 DM8 实例上执行生成的迁移脚本。
"""

from pathlib import Path
import re


# 基于当前文件解析路径，使生成器可以从任意工作目录运行。
ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "enterprise-agent-server/src/main/resources/db/demo/schema.sql"
DATA = ROOT / "enterprise-agent-server/src/main/resources/db/demo/data.sql"
# 提取索引标识符，用于抑制重复生成的索引语句。
INDEX_NAMES = re.compile(r"idx_[a-z0-9_]+")


def adapt_sql(text: str, dialect: str) -> str:
    """将标准 H2 DDL 适配为 MySQL 或 DM8，同时保持语句顺序。"""
    lines = []
    # 跟踪当前行是否属于 CREATE TABLE 的字段或约束定义块。
    in_table = False
    # 两个目标数据库都不允许同一模式内出现重复索引名。
    seen_indexes = set()
    for original in text.splitlines():
        # 先规范化语句结束符，确保表定义和索引分支只追加一个分号。
        if original.rstrip().endswith(";"):
            original = original.rstrip()[:-1]
        stripped = original.strip()
        if stripped == ")":
            stripped = ");"
        if dialect == "mysql":
            # MySQL 使用显式文本和时间类型，并且不接受 H2 的索引存在时跳过语法。
            line = original.replace("CREATE INDEX IF NOT EXISTS", "CREATE INDEX")
            line = line.replace("CLOB", "LONGTEXT")
            line = line.replace(" TIMESTAMP(3)", " DATETIME(3)")
            line = line.replace("CURRENT_TIMESTAMP", "CURRENT_TIMESTAMP(3)")
            if stripped.startswith("CREATE INDEX"):
                name = INDEX_NAMES.search(line).group(0)
                if name not in seen_indexes:
                    seen_indexes.add(name)
                    lines.append(line + ";")
                continue
            if stripped == ");" and in_table:
                # 添加 MySQL 表选项前移除最后一个字段后的逗号。
                if lines[-1].rstrip().endswith(","):
                    lines[-1] = lines[-1].rstrip().rstrip(",")
                lines.append(") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;")
                in_table = False
                continue
        else:
            # DM8 在当前基线中保留兼容 H2 的字段语法，但需要使用普通 CREATE INDEX。
            line = original.replace("CREATE INDEX IF NOT EXISTS", "CREATE INDEX")
            if stripped.startswith("CREATE INDEX"):
                name = INDEX_NAMES.search(line).group(0)
                if name not in seen_indexes:
                    seen_indexes.add(name)
                    lines.append(line + ";")
                continue
            if stripped == ");" and in_table:
                if lines[-1].rstrip().endswith(","):
                    lines[-1] = lines[-1].rstrip().rstrip(",")
                lines.append(");")
                in_table = False
                continue
        # 下一个单独的右括号属于当前表定义。
        if stripped.startswith("CREATE TABLE"):
            in_table = True
        lines.append(line.rstrip())
    return "\n".join(lines) + "\n"


def main():
    """读取标准资源文件，适配两个目标数据库并覆盖生成的 SQL 文件。"""
    schema = SOURCE.read_text(encoding="utf-8")
    data = DATA.read_text(encoding="utf-8")
    for dialect in ("mysql", "dm"):
        directory = ROOT / f"enterprise-agent-server/src/main/resources/db/migration/{dialect}"
        directory.mkdir(parents=True, exist_ok=True)
        # 标记生成文件，提示维护人员应编辑标准演示结构而不是生成结果。
        header = "-- 由 enterprise-agent-server/src/main/resources/db/demo/schema.sql 生成\n"
        (directory / "V1__init.sql").write_text(header + adapt_sql(schema, dialect), encoding="utf-8")
        (directory / "V2__demo_data.sql").write_text(
            # 演示凭据和记录不能误用于生产环境，也不能被当作生产初始化数据。
            "-- 可选演示数据，切勿加载到生产租户。\n" + data,
            encoding="utf-8",
        )
    print("Generated MySQL and DM8 migration assets")


if __name__ == "__main__":
    main()
