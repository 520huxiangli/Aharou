#!/usr/bin/env python3
"""校验 core/pure 下的 Kotlin 文件确实不含 Android 依赖。

这些文件的价值就在于「能在裸 JVM 上跑断言」，一旦有人 import android.* 或
androidx.*，它们就只能在 Robolectric 里测——而 Robolectric 在本项目的容器环境里
跑不动（首次要下 190MB、流量网络会 hang），等于把这块的可测性悄悄拿掉了。

用法：python3 scripts/check_pure_logic.py
"""

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PURE_DIR = ROOT / "app/src/main/java/com/aharou/core/pure"

# 一旦出现这些前缀，这个文件就不再是纯逻辑。
BANNED_PREFIXES = (
    "android.",
    "androidx.",
    "com.aharou.feature.",
    "com.aharou.core.util.",   # FileLogger 等工具依赖 android.util.Log
    "com.aharou.core.ui.",
    "dagger.",
    "javax.inject.",
    "kotlinx.android.",
)

IMPORT_RE = re.compile(r"^\s*import\s+([\w.]+)", re.MULTILINE)


def main() -> int:
    if not PURE_DIR.is_dir():
        print(f"[FAIL] 找不到纯逻辑目录：{PURE_DIR.relative_to(ROOT)}")
        return 1

    files = sorted(PURE_DIR.rglob("*.kt"))
    if not files:
        print(f"[WARN] {PURE_DIR.relative_to(ROOT)} 下没有 Kotlin 文件")

    problems = []
    for path in files:
        text = path.read_text(encoding="utf-8")
        for imported in IMPORT_RE.findall(text):
            if imported.startswith(BANNED_PREFIXES):
                problems.append(f"{path.relative_to(ROOT)}: import {imported}")

    if problems:
        print("[FAIL] core/pure 下出现了 Android/框架依赖，这些文件将无法在裸 JVM 上校验：")
        for p in problems:
            print(f"  - {p}")
        print("\n把依赖留在调用方，这里只接收基本类型与异常。")
        return 1

    print(f"[OK] core/pure 纯逻辑校验通过：{len(files)} 个文件无 Android 依赖")
    return 0


if __name__ == "__main__":
    sys.exit(main())
