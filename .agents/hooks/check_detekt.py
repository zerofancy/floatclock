#!/usr/bin/env python3
"""Antigravity Stop hook: run Detekt 2.0 type-resolved analysis on Kotlin files edited in this turn."""

from __future__ import annotations

import json
import os
import subprocess
from pathlib import Path
from urllib.parse import unquote, urlparse

from hook_common import (
    allow,
    collect_edited_workspace_files,
    emit,
    read_stop_payload,
    resolve_workspace_roots,
    should_skip_stop_check,
)

GRADLE_TIMEOUT_SECONDS = 55

# (source directory prefixes relative to project root, Gradle task, SARIF output path)
SOURCE_SET_TARGETS = (
    (
        ("src/desktopMain/", "src/commonMain/"),
        "detektMainDesktop",
        "build/reports/detekt/mainDesktop.sarif",
    ),
    (
        ("src/desktopTest/", "src/commonTest/"),
        "detektTestDesktop",
        "build/reports/detekt/testDesktop.sarif",
    ),
)


def find_project_root(payload: dict) -> Path | None:
    roots, base_dir = resolve_workspace_roots(payload)
    candidates = [Path(r) for r in roots] + [Path(base_dir)]
    for candidate in candidates:
        if (candidate / "gradlew").is_file() or (candidate / "gradlew.bat").is_file():
            return candidate
    return None


def resolve_sarif_uri(uri: str, project_root: Path) -> str:
    if uri.startswith("file://"):
        parsed = urlparse(uri)
        return os.path.realpath(unquote(parsed.path))
    path = Path(uri)
    if path.is_absolute():
        return os.path.realpath(str(path))
    return os.path.realpath(str(project_root / path))


def parse_sarif_findings(
    sarif_path: Path,
    project_root: Path,
    target_real_paths: set[str],
) -> list[tuple[str, int, int, str, str]]:
    if not sarif_path.is_file():
        return []
    try:
        data = json.loads(sarif_path.read_text(encoding="utf-8", errors="replace"))
    except (OSError, json.JSONDecodeError):
        return []

    findings: list[tuple[str, int, int, str, str]] = []
    seen: set[tuple[str, int, int, str, str]] = set()
    root_real = os.path.realpath(str(project_root))

    for run in data.get("runs") or []:
        if not isinstance(run, dict):
            continue
        for item in run.get("results") or []:
            if not isinstance(item, dict):
                continue
            rule_id = str(item.get("ruleId") or "detekt")
            if rule_id.startswith("detekt."):
                rule_id = rule_id[len("detekt."):]
            message = str((item.get("message") or {}).get("text") or "").strip()

            for loc in item.get("locations") or []:
                phys = (loc or {}).get("physicalLocation") or {}
                uri = (phys.get("artifactLocation") or {}).get("uri")
                if not isinstance(uri, str) or not uri:
                    continue
                real_path = resolve_sarif_uri(uri, project_root)
                if real_path not in target_real_paths:
                    continue

                region = phys.get("region") or {}
                start_line = int(region.get("startLine") or 0)
                start_col = int(region.get("startColumn") or 0)
                display_path = os.path.relpath(real_path, root_real)
                entry = (display_path, start_line, start_col, rule_id, message)
                if entry not in seen:
                    seen.add(entry)
                    findings.append(entry)

    return findings


def main() -> int:
    payload = read_stop_payload()
    if payload is None or should_skip_stop_check(payload):
        allow()
        return 0

    project_root = find_project_root(payload)
    if project_root is None:
        allow()
        return 0
    root_real = os.path.realpath(str(project_root))

    edited_kt_paths: set[str] = set()
    tasks_to_run: list[str] = []
    sarif_paths: list[Path] = []

    for real_path, _ in collect_edited_workspace_files(payload):
        if not real_path.endswith(".kt") or not os.path.isfile(real_path):
            continue
        try:
            rel_posix = Path(os.path.relpath(real_path, root_real)).as_posix()
        except ValueError:
            continue

        for prefixes, task_name, sarif_rel in SOURCE_SET_TARGETS:
            if any(rel_posix.startswith(prefix) for prefix in prefixes):
                edited_kt_paths.add(real_path)
                if task_name not in tasks_to_run:
                    tasks_to_run.append(task_name)
                    sarif_paths.append(project_root / sarif_rel)

    if not tasks_to_run:
        allow()
        return 0

    # Remove stale reports so a failed/aborted Gradle run never surfaces old findings.
    for sarif_path in sarif_paths:
        try:
            sarif_path.unlink(missing_ok=True)
        except OSError:
            pass

    gradlew = str(project_root / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    try:
        subprocess.run(
            [gradlew, *tasks_to_run, "--continue", "--console=plain"],
            cwd=str(project_root),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
            timeout=GRADLE_TIMEOUT_SECONDS,
        )
    except (OSError, subprocess.SubprocessError):
        allow()
        return 0

    findings: list[tuple[str, int, int, str, str]] = []
    for sarif_path in sarif_paths:
        findings.extend(parse_sarif_findings(sarif_path, project_root, edited_kt_paths))

    if not findings:
        allow()
        return 0

    findings.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
    details = "\n".join(
        f"- `{path}:{line}:{col}` [{rule}] {msg}"
        for path, line, col, rule, msg in findings
    )
    reason = (
        "Detekt 静态扫描在本次编辑的 Kotlin 文件中发现以下问题：\n"
        f"{details}\n\n"
        "请根据上述静态扫描提示修改对应代码并重新验证后再结束回答。"
    )
    emit({"decision": "continue", "reason": reason})
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
