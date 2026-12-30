#!/usr/bin/env python3
"""提示词常驻预算门禁：统计顶层 `NN-*.md` 以及普通会话实际每轮注入的隐藏常驻开销。

检查项：
- 单个常驻片段不得超过 PER_FILE_LIMIT 字符；
- 顶层常驻片段与普通会话真实常驻总计（含 agent/memory-discipline.md 与内置规则摘要索引）均不得超过 TOTAL_LIMIT 字符。

其余 `agent/` 片段按场景注入，不计入常驻预算，仅打印规模供参考。

用法：python3 scripts/check_prompt_budget.py
退出码：0 通过 / 1 超限。
"""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PROMPTS = ROOT / "app/src/main/assets/prompts"
RULES = ROOT / "app/src/main/assets/rules"
MEMORY_DISCIPLINE = PROMPTS / "agent/memory-discipline.md"

# 上限按当前规模留出余量后固定：涨到这些数说明该拆片段或删冗余，
# 而不是每次发版顺手加几句进去。
PER_FILE_LIMIT = 14000
TOTAL_LIMIT = 24000

LEADING_COMMENT = re.compile(r"^<!--\s*(.*?)\s*-->\s*")
INDEX_HEADER = "按需规则 (rules)（名称: 何时使用）："
INDEX_FOOTER = "\n本轮已注入的规则直接遵循。仅当 `loadRule` 本轮可用时，才按清单名称补取其余匹配规则。"


def char_count(path: Path) -> int:
    return len(path.read_text(encoding="utf-8"))


def rules_index_chars() -> tuple[int, int]:
    if not RULES.is_dir():
        return 0, 0
    files = sorted(RULES.glob("*.md"))
    if not files:
        return 0, 0
    lines = [INDEX_HEADER]
    for path in files:
        first = path.read_text(encoding="utf-8").splitlines()[:1]
        summary = ""
        if first:
            match = LEADING_COMMENT.match(first[0].strip())
            if match:
                summary = match.group(1).strip()
        lines.append(f"- {path.stem}: {summary or '（无摘要）'}")
    return len(files), len("\n".join(lines) + INDEX_FOOTER)


def main() -> int:
    if not PROMPTS.is_dir():
        print(f"[FAIL] 找不到提示词目录：{PROMPTS}")
        return 1

    always = sorted(PROMPTS.glob("*.md"))
    if not always:
        print("[FAIL] 常驻提示词一个都没有，检查路径是否写错")
        return 1

    problems: list[str] = []
    total = 0
    print("常驻片段（每轮注入）：")
    for path in always:
        size = char_count(path)
        total += size
        flag = ""
        if size > PER_FILE_LIMIT:
            flag = f"  [FAIL] 超过单文件上限 {PER_FILE_LIMIT}"
            problems.append(f"{path.name} 有 {size} 字符，超过单文件上限 {PER_FILE_LIMIT}")
        print(f"  {size:7d}  {path.name}{flag}")
    print(f"  {total:7d}  顶层常驻合计")

    memory_chars = char_count(MEMORY_DISCIPLINE) if MEMORY_DISCIPLINE.is_file() else 0
    rule_count, rule_index_chars = rules_index_chars()
    effective_total = total + memory_chars + rule_index_chars
    print("\n普通会话隐性常驻（每轮随系统提示词注入）：")
    print(f"  {memory_chars:7d}  agent/memory-discipline.md")
    print(f"  {rule_index_chars:7d}  内置按需规则摘要索引（{rule_count} 份）")
    print(f"  {effective_total:7d}  真实常驻总计")

    if total > TOTAL_LIMIT:
        problems.append(f"常驻片段合计 {total} 字符，超过总量上限 {TOTAL_LIMIT}")
    if effective_total > TOTAL_LIMIT:
        problems.append(f"真实常驻总计 {effective_total} 字符，超过总量上限 {TOTAL_LIMIT}")

    on_demand = sorted((PROMPTS / "agent").glob("*.md"))
    if on_demand:
        on_demand_total = sum(char_count(p) for p in on_demand)
        print(f"\n场景片段：{len(on_demand)} 个，合计 {on_demand_total} 字符（除 memory-discipline 外按场景注入）")

    if problems:
        print("\n[FAIL] 提示词预算超限：")
        for item in problems:
            print(f"  - {item}")
        return 1

    print(f"\n[OK] 顶层常驻 {total} / {TOTAL_LIMIT}，真实常驻 {effective_total} / {TOTAL_LIMIT} 字符，单文件均未超过 {PER_FILE_LIMIT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
