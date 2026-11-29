#!/usr/bin/env python3
"""校验内置工具的契约一致性（只输出问题清单，不自动改代码）。

查三类容易漏、漏了也不报错的问题：

1. 工具名重复：后注册的会静默覆盖前者，模型看到的是「一个工具少了一半能力」。
2. 声明了 REQUIRE 确认、却没声明 capabilities：权限引擎拿不到风险类别，
   审计与远程动作白名单会少一层依据。
3. 设备/宿主命令类工具没声明读写能力：这类工具越权时不会有任何提示。

用法：python3 scripts/check_tool_contract.py
"""

import re
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TOOL_DIR = ROOT / "app/src/main/java/com/aharou/feature/agent/domain/tool"

# 必须声明设备/命令能力的工具（按类名）。
DEVICE_TOOLS = {"VdTool", "A11yTool", "ShizukuTool", "DeviceTool", "OpenAppTool", "PhoneCallTool"}
DEVICE_CAPABILITIES = {"READ_DEVICE_DATA", "MODIFY_DEVICE_STATE", "EXECUTE_COMMANDS"}

CLASS_RE = re.compile(r"^class\s+(\w+)\b([^{]*?):\s*(?:[\w.]+\.)?AgentTool\s*\(\s*\)\s*\{", re.MULTILINE | re.DOTALL)
NAME_RE = re.compile(r"override\s+val\s+name\s*(?::\s*String\s*)?=\s*\"([^\"]+)\"")
CAPS_RE = re.compile(r"capabilities\s*=\s*setOf\s*\(([^)]*)\)", re.DOTALL)
ASK_RE = re.compile(r"permissionPolicy\s*=\s*(?:[\w.]+\.)?ToolPermissionPolicy\.ASK")


def iter_classes(text: str):
    """按 AgentTool 子类切块：从 class 声明到下一个顶层 class 之前。"""
    matches = list(CLASS_RE.finditer(text))
    for i, m in enumerate(matches):
        start = m.start()
        end = matches[i + 1].start() if i + 1 < len(matches) else len(text)
        yield m.group(1), text[start:end]


def main() -> int:
    if not TOOL_DIR.is_dir():
        print(f"[FAIL] 找不到工具目录：{TOOL_DIR.relative_to(ROOT)}")
        return 1

    names = defaultdict(list)
    problems = []
    checked = 0

    for path in sorted(TOOL_DIR.rglob("*.kt")):
        text = path.read_text(encoding="utf-8")
        if "AgentTool" not in text:
            continue
        for cls, body in iter_classes(text):
            checked += 1
            rel = path.relative_to(ROOT)

            name_match = NAME_RE.search(body)
            if name_match:
                names[name_match.group(1)].append(f"{rel}:{cls}")

            caps_match = CAPS_RE.search(body)
            caps = set(re.findall(r"ToolCapability\.(\w+)", caps_match.group(1))) if caps_match else set()

            if ASK_RE.search(body) and not caps:
                problems.append(f"{rel}:{cls} 声明了 ASK 但没有 capabilities")

            if cls in DEVICE_TOOLS:
                # 能力可以由 capabilities 静态声明，也可以在 effectiveCapabilities 里
                # 按 action 动态给出（如 phone_call 的 dial/hangup），两者都算数。
                declared = set(re.findall(r"ToolCapability\.(\w+)", body))
                if not (declared & DEVICE_CAPABILITIES):
                    problems.append(
                        f"{rel}:{cls} 是设备/宿主命令类工具，但没有任何位置声明 "
                        f"{'/'.join(sorted(DEVICE_CAPABILITIES))} 中的能力"
                    )

    for name, owners in sorted(names.items()):
        if len(owners) > 1:
            problems.append(f"工具名 '{name}' 重复：{', '.join(owners)}")

    if problems:
        print(f"[FAIL] 工具契约检查发现 {len(problems)} 个问题：")
        for p in problems:
            print(f"  - {p}")
        return 1

    print(f"[OK] 工具契约校验通过：{checked} 个 AgentTool 子类，{len(names)} 个唯一工具名")
    return 0


if __name__ == "__main__":
    sys.exit(main())
