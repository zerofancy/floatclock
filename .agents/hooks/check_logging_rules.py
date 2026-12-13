#!/usr/bin/env python3
"""Antigravity Stop hook: static logging convention checks for Kotlin & native files edited in this turn."""

from __future__ import annotations

import os
import re
from pathlib import Path

from hook_common import (
    allow,
    collect_edited_workspace_files,
    emit,
    read_stop_payload,
    resolve_workspace_roots,
    should_skip_stop_check,
)

NATIVE_EXTENSIONS = frozenset({".m", ".mm", ".c", ".cc", ".cpp", ".h", ".hpp"})
SIMPLE_LOGGER_NAME_RE = re.compile(r'^"[A-Z][A-Za-z0-9_]*"$')
LOGGER_FACTORY_CALL_RE = re.compile(r'\bLoggerFactory\s*\.\s*getLogger\s*\(')
LOGGER_CALL_RE = re.compile(r'\blogger\s*\.\s*(trace|debug|info|warn|error)\s*\(')
MANUAL_PREFIX_RE = re.compile(
    r'^\s*\[(floatclock|trace|debug|info|warn|warning|error)\b',
    re.IGNORECASE,
)
EXCEPTION_MESSAGE_ARG_RE = re.compile(
    r'\b(?:e|ex|err|error|exception|failure|throwable|cause|it)\??\.message\b'
)
NATIVE_LOG_CALL_RE = re.compile(r'\b(printf|fprintf|NSLog)\s*\(')


def strip_comments_preserve_lines(source: str, mask_strings: bool = False) -> str:
    """Replace // and /* */ comments (and optionally strings) with spaces while preserving newlines."""
    out: list[str] = []
    i = 0
    n = len(source)
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""

        # Line comment
        if ch == "/" and nxt == "/":
            out.append("  ")
            i += 2
            while i < n and source[i] != "\n":
                out.append(" ")
                i += 1
            continue

        # Block comment
        if ch == "/" and nxt == "*":
            out.append("  ")
            i += 2
            while i < n:
                if source[i] == "*" and i + 1 < n and source[i + 1] == "/":
                    out.append("  ")
                    i += 2
                    break
                out.append("\n" if source[i] == "\n" else " ")
                i += 1
            continue

        # Triple-quoted Kotlin string literal
        if source[i : i + 3] == '"""':
            out.append("   " if mask_strings else '"""')
            i += 3
            while i < n:
                if source[i : i + 3] == '"""':
                    out.append("   " if mask_strings else '"""')
                    i += 3
                    break
                c = source[i]
                out.append("\n" if (mask_strings and c == "\n") else (" " if mask_strings else c))
                i += 1
            continue

        # Regular double-quoted string literal
        if ch == '"':
            out.append(" " if mask_strings else '"')
            i += 1
            while i < n:
                c = source[i]
                if c == "\\" and i + 1 < n:
                    out.append("  " if mask_strings else source[i : i + 2])
                    i += 2
                    continue
                if c == '"':
                    out.append(" " if mask_strings else '"')
                    i += 1
                    break
                out.append("\n" if (mask_strings and c == "\n") else (" " if mask_strings else c))
                i += 1
            continue

        # Char literal
        if ch == "'":
            out.append(" " if mask_strings else "'")
            i += 1
            while i < n:
                c = source[i]
                if c == "\\" and i + 1 < n:
                    out.append("  " if mask_strings else source[i : i + 2])
                    i += 2
                    continue
                if c == "'":
                    out.append(" " if mask_strings else "'")
                    i += 1
                    break
                out.append("\n" if (mask_strings and c == "\n") else (" " if mask_strings else c))
                i += 1
            continue

        out.append(ch)
        i += 1
    return "".join(out)


def find_matching_paren(source: str, open_idx: int) -> int | None:
    """Given index of '(', return index of its matching ')' respecting strings and nesting."""
    depth = 0
    i = open_idx
    n = len(source)
    while i < n:
        if source[i : i + 3] == '"""':
            i += 3
            end = source.find('"""', i)
            if end == -1:
                return None
            i = end + 3
            continue
        ch = source[i]
        if ch == '"':
            i += 1
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if source[i] == '"':
                    i += 1
                    break
                i += 1
            continue
        if ch == "'":
            i += 1
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if source[i] == "'":
                    i += 1
                    break
                i += 1
            continue
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return None


