#!/usr/bin/env python3
"""Deterministic outer loop for the Eucalypt size optimization agent."""
import argparse
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parent.parent
AGENT_DIR = REPO_ROOT / "optimization-agent"
STATE_DIR = AGENT_DIR / "state"
TRACES_DIR = STATE_DIR / "traces"
PROMPTS_DIR = AGENT_DIR / "prompts"
WORKTREE_DIR = REPO_ROOT.parent / "eucalypt-ao-worktree"

CHECKS_CMD = AGENT_DIR / "checks.sh"
MEASURE_CMD = AGENT_DIR / "measure.js"
NOTIFY_CMD = AGENT_DIR / "notify.sh"

EXPERIMENTS_MD = STATE_DIR / "EXPERIMENTS.md"
EXPERIMENTS_JSONL = STATE_DIR / "experiments.jsonl"
SQUINT_IDEAS_MD = STATE_DIR / "SQUINT_IDEAS.md"
BASELINE_TXT = STATE_DIR / "baseline-metrics.txt"
BASELINE_JSON = STATE_DIR / "baseline-metrics.json"
TASK_MD = STATE_DIR / "current-task.md"
REPORT_MD = STATE_DIR / "current-report.md"
EVIDENCE_MD = STATE_DIR / "current-evidence.md"
DIFF_TXT = STATE_DIR / "current-diff.txt"
VERDICT_TXT = STATE_DIR / "verdict.txt"
STOP_FILE = STATE_DIR / "STOP"

MAX_DIFF_BYTES = 40_000

BUILD_ARTIFACTS = [
    "eucalypt.mjs",
    "docs/small.html",
    "docs/index.html",
    "docs/games.html",
]


def log(msg):
    ts = datetime.now().strftime("%H:%M:%S")
    print(f"[ao {ts}] {msg}", flush=True)


def run_cmd(cmd, cwd=REPO_ROOT, check=True, timeout=None):
    return subprocess.run(
        cmd,
        cwd=str(cwd),
        capture_output=True,
        text=True,
        check=check,
        timeout=timeout,
    )


def git(args, cwd=REPO_ROOT, check=True):
    return run_cmd(["git", *args], cwd=cwd, check=check)


def ensure_base_branch(base_branch):
    res = git(["rev-parse", "--verify", base_branch], check=False)
    if res.returncode != 0:
        cur = git(["rev-parse", "--abbrev-ref", "HEAD"]).stdout.strip()
        log(f"Creating branch {base_branch} from current HEAD ({cur})")
        git(["checkout", "-b", base_branch])
    else:
        cur = git(["rev-parse", "--abbrev-ref", "HEAD"]).stdout.strip()
        if cur != base_branch:
            log(f"Switching to {base_branch} (was {cur})")
            git(["checkout", base_branch])


def ensure_clean_tree():
    status = git(["status", "--porcelain"]).stdout.strip()
    if status:
        log("Working tree is not clean:\n" + status)
        sys.exit(1)


def restore_build_artifacts(cwd=REPO_ROOT):
    """Discard unstaged tracked build artifact edits."""
    for path in BUILD_ARTIFACTS:
        git(["checkout", "--", path], cwd=cwd, check=False)


def measure(cwd, save_text_path=None):
    txt = run_cmd([str(MEASURE_CMD)], cwd=cwd, check=False, timeout=180)
    if txt.returncode != 0:
        return None, (txt.stderr or txt.stdout)[-2000:]
    if save_text_path:
        save_text_path.write_text(txt.stdout, encoding="utf-8")
    js = run_cmd(
        [str(MEASURE_CMD), "--json", "--no-build"],
        cwd=cwd,
        check=False,
        timeout=60,
    )
    if js.returncode != 0:
        return None, (js.stderr or js.stdout)[-2000:]
    return json.loads(js.stdout), txt.stdout


