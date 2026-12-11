#!/usr/bin/env bash
# Quiet test runner for Eucalypt. Prints concise summary on pass and failure
# details (tail) on fail. Optional args are forwarded as Vitest file filters.
set -uo pipefail

LOG_FILE="$(mktemp)"
cleanup() {
  rm -f "$LOG_FILE"
}
trap cleanup EXIT

if ! pnpm clean >"$LOG_FILE" 2>&1; then
  echo "FAIL: pnpm clean failed" >&2
  tail -n 60 "$LOG_FILE" >&2
  exit 1
fi

if ! pnpm test:compile >"$LOG_FILE" 2>&1; then
  echo "FAIL: squint test compilation failed" >&2
  tail -n 60 "$LOG_FILE" >&2
  exit 1
fi

if npx vitest run --config src/test/vitest.config.js --reporter=dot "$@" \
    >"$LOG_FILE" 2>&1; then
  grep -E '(Test Files|Tests|Duration)' "$LOG_FILE" || tail -n 5 "$LOG_FILE"
  exit 0
else
  STATUS=$?
  echo "FAIL: vitest exited with status $STATUS" >&2
  tail -n 80 "$LOG_FILE" >&2
  exit "$STATUS"
fi
