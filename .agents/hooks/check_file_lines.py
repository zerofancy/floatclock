#!/usr/bin/env python3
"""Antigravity Stop hook: enforce a 500-line limit on files edited in this turn."""

from __future__ import annotations

import os

from hook_common import (
    allow,
    collect_edited_workspace_files,
    emit,
    read_stop_payload,
    should_skip_stop_check,
)

MAX_LINES = 500
BINARY_CHECK_BYTES = 8192


def count_text_lines(file_path: str) -> int | None:
    try:
        if not os.path.isfile(file_path):
            return None
        with open(file_path, "rb") as fh:
            sample = fh.read(BINARY_CHECK_BYTES)
            if b"\x00" in sample:
                return None
            rest = fh.read()
        data = sample + rest
    except OSError:
        return None

    text = data.decode("utf-8", errors="replace")
    return len(text.splitlines())


def main() -> int:
    payload = read_stop_payload()
    if payload is None or should_skip_stop_check(payload):
        allow()
        return 0

    violations: list[tuple[str, int]] = []
    for real_path, matched_root in collect_edited_workspace_files(payload):
        line_count = count_text_lines(real_path)
        if line_count is None or line_count <= MAX_LINES:
            continue

        display_path = (
            os.path.relpath(real_path, matched_root) if matched_root else real_path
        )
        violations.append((display_path, line_count))

    if not violations:
        allow()
        return 0

    details = "\n".join(
        f"- `{path}`（当前 {count} 行，超过 {MAX_LINES} 行限制）"
        for path, count in violations
    )
    reason = (
        f"检测到本次修改编辑过的以下文件行数超过 {MAX_LINES} 行：\n"
        f"{details}\n\n"
        f"请对上述文件进行重构、拆分或精简，确保所有本次编辑过的文件均不超过 {MAX_LINES} 行后再结束回答。"
    )
    emit({"decision": "continue", "reason": reason})
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