def split_top_level_args(arg_text: str) -> list[str]:
    args: list[str] = []
    start = 0
    paren = bracket = brace = 0
    i = 0
    n = len(arg_text)
    while i < n:
        if arg_text[i : i + 3] == '"""':
            end = arg_text.find('"""', i + 3)
            i = n if end == -1 else end + 3
            continue
        ch = arg_text[i]
        if ch in ('"', "'"):
            quote = ch
            i += 1
            while i < n:
                if arg_text[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if arg_text[i] == quote:
                    i += 1
                    break
                i += 1
            continue
        if ch == "(":
            paren += 1
        elif ch == ")":
            paren -= 1
        elif ch == "[":
            bracket += 1
        elif ch == "]":
            bracket -= 1
        elif ch == "{":
            brace += 1
        elif ch == "}":
            brace -= 1
        elif ch == "," and paren == 0 and bracket == 0 and brace == 0:
            part = arg_text[start:i].strip()
            if part:
                args.append(part)
            start = i + 1
        i += 1
    tail = arg_text[start:].strip()
    if tail:
        args.append(tail)
    return args


def has_string_interpolation(expr: str) -> bool:
    """Detect unescaped $ident or ${...} inside Kotlin string literals."""
    i = 0
    n = len(expr)
    while i < n:
        if expr[i : i + 3] == '"""':
            i += 3
            while i < n and expr[i : i + 3] != '"""':
                if expr[i] == "$" and i + 1 < n and (expr[i + 1] == "{" or expr[i + 1].isalpha() or expr[i + 1] == "_"):
                    return True
                i += 1
            i += 3
            continue
        if expr[i] == '"':
            i += 1
            while i < n:
                if expr[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if expr[i] == '"':
                    i += 1
                    break
                if expr[i] == "$" and i + 1 < n and (expr[i + 1] == "{" or expr[i + 1].isalpha() or expr[i + 1] == "_"):
                    return True
                i += 1
            continue
        i += 1
    return False


def has_top_level_plus(expr: str) -> bool:
    paren = bracket = brace = 0
    i = 0
    n = len(expr)
    while i < n:
        if expr[i : i + 3] == '"""':
            end = expr.find('"""', i + 3)
            i = n if end == -1 else end + 3
            continue
        ch = expr[i]
        if ch in ('"', "'"):
            quote = ch
            i += 1
            while i < n:
                if expr[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if expr[i] == quote:
                    i += 1
                    break
                i += 1
            continue
        if ch == "(":
            paren += 1
        elif ch == ")":
            paren -= 1
        elif ch == "[":
            bracket += 1
        elif ch == "]":
            bracket -= 1
        elif ch == "{":
            brace += 1
        elif ch == "}":
            brace -= 1
        elif ch == "+" and paren == 0 and bracket == 0 and brace == 0:
            return True
        i += 1
    return False


def unquote_simple_string(expr: str) -> str | None:
    s = expr.strip()
    if len(s) >= 6 and s.startswith('"""') and s.endswith('"""'):
        return s[3:-3]
    if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
        return s[1:-1]
    return None


def line_number_at(text: str, index: int) -> int:
    return text.count("\n", 0, index) + 1


def check_kotlin_file(display_path: str, content: str) -> list[tuple[str, int, str]]:
    findings: list[tuple[str, int, str]] = []
    cleaned = strip_comments_preserve_lines(content, mask_strings=False)
    lines = cleaned.splitlines()

    # 1. LoggerFactory.getLogger(...) checks
    for match in LOGGER_FACTORY_CALL_RE.finditer(cleaned):
        open_idx = match.end() - 1
        close_idx = find_matching_paren(cleaned, open_idx)
        if close_idx is None:
            continue
        line_no = line_number_at(cleaned, match.start())
        arg = cleaned[open_idx + 1 : close_idx].strip()

        if not SIMPLE_LOGGER_NAME_RE.match(arg):
            findings.append((
                display_path,
                line_no,
                'LoggerFactory.getLogger 参数必须是固定简单类名字符串字面量（如 "SingleInstanceChecker"），禁止带包名或通过反射/变量推导。',
            ))

        decl_line = lines[line_no - 1] if 0 < line_no <= len(lines) else ""
        if re.search(r'\b(val|var)\s+\w+\s*(?::[^=]+)?=\s*LoggerFactory\s*\.', decl_line):
            if not re.search(r'\bprivate\b', decl_line):
                findings.append((
                    display_path,
                    line_no,
                    "logger 必须声明为类或文件级的 private 属性。",
                ))

    # 2. logger.<level>(...) checks
    for match in LOGGER_CALL_RE.finditer(cleaned):
        open_idx = match.end() - 1
        close_idx = find_matching_paren(cleaned, open_idx)
        if close_idx is None:
            continue
        line_no = line_number_at(cleaned, match.start())
        args = split_top_level_args(cleaned[open_idx + 1 : close_idx])
        if not args:
            continue

        msg_arg = args[0]
        if has_string_interpolation(msg_arg):
            findings.append((
                display_path,
                line_no,
                '日志消息禁止使用字符串插值（$），请改用 SLF4J "{}" 占位符传参。',
            ))
        if has_top_level_plus(msg_arg):
            findings.append((
                display_path,
                line_no,
                '日志消息禁止使用字符串拼接（+），请改用 SLF4J "{}" 占位符传参。',
            ))

        literal_msg = unquote_simple_string(msg_arg)
        if literal_msg is not None and MANUAL_PREFIX_RE.match(literal_msg):
            findings.append((
                display_path,
                line_no,
                "日志消息不要手工添加 [FloatClock] 或日志级别等前缀（已由 logback.xml 统一格式化）。",
            ))

        for arg in args[1:]:
            if EXCEPTION_MESSAGE_ARG_RE.search(arg):
                findings.append((
                    display_path,
                    line_no,
                    "捕获异常时不要只记录 exception.message，请直接将异常对象作为最后一个参数传入以保留堆栈。",
                ))
                break

    return findings


def check_native_file(display_path: str, content: str) -> list[tuple[str, int, str]]:
    findings: list[tuple[str, int, str]] = []
    cleaned = strip_comments_preserve_lines(content, mask_strings=True)
    for match in NATIVE_LOG_CALL_RE.finditer(cleaned):
        line_no = line_number_at(cleaned, match.start())
        fn = match.group(1)
        findings.append((
            display_path,
            line_no,
            f"禁止在原生业务代码中使用 {fn}() 打印应用日志；请将 JNI 错误传播给 Kotlin 调用方由 SLF4J 记录。",
        ))
    return findings


def main() -> int:
    payload = read_stop_payload()
    if payload is None or should_skip_stop_check(payload):
        allow()
        return 0

    roots, base_dir = resolve_workspace_roots(payload)
    root_real = roots[0] if roots else os.path.realpath(base_dir)
    findings: list[tuple[str, int, str]] = []

    for real_path, matched_root in collect_edited_workspace_files(payload):
        if not os.path.isfile(real_path):
            continue
        base_root = matched_root or root_real
        try:
            rel_posix = Path(os.path.relpath(real_path, base_root)).as_posix()
        except ValueError:
            continue

        ext = Path(real_path).suffix.lower()
        if rel_posix.startswith(("src/desktopMain/", "src/commonMain/")) and ext == ".kt":
            try:
                content = Path(real_path).read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            findings.extend(check_kotlin_file(rel_posix, content))
        elif rel_posix.startswith("src/desktopMain/native/") and ext in NATIVE_EXTENSIONS:
            try:
                content = Path(real_path).read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            findings.extend(check_native_file(rel_posix, content))

    if not findings:
        allow()
        return 0

    findings.sort(key=lambda item: (item[0], item[1], item[2]))
    details = "\n".join(f"- `{path}:{line}` {msg}" for path, line, msg in findings)
    reason = (
        "日志规范静态检查在本次编辑的文件中发现以下问题：\n"
        f"{details}\n\n"
        "请按上述提示修正后再结束回答。"
    )
    emit({"decision": "continue", "reason": reason})
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