def next_run_id():
    if not EXPERIMENTS_JSONL.exists():
        return 1
    lines = [
        line
        for line in EXPERIMENTS_JSONL.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    return len(lines) + 1


def load_total_cost():
    if not EXPERIMENTS_JSONL.exists():
        return 0.0
    total = 0.0
    for line in EXPERIMENTS_JSONL.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        try:
            total += float(json.loads(line).get("cost_usd", 0.0))
        except (ValueError, TypeError):
            pass
    return total


def init_state_files(initial_metrics):
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    if not BASELINE_JSON.exists():
        BASELINE_JSON.write_text(
            json.dumps(initial_metrics, indent=2), encoding="utf-8"
        )
    if not EXPERIMENTS_MD.exists():
        m = initial_metrics["metrics"]
        EXPERIMENTS_MD.write_text(
            "# Eucalypt Size Optimization Log\n\n"
            "## Current Standing\n\n"
            f"- Initial baseline: `small.html` {m['small_html_gz']} B gz | "
            f"`eucalypt.mjs` {m['eucalypt_mjs_gz']} B gz | "
            f"`src/eucalypt.cljs` {m['cljs_chars']} chars "
            f"({m['cljs_loc_code']} code LOC)\n"
            "- Current `ao-base`: same as initial baseline\n"
            "- Runs completed: 0 | Cumulative cost: $0.0000\n\n"
            "## Branches for Human Review\n\n"
            "- (none yet)\n\n"
            "## Experiment Log\n\n"
            "| Run | Branch | Verdict | small.html gz | eucalypt.mjs gz | "
            "cljs chars | cljs LOC | Cost | Takeaway |\n"
            "| --- | --- | --- | --- | --- | --- | --- | --- | --- |\n\n"
            "## Dead Ends / Do Not Repeat\n\n"
            "- (none yet)\n\n"
            "## Open Ideas Backlog\n\n"
            "- (none yet)\n",
            encoding="utf-8",
        )
    if not SQUINT_IDEAS_MD.exists():
        SQUINT_IDEAS_MD.write_text(
            "# Upstream Squint Improvement Ideas\n\n"
            "Opportunities noticed during Eucalypt size optimization where "
            "changes in Squint itself could shrink compiled output.\n\n",
            encoding="utf-8",
        )


def parse_pi_usage(stdout_text):
    """Extract token and cost totals from pi --mode json NDJSON output."""
    cost = 0.0
    input_toks = 0
    output_toks = 0
    for line in stdout_text.splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            ev = json.loads(line)
        except ValueError:
            continue
        if ev.get("type") == "message_end":
            msg = ev.get("message") or {}
            if msg.get("role") != "assistant":
                continue
            usage = msg.get("usage") or {}
            input_toks += int(usage.get("input") or usage.get("inputTokens") or 0)
            input_toks += int(usage.get("cacheRead") or usage.get("cache_read_input_tokens") or 0)
            output_toks += int(usage.get("output") or usage.get("outputTokens") or 0)
            c = usage.get("cost")
            if isinstance(c, dict):
                cost += float(c.get("total") or 0.0)
            elif isinstance(c, (int, float)):
                cost += float(c)
    return {
        "cost_usd": cost,
        "input_tokens": input_toks,
        "output_tokens": output_toks,
    }


def run_pi(pi_bin, model, prompt_text, cwd, timeout_sec, label, files=None):
    file_args = []
    for f in files or []:
        p = Path(f)
        if p.exists():
            file_args.append("@" + os.path.relpath(p, cwd))
    log(f"Running pi [{label}] model={model} cwd={cwd} files={len(file_args)}")
    t0 = time.time()
    cmd = [
        pi_bin,
        "--print",
        "--no-session",
        "--mode",
        "json",
        "--model",
        model,
        "--",
        *file_args,
        prompt_text,
    ]
    try:
        res = run_cmd(cmd, cwd=cwd, check=False, timeout=timeout_sec)
        elapsed = time.time() - t0
        TRACES_DIR.mkdir(parents=True, exist_ok=True)
        (TRACES_DIR / f"{label}.jsonl").write_text(res.stdout, encoding="utf-8")
        if res.stderr:
            (TRACES_DIR / f"{label}.stderr").write_text(
                res.stderr, encoding="utf-8"
            )
        usage = parse_pi_usage(res.stdout)
        err_msg = None
        for line in res.stdout.splitlines():
            line = line.strip()
            if line.startswith("{"):
                try:
                    ev = json.loads(line)
                    if ev.get("type") == "message_end":
                        m = ev.get("message") or {}
                        if m.get("errorMessage"):
                            err_msg = m.get("errorMessage")
                except ValueError:
                    pass

        log(
            f"Finished pi [{label}] rc={res.returncode} "
            f"time={elapsed:.1f}s cost=${usage['cost_usd']:.4f} "
            f"toks={usage['input_tokens']}in/{usage['output_tokens']}out"
        )
        if err_msg:
            log(f"pi [{label}] reported error: {err_msg}")
        if res.returncode != 0:
            err_tail = (res.stderr or res.stdout)[-800:]
            log(f"pi [{label}] stderr/tail:\n{err_tail}")
        return res.returncode, usage, res.stderr
    except subprocess.TimeoutExpired:
        log(f"pi [{label}] timed out after {timeout_sec}s")
        return (
            124,
            {"cost_usd": 0.0, "input_tokens": 0, "output_tokens": 0},
            "timeout",
        )


def render_prompt(name, mapping):
    tmpl = (PROMPTS_DIR / name).read_text(encoding="utf-8")
    for k, v in mapping.items():
        tmpl = tmpl.replace("{" + k + "}", str(v))
    return tmpl


def extract_slug(task_path, run_id):
    if not task_path.exists():
        return f"exp-{run_id:03d}"
    for line in task_path.read_text(encoding="utf-8").splitlines()[:10]:
        m = re.match(r"^\s*SLUG:\s*([A-Za-z0-9_-]+)", line)
        if m:
            slug = re.sub(r"[^a-z0-9-]+", "-", m.group(1).lower()).strip("-")
            if slug:
                return slug[:40]
    return f"exp-{run_id:03d}"


def setup_worktree(base_branch, exp_branch):
    if WORKTREE_DIR.exists():
        git(["worktree", "remove", "--force", str(WORKTREE_DIR)], check=False)
    git(["worktree", "add", str(WORKTREE_DIR), "-b", exp_branch, base_branch])
    wt_nm = WORKTREE_DIR / "node_modules"
    root_nm = REPO_ROOT / "node_modules"
    if not wt_nm.exists() and root_nm.exists():
        res = run_cmd(
            ["pnpm", "install", "--prefer-offline"],
            cwd=WORKTREE_DIR,
            check=False,
            timeout=120,
        )
        if res.returncode != 0:
            log("pnpm install --prefer-offline failed; symlinking node_modules")
            os.symlink(root_nm, wt_nm)


def teardown_worktree():
    if WORKTREE_DIR.exists():
        git(["worktree", "remove", "--force", str(WORKTREE_DIR)], check=False)


def format_delta(before, after):
    if before is None or after is None:
        return "n/a"
    d = after - before
    pct = (d / before * 100.0) if before else 0.0
    sign = "+" if d > 0 else ""
    return f"{before} -> {after} ({sign}{d}, {sign}{pct:.1f}%)"


def collect_evidence(
    base_branch, exp_branch, before_m, run_id, round_cost, total_cost
):
    # Discard generated build artifacts before capturing any uncommitted edits
    restore_build_artifacts(WORKTREE_DIR)
    st = git(["status", "--porcelain"], cwd=WORKTREE_DIR).stdout.strip()
    if st:
        git(["add", "-A"], cwd=WORKTREE_DIR, check=False)
        git(
            ["commit", "-m", f"ao: worker uncommitted changes (run {run_id})"],
            cwd=WORKTREE_DIR,
            check=False,
        )

    chk = run_cmd([str(CHECKS_CMD)], cwd=WORKTREE_DIR, check=False, timeout=120)
    tests_passed = chk.returncode == 0
    chk_out = (chk.stdout + "\n" + chk.stderr).strip()[-2500:]

    after_data, after_txt = measure(WORKTREE_DIR)
    diff_stat = git(
        ["diff", "--stat", f"{base_branch}..HEAD"], cwd=WORKTREE_DIR
    ).stdout.strip()
    raw_diff = git(
        [
            "diff",
            f"{base_branch}..HEAD",
            "--",
            ".",
            ":(exclude)eucalypt.mjs",
            ":(exclude)docs/*.html",
            ":(exclude)pnpm-lock.yaml",
            ":(exclude)package-lock.json",
        ],
        cwd=WORKTREE_DIR,
    ).stdout
    if len(raw_diff) > MAX_DIFF_BYTES:
        raw_diff = raw_diff[:MAX_DIFF_BYTES] + "\n... [diff truncated]\n"
    DIFF_TXT.write_text(raw_diff or "(empty diff)\n", encoding="utf-8")

    bm = before_m["metrics"]
    am = after_data["metrics"] if after_data else None
    lines = [
        f"# Verified Evidence (Run #{run_id}, Branch `{exp_branch}`)",
        "",
        f"- Tests passed: **{'YES' if tests_passed else 'NO'}** (exit {chk.returncode})",
        f"- Build succeeded: **{'YES' if am else 'NO'}**",
        f"- Round cost so far: ${round_cost:.4f} | Cumulative cost: ${total_cost:.4f}",
        "",
        "## Test Output",
        "```text",
        chk_out or "(no output)",
        "```",
        "",
        "## Verified Metrics (Before -> After)",
    ]
    if am:
        for key in [
            "small_html_gz",
            "small_html_raw",
            "eucalypt_mjs_gz",
            "eucalypt_mjs_raw",
            "index_html_gz",
            "games_html_gz",
            "cljs_chars",
            "cljs_loc_code",
            "cljs_loc_total",
        ]:
            lines.append(f"- `{key}`: {format_delta(bm.get(key), am.get(key))}")
    else:
        lines.append(f"Build error:\n```text\n{after_txt}\n```")

    lines.extend(
        ["", "## Git Diff Stat", "```text", diff_stat or "(no changes)", "```"]
    )
    EVIDENCE_MD.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return tests_passed, after_data


def parse_verdict():
    verdict = "DISCARD"
    notify_flag = False
    summary = "No verdict produced"
    if not VERDICT_TXT.exists():
        return verdict, notify_flag, summary
    for line in VERDICT_TXT.read_text(encoding="utf-8").splitlines():
        if line.startswith("VERDICT:"):
            val = line.split(":", 1)[1].strip().upper()
            if val in ("MERGE", "KEEP_FOR_HUMAN", "DISCARD"):
                verdict = val
        elif line.startswith("NOTIFY:"):
            notify_flag = line.split(":", 1)[1].strip().upper() == "YES"
        elif line.startswith("SUMMARY:"):
            summary = line.split(":", 1)[1].strip()
    return verdict, notify_flag, summary


def notify(level, message):
    run_cmd([str(NOTIFY_CMD), level, message], check=False)


def main():
    parser = argparse.ArgumentParser(description="Eucalypt optimization loop")
    parser.add_argument(
        "--iterations",
        type=int,
        default=1,
        help="Number of rounds (0 = run until state/STOP)",
    )
    parser.add_argument("--base-branch", default="ao-base")
    parser.add_argument(
        "--frontier-model",
        default=os.environ.get(
            "AO_FRONTIER_MODEL", "openrouter/google/gemini-4-neon"
        ),
    )
    parser.add_argument(
        "--worker-model",
        default=os.environ.get(
            "AO_WORKER_MODEL", "openrouter/deepseek/deepseek-v4.1-flash"
        ),
    )
    parser.add_argument("--pi-bin", default=os.environ.get("AO_PI_BIN", "pi"))
    parser.add_argument("--cost-alert-step", type=float, default=5.0)
    parser.add_argument("--frontier-timeout", type=int, default=300)
    parser.add_argument("--worker-timeout", type=int, default=900)
    args = parser.parse_args()

    ensure_base_branch(args.base_branch)
    restore_build_artifacts(REPO_ROOT)
    ensure_clean_tree()

    total_cost = load_total_cost()
    next_cost_alert = (
        (int(total_cost // args.cost_alert_step) + 1) * args.cost_alert_step
        if args.cost_alert_step > 0
        else float("inf")
    )

    completed = 0
    while args.iterations == 0 or completed < args.iterations:
        if STOP_FILE.exists():
            log(f"Found {STOP_FILE}; stopping cleanly.")
            break

        run_id = next_run_id()
        log(f"=== Starting Run #{run_id} ===")

        # 1. Measure current ao-base baseline
        before_data, err = measure(REPO_ROOT, save_text_path=BASELINE_TXT)
        if not before_data:
            log(f"Baseline build failed on {args.base_branch}: {err}")
            sys.exit(1)
        init_state_files(before_data)

        # Clean per-round scratch files
        for p in (TASK_MD, REPORT_MD, EVIDENCE_MD, DIFF_TXT, VERDICT_TXT):
            if p.exists():
                p.unlink()

        # 2. Frontier Plan
        plan_prompt = render_prompt(
            "frontier-plan.md",
            {
                "experiments_path": EXPERIMENTS_MD,
                "baseline_path": BASELINE_TXT,
                "task_path": TASK_MD,
                "checks_cmd": CHECKS_CMD,
                "measure_cmd": MEASURE_CMD,
            },
        )
        plan_files = [
            REPO_ROOT / "README.md",
            REPO_ROOT / "AGENTS.md",
            EXPERIMENTS_MD,
            BASELINE_TXT,
            REPO_ROOT / "src/eucalypt.cljs",
        ]
        _, plan_usage, _ = run_pi(
            args.pi_bin,
            args.frontier_model,
            plan_prompt,
            REPO_ROOT,
            args.frontier_timeout,
            f"plan-{run_id}",
            files=plan_files,
        )
        if not TASK_MD.exists():
            log("Frontier planner did not write current-task.md; aborting round.")
            break

        slug = extract_slug(TASK_MD, run_id)
        exp_branch = f"ao/exp-{run_id:03d}-{slug}"
        log(f"Selected experiment branch: {exp_branch}")

        # 3. Create isolated worktree
        setup_worktree(args.base_branch, exp_branch)

        # 4. Worker Grind
        worker_prompt = render_prompt(
            "worker.md",
            {
                "branch": exp_branch,
                "task_path": TASK_MD,
                "report_path": REPORT_MD,
                "checks_cmd": CHECKS_CMD,
                "measure_cmd": MEASURE_CMD,
            },
        )
        worker_files = [
            WORKTREE_DIR / "README.md",
            WORKTREE_DIR / "AGENTS.md",
            TASK_MD,
            WORKTREE_DIR / "src/eucalypt.cljs",
        ]
        _, worker_usage, _ = run_pi(
            args.pi_bin,
            args.worker_model,
            worker_prompt,
            WORKTREE_DIR,
            args.worker_timeout,
            f"worker-{run_id}",
            files=worker_files,
        )

        # 5. Deterministic verification
        so_far_cost = plan_usage["cost_usd"] + worker_usage["cost_usd"]
        tests_passed, after_data = collect_evidence(
            args.base_branch,
            exp_branch,
            before_data,
            run_id,
            so_far_cost,
            total_cost + so_far_cost,
        )

        # 6. Frontier Review
        review_prompt = render_prompt(
            "frontier-review.md",
            {
                "run_id": run_id,
                "branch": exp_branch,
                "task_path": TASK_MD,
                "report_path": REPORT_MD,
                "evidence_path": EVIDENCE_MD,
                "diff_path": DIFF_TXT,
                "experiments_path": EXPERIMENTS_MD,
                "squint_ideas_path": SQUINT_IDEAS_MD,
                "verdict_path": VERDICT_TXT,
            },
        )
        review_files = [
            REPO_ROOT / "README.md",
            REPO_ROOT / "AGENTS.md",
            TASK_MD,
            REPORT_MD,
            EVIDENCE_MD,
            DIFF_TXT,
            EXPERIMENTS_MD,
            SQUINT_IDEAS_MD,
        ]
        _, review_usage, _ = run_pi(
            args.pi_bin,
            args.frontier_model,
            review_prompt,
            REPO_ROOT,
            args.frontier_timeout,
            f"review-{run_id}",
            files=review_files,
        )

        verdict, should_notify, summary = parse_verdict()
        if verdict == "MERGE" and not tests_passed:
            log("Safety override: reviewer said MERGE but tests failed -> DISCARD")
            verdict = "DISCARD"

        # 7. Apply & cleanup
        teardown_worktree()
        restore_build_artifacts()
        if verdict == "MERGE":
            log(f"Merging {exp_branch} into {args.base_branch}")
            git(["merge", "--no-edit", exp_branch])
        else:
            log(f"Verdict={verdict}; leaving {exp_branch} unmerged for inspection")

        round_cost = (
            plan_usage["cost_usd"]
            + worker_usage["cost_usd"]
            + review_usage["cost_usd"]
        )
        total_cost += round_cost

        record = {
            "run_id": run_id,
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "branch": exp_branch,
            "verdict": verdict,
            "tests_passed": tests_passed,
            "summary": summary,
            "before": before_data["metrics"],
            "after": after_data["metrics"] if after_data else None,
            "cost_usd": round(round_cost, 6),
            "cumulative_cost_usd": round(total_cost, 6),
            "usage": {
                "plan": plan_usage,
                "worker": worker_usage,
                "review": review_usage,
            },
        }
        with EXPERIMENTS_JSONL.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(record) + "\n")

        if should_notify:
            notify("WIN", f"Run #{run_id} ({exp_branch}) [{verdict}]: {summary}")
        if total_cost >= next_cost_alert:
            notify("COST", f"Cumulative cost reached ${total_cost:.2f}")
            next_cost_alert += args.cost_alert_step

        completed += 1
        log(f"=== Completed Run #{run_id}: {verdict} (${round_cost:.4f}) ===")


if __name__ == "__main__":
    main()
