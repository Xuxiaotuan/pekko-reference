#!/usr/bin/env bash
# ==============================================================================
# Pekko CDC Headless Control-Plane CLI (`cdc-ctl.sh`)
#
# Environment:
#   CDC_API_URL   Capture Master HTTP base URL (default: http://127.0.0.1:8080)
#
# Examples:
#   ./support/scripts/cdc-ctl.sh status
#   ./support/scripts/cdc-ctl.sh captures
#   ./support/scripts/cdc-ctl.sh discover primary '^order.*'
#   ./support/scripts/cdc-ctl.sh batch primary '^order.*' --gen gen-1 --suffix _mirror
#   ./support/scripts/cdc-ctl.sh list PAUSED
#   ./support/scripts/cdc-ctl.sh pause <taskId> "target index maintenance"
#   ./support/scripts/cdc-ctl.sh resume <taskId>
#   ./support/scripts/cdc-ctl.sh resync <taskId> gen-2
#   ./support/scripts/cdc-ctl.sh cancel <taskId>
# ==============================================================================
set -euo pipefail

API_URL="${CDC_API_URL:-http://127.0.0.1:8080}"

pretty_json() {
  if command -v jq >/dev/null 2>&1; then
    jq .
  else
    cat
    echo
  fi
}

usage() {
  cat <<'EOF'
Usage: cdc-ctl.sh <command> [args...]

Commands:
  status                                           Show Master runtime status and phase summary
  cluster                                          Show cluster-wide Capture Master & Worker node telemetry
  captures                                         List configured capture domains and readiness
  discover <captureId> [regexPattern]              Discover upstream tables and primary-key columns
  submit <captureId> <table> [targetTable] [gen] [targetId]
                                                   Submit a single table replication task
  batch <captureId> <regexPattern> [--gen G] [--prefix P] [--suffix S] [--target T]
                                                   Batch-onboard matching upstream PK tables
  list [phase] [pageSize]                          List tasks (optional phase filter, 1..100 per page)
  get <taskId>                                     Inspect detailed task state and diagnostics
  pause <taskId> [reason]                          Gracefully pause a table stream
  resume <taskId>                                  Resume a paused table from its durable cursor
  resync <taskId> [nextGeneration]                 Cancel current generation and trigger clean resync
  cancel <taskId>                                  Cancel a table task and seal subscription STOP
EOF
}

cmd="${1:-help}"
shift || true

