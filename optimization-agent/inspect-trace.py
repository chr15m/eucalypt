#!/usr/bin/env python3
"""Summarize pi --mode json NDJSON trace files."""
import json
import sys
from pathlib import Path


TRACES_DIR = Path(__file__).resolve().parent / "state" / "traces"


def trunc(val, limit=240):
    text = str(val).replace("\n", "\\n")
    return text if len(text) <= limit else text[: limit - 3] + "..."


def inspect_file(path):
    print(f"=== {path} ===")
    stderr_path = path.with_suffix(".stderr")
    if stderr_path.exists():
        err_text = stderr_path.read_text(encoding="utf-8").strip()
        if err_text:
            print(f"[stderr] {trunc(err_text, 400)}")

    lines = path.read_text(encoding="utf-8").splitlines()
    if not lines:
        print("(empty trace)")
        return

    for idx, raw in enumerate(lines, 1):
        line = raw.strip()
        if not line:
            continue
        if not line.startswith("{"):
            print(f"L{idx} [non-json] {trunc(line)}")
            continue
        try:
            ev = json.loads(line)
        except ValueError:
            print(f"L{idx} [bad-json] {trunc(line)}")
            continue

        ev_type = ev.get("type", "?")
        if ev_type == "message_end":
            msg = ev.get("message") or {}
            role = msg.get("role", "?")
            stop = msg.get("stopReason")
            err = msg.get("errorMessage")
            usage = msg.get("usage") or {}
            in_t = usage.get("input") or usage.get("inputTokens") or 0
            out_t = usage.get("output") or usage.get("outputTokens") or 0
            print(
                f"L{idx} message_end role={role} stop={stop} "
                f"err={err} toks={in_t}in/{out_t}out"
            )
            content = msg.get("content")
            if isinstance(content, str):
                print(f"  text: {trunc(content)}")
            elif isinstance(content, list):
                for block in content:
                    if not isinstance(block, dict):
                        continue
                    btype = block.get("type")
                    if btype == "toolCall":
                        args = trunc(json.dumps(block.get("arguments")), 220)
                        print(f"  toolCall: {block.get('name')}({args})")
                    elif btype == "text":
                        print(f"  text: {trunc(block.get('text', ''))}")
                    elif btype == "thinking":
                        tlen = len(block.get("thinking", ""))
                        print(f"  thinking: ({tlen} chars)")
                    else:
                        print(f"  block[{btype}]: {trunc(block, 160)}")
        elif ev_type in ("tool_execution_start", "tool_execution_end"):
            name = ev.get("toolName") or ev.get("name")
            is_err = ev.get("isError")
            detail = ev.get("args") if ev_type.endswith("start") else ev.get("result")
            print(f"L{idx} {ev_type} tool={name} err={is_err} {trunc(detail)}")
        elif "error" in str(ev_type).lower() or ev.get("error"):
            print(f"L{idx} {ev_type} {trunc(ev, 300)}")


def main():
    if len(sys.argv) > 1:
        paths = [Path(p) for p in sys.argv[1:]]
    else:
        candidates = sorted(
            TRACES_DIR.glob("*.jsonl"), key=lambda p: p.stat().st_mtime
        )
        if not candidates:
            print(f"No trace files found in {TRACES_DIR}", file=sys.stderr)
            sys.exit(1)
        paths = [candidates[-1]]

    for path in paths:
        if not path.exists():
            print(f"File not found: {path}", file=sys.stderr)
            continue
        inspect_file(path)


if __name__ == "__main__":
    main()
