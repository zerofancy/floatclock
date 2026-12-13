#!/usr/bin/env python3
"""Antigravity Stop hook: enforce a 500-line limit on files edited in this turn."""

from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Any

MAX_LINES = 500
MAX_CONTINUATIONS = 3
BINARY_CHECK_BYTES = 8192

EDIT_TOOLS = frozenset({
    "edit_file",
    "write_file",
    "write_to_file",
    "replace_file_content",
    "multi_replace_file_content",
    "patch_file",
    "apply_patch",
    "create_file",
    "notebook_edit",
})

PATH_ARG_KEYS = (
    "Path",
    "path",
    "TargetFile",
    "target_file",
    "file_path",
    "FilePath",
    "filepath",
    "AbsolutePath",
    "absolute_path",
    "notebook_path",
)


def emit(result: dict[str, Any]) -> None:
    sys.stdout.write(json.dumps(result, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def allow() -> None:
    emit({"decision": "allow"})


def decode_arg_string(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text:
        return None
    if len(text) >= 2 and text[0] == '"' and text[-1] == '"':
        try:
            decoded = json.loads(text)
            if isinstance(decoded, str):
                text = decoded.strip()
        except json.JSONDecodeError:
            pass
    return text or None


def extract_path_from_tool_call(tool_call: dict[str, Any]) -> str | None:
    raw_name = tool_call.get("name")
    if not isinstance(raw_name, str):
        return None
    name = raw_name.strip().lower()
    if name.startswith("cortex_step_type_"):
        name = name[len("cortex_step_type_"):]
    if name not in EDIT_TOOLS:
        return None

    args = tool_call.get("args")
    if isinstance(args, str):
        try:
            args = json.loads(args)
        except json.JSONDecodeError:
            return None
    if not isinstance(args, dict):
        return None

    for key in PATH_ARG_KEYS:
        if key in args:
            path = decode_arg_string(args[key])
            if path:
                return path
    return None


def load_full_line(full_transcript_path: Path, line_number: int) -> dict[str, Any] | None:
    if not full_transcript_path.is_file():
        return None
    try:
        with full_transcript_path.open("r", encoding="utf-8", errors="replace") as fh:
            for idx, raw_line in enumerate(fh, start=1):
                if idx == line_number:
                    return json.loads(raw_line)
    except (OSError, json.JSONDecodeError):
        return None
    return None


def collect_paths_from_transcript(transcript_path: Path) -> list[str]:
    full_transcript_path = transcript_path.with_name("transcript_full.jsonl")
    turn_entries: list[tuple[int, dict[str, Any]]] = []

    with transcript_path.open("r", encoding="utf-8", errors="replace") as fh:
        for line_number, raw_line in enumerate(fh, start=1):
            raw_line = raw_line.strip()
            if not raw_line:
                continue
            try:
                entry = json.loads(raw_line)
            except json.JSONDecodeError:
                continue
            if not isinstance(entry, dict):
                continue

            entry_type = entry.get("type")
            source = entry.get("source", "USER_EXPLICIT")
            if entry_type == "USER_INPUT" and source == "USER_EXPLICIT":
                turn_entries.clear()
                continue

            turn_entries.append((line_number, entry))

    edited_paths: list[str] = []
    for line_number, entry in turn_entries:
        truncated_fields = entry.get("truncated_fields")
        if isinstance(truncated_fields, list) and "tool_calls" in truncated_fields:
            full_entry = load_full_line(full_transcript_path, line_number)
            if isinstance(full_entry, dict):
                entry = full_entry

        tool_calls = entry.get("tool_calls")
        if not isinstance(tool_calls, list):
            continue
        for tool_call in tool_calls:
            if not isinstance(tool_call, dict):
                continue
            path = extract_path_from_tool_call(tool_call)
            if path:
                edited_paths.append(path)

    return edited_paths


def collect_paths_from_git(base_dir: str) -> list[str]:
    try:
        proc = subprocess.run(
            ["git", "status", "--porcelain", "-z"],
            cwd=base_dir,
            capture_output=True,
            check=False,
            timeout=5,
        )
    except (OSError, subprocess.SubprocessError):
        return []
    if proc.returncode != 0:
        return []

    paths: list[str] = []
    entries = proc.stdout.decode("utf-8", errors="replace").split("\0")
    i = 0
    while i < len(entries):
        item = entries[i]
        i += 1
        if len(item) < 4:
            continue
        status = item[:2]
        path = item[3:]
        if "R" in status or "C" in status:
            # In -z output, the original path follows the new path entry.
            i += 1
        if "D" in status:
            continue
        if path:
            paths.append(os.path.join(base_dir, path))
    return paths


def is_within_roots(real_path: str, roots: list[str]) -> str | None:
    for root in roots:
        try:
            if os.path.commonpath([real_path, root]) == root:
                return root
        except ValueError:
            continue
    return None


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


def resolve_workspace_roots(payload: dict[str, Any]) -> tuple[list[str], str]:
    raw_roots = payload.get("workspacePaths")
    cwd = payload.get("cwd") if isinstance(payload.get("cwd"), str) else ""
    roots: list[str] = []

    if isinstance(raw_roots, list):
        for item in raw_roots:
            if isinstance(item, str) and item.strip():
                roots.append(os.path.realpath(item))

    if not roots and cwd.strip():
        roots.append(os.path.realpath(cwd))

    base_dir = os.path.realpath(cwd) if cwd.strip() else (roots[0] if roots else os.getcwd())
    return roots, base_dir


def main() -> int:
    raw_input = sys.stdin.read()
    if not raw_input.strip():
        allow()
        return 0

    try:
        payload = json.loads(raw_input)
    except json.JSONDecodeError:
        allow()
        return 0

    if not isinstance(payload, dict):
        allow()
        return 0

    termination_reason = payload.get("terminationReason", "")
    if termination_reason and termination_reason != "NO_TOOL_CALL":
        allow()
        return 0

    if payload.get("fullyIdle") is False:
        allow()
        return 0

    execution_num = int(payload.get("executionNum") or 0)
    if execution_num >= MAX_CONTINUATIONS:
        allow()
        return 0

    roots, base_dir = resolve_workspace_roots(payload)
    transcript_raw = payload.get("transcriptPath")
    candidate_paths: list[str] = []

    if isinstance(transcript_raw, str) and transcript_raw.strip():
        transcript_path = Path(transcript_raw)
        if transcript_path.is_file():
            try:
                candidate_paths = collect_paths_from_transcript(transcript_path)
            except OSError:
                candidate_paths = []
        else:
            candidate_paths = collect_paths_from_git(base_dir)
    else:
        candidate_paths = collect_paths_from_git(base_dir)

    seen_real_paths: set[str] = set()
    violations: list[tuple[str, int]] = []

    for raw_path in candidate_paths:
        full_path = raw_path if os.path.isabs(raw_path) else os.path.join(base_dir, raw_path)
        real_path = os.path.realpath(full_path)
        if real_path in seen_real_paths:
            continue
        seen_real_paths.add(real_path)

        matched_root = is_within_roots(real_path, roots) if roots else None
        if roots and matched_root is None:
            continue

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