case "$cmd" in
  status)
    echo "=== Platform Status ==="
    curl -fsSL "$API_URL/api/v1/cdc-status" | pretty_json
    echo "=== Cluster Aggregated Metrics ==="
    curl -fsSL "$API_URL/api/v1/cdc-metrics" | pretty_json
    ;;

  cluster)
    curl -fsSL "$API_URL/api/v1/cdc-cluster" | pretty_json
    ;;

  captures)
    curl -fsSL "$API_URL/api/v1/cdc-captures" | pretty_json
    ;;

  discover)
    capture_id="${1:?captureId is required}"
    pattern="${2:-}"
    if [[ -n "$pattern" ]]; then
      curl -fsSL --get --data-urlencode "pattern=$pattern" \
        "$API_URL/api/v1/cdc-captures/$capture_id/tables" | pretty_json
    else
      curl -fsSL "$API_URL/api/v1/cdc-captures/$capture_id/tables" | pretty_json
    fi
    ;;

  submit)
    capture_id="${1:?captureId is required}"
    src_table="${2:?table is required}"
    tgt_table="${3:-$src_table}"
    gen="${4:-gen-1}"
    target_id="${5:-}"
    req_id="cli-${src_table}-${gen}"
    if [[ -n "$target_id" ]]; then
      payload=$(printf '{"requestId":"%s","captureId":"%s","table":"%s","targetTable":"%s","generation":"%s","targetId":"%s"}' \
        "$req_id" "$capture_id" "$src_table" "$tgt_table" "$gen" "$target_id")
    else
      payload=$(printf '{"requestId":"%s","captureId":"%s","table":"%s","targetTable":"%s","generation":"%s"}' \
        "$req_id" "$capture_id" "$src_table" "$tgt_table" "$gen")
    fi
    curl -fsSL -X POST "$API_URL/api/v1/cdc-tasks" \
      -H 'Content-Type: application/json' \
      -d "$payload" | pretty_json
    ;;

  batch)
    capture_id="${1:?captureId is required}"
    pattern="${2:?regexPattern is required}"
    shift 2
    gen="gen-1"
    prefix=""
    suffix=""
    target_id=""
    while [[ $# -gt 0 ]]; do
      case "$1" in
        --gen)    gen="${2:?}"; shift 2 ;;
        --prefix) prefix="${2:?}"; shift 2 ;;
        --suffix) suffix="${2:?}"; shift 2 ;;
        --target) target_id="${2:?}"; shift 2 ;;
        *) echo "Unknown flag: $1" >&2; exit 1 ;;
      esac
    done
    escaped_pat="${pattern//\\/\\\\}"
    escaped_pat="${escaped_pat//\"/\\\"}"
    if [[ -n "$target_id" ]]; then
      payload=$(printf '{"captureId":"%s","generation":"%s","tablePattern":"%s","targetPrefix":"%s","targetSuffix":"%s","targetId":"%s"}' \
        "$capture_id" "$gen" "$escaped_pat" "$prefix" "$suffix" "$target_id")
    else
      payload=$(printf '{"captureId":"%s","generation":"%s","tablePattern":"%s","targetPrefix":"%s","targetSuffix":"%s"}' \
        "$capture_id" "$gen" "$escaped_pat" "$prefix" "$suffix")
    fi
    curl -fsSL -X POST "$API_URL/api/v1/cdc-tasks/batch" \
      -H 'Content-Type: application/json' \
      -d "$payload" | pretty_json
    ;;

  list)
    phase="${1:-}"
    page_size="${2:-100}"
    if [[ -n "$phase" ]]; then
      curl -fsSL "$API_URL/api/v1/cdc-tasks?pageSize=$page_size&phase=$phase" | pretty_json
    else
      curl -fsSL "$API_URL/api/v1/cdc-tasks?pageSize=$page_size" | pretty_json
    fi
    ;;

  get)
    task_id="${1:?taskId is required}"
    curl -fsSL "$API_URL/api/v1/cdc-tasks/$task_id" | pretty_json
    ;;

  pause)
    task_id="${1:?taskId is required}"
    reason="${2:-Paused via cdc-ctl}"
    escaped_reason="${reason//\\/\\\\}"
    escaped_reason="${escaped_reason//\"/\\\"}"
    curl -fsSL -X POST "$API_URL/api/v1/cdc-tasks/$task_id/pause" \
      -H 'Content-Type: application/json' \
      -d "{\"reason\":\"$escaped_reason\"}" | pretty_json
    ;;

  resume)
    task_id="${1:?taskId is required}"
    curl -fsSL -X POST "$API_URL/api/v1/cdc-tasks/$task_id/resume" | pretty_json
    ;;

  resync)
    task_id="${1:?taskId is required}"
    next_gen="${2:-}"
    if [[ -n "$next_gen" ]]; then
      curl -fsSL -X POST "$API_URL/api/v1/cdc-tasks/$task_id/resync" \
        -H 'Content-Type: application/json' \
        -d "{\"generation\":\"$next_gen\"}" | pretty_json
    else
      curl -fsSL -X POST "$API_URL/api/v1/cdc-tasks/$task_id/resync" | pretty_json
    fi
    ;;

  cancel)
    task_id="${1:?taskId is required}"
    curl -fsSL -X POST "$API_URL/api/v1/cdc-tasks/$task_id/cancel" | pretty_json
    ;;

  *)
    usage
    [[ "$cmd" == "help" || "$cmd" == "--help" || "$cmd" == "-h" ]] && exit 0 || exit 1
    ;;
esac
