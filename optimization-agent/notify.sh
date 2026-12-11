#!/usr/bin/env bash
# Notification hook for significant wins and cost alerts.
# Usage: notify.sh <level> <message>
set -euo pipefail

LEVEL="${1:-INFO}"
MESSAGE="${2:-}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LOG_FILE="$SCRIPT_DIR/state/alerts.log"
TS="$(date -Iseconds)"

mkdir -p "$(dirname "$LOG_FILE")"
printf '[%s] [%s] %s\n' "$TS" "$LEVEL" "$MESSAGE" | tee -a "$LOG_FILE" >&2

# Optional: uncomment to push alerts via ntfy.sh or webhook
# if [ -n "${AO_NTFY_URL:-}" ]; then
#   curl -fsS -H "Title: Eucalypt AO [$LEVEL]" -d "$MESSAGE" "$AO_NTFY_URL" >/dev/null || true
# fi
