#!/usr/bin/env python3
"""Diagnostic script to verify optimization agent dependencies, model access, and trace integrity."""
import json
import os
import subprocess
import sys
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parent.parent
AGENT_DIR = REPO_ROOT / "optimization-agent"
TRACES_DIR = AGENT_DIR / "state" / "traces"


def run(cmd, cwd=REPO_ROOT):
    return subprocess.run(cmd, cwd=str(cwd), capture_output=True, text=True)


def check_env_and_git():
    print("=== 1. Environment & Git Config ===")
    key = os.environ.get("OPENROUTER_API_KEY", "")
    print(f"OPENROUTER_API_KEY : {'SET (' + key[:8] + '...)' if key else 'MISSING'}")

    uname = run(["git", "config", "user.name"]).stdout.strip()
    uemail = run(["git", "config", "user.email"]).stdout.strip()
    print(f"git identity       : {uname or '<unset>'} <{uemail or '<unset>'}>")

    pi_path = run(["which", "pi"]).stdout.strip()
    pi_ver = run(["pi", "--version"]).stdout.strip() if pi_path else "<none>"
    print(f"pi binary          : {pi_path} ({pi_ver})")


def check_trace_context():
    print("\n=== 2. Verify eucalypt.cljs in Previous Trace ===")
    plan_trace = TRACES_DIR / "plan-1.jsonl"
    if not plan_trace.exists():
        print(f"No {plan_trace} found.")
        return

    eucalypt_found = False
    file_bytes = 0
    for line in plan_trace.read_text(encoding="utf-8").splitlines():
        if not line.startswith("{"):
            continue
        try:
            ev = json.loads(line)
        except ValueError:
            continue
        if ev.get("type") == "message_end":
            msg = ev.get("message") or {}
            if msg.get("role") == "user":
                content = str(msg.get("content", ""))
                if "src/eucalypt.cljs" in content and "(def atom ratom)" in content:
                    eucalypt_found = True
                    file_bytes = len(content)
                    break
    print(f"src/eucalypt.cljs in plan-1.jsonl prompt : {eucalypt_found} (~{file_bytes} bytes user content)")


def check_model_probe(model_id, label):
    print(f"\n=== 3. Probe Model: {label} ({model_id}) ===")
    cmd = [
        "pi",
        "--print",
        "--no-session",
        "--mode",
        "json",
        "--model",
        model_id,
        "Respond with: OK",
    ]
    res = run(cmd)
    cost = 0.0
    in_t, out_t = 0, 0
    response_text = ""
    err_msg = None

    for line in res.stdout.splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            ev = json.loads(line)
        except ValueError:
            continue
        if ev.get("type") == "message_end":
            msg = ev.get("message") or {}
            if msg.get("role") == "assistant":
                usage = msg.get("usage") or {}
                in_t = int(usage.get("input") or usage.get("inputTokens") or 0)
                out_t = int(usage.get("output") or usage.get("outputTokens") or 0)
                c = usage.get("cost")
                if isinstance(c, dict):
                    cost = float(c.get("total") or 0.0)
                elif isinstance(c, (int, float)):
                    cost = float(c)
                for b in msg.get("content", []):
                    if isinstance(b, dict) and b.get("type") == "text":
                        response_text += b.get("text", "")
                if msg.get("errorMessage"):
                    err_msg = msg.get("errorMessage")

    status = "OK" if res.returncode == 0 and not err_msg and out_t > 0 else "FAIL"
    print(f"Status   : {status} (rc={res.returncode})")
    print(f"Tokens   : {in_t} in / {out_t} out | Cost: ${cost:.4f}")
    if response_text:
        print(f"Response : {response_text.strip()[:100]}")
    if err_msg:
        print(f"Error    : {err_msg}")
    if res.returncode != 0 and res.stderr:
        print(f"Stderr   : {res.stderr.strip()[-300:]}")


def main():
    check_env_and_git()
    check_trace_context()
    check_model_probe("openrouter/google/gemini-4-neon", "Frontier Model")
    check_model_probe("openrouter/deepseek/deepseek-v4.1-flash", "Worker Model")


if __name__ == "__main__":
    main()
