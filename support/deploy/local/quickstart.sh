#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/../../.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/support/deploy/local/docker-compose.yml"
API_BASE_URL="${API_BASE_URL:-http://127.0.0.1:8080}"

export CAPTURE_IMAGE="${CAPTURE_IMAGE:-pekko-cdc-capture:0.1}"
export WORKER_IMAGE="${WORKER_IMAGE:-pekko-cdc-worker:0.1}"
export MYSQL_ROOT_PASSWORD="${MYSQL_ROOT_PASSWORD:-root_local_pass}"
export CDC_SOURCE_PASSWORD="${CDC_SOURCE_PASSWORD:-source_local_pass}"
export CDC_STATE_PASSWORD="${CDC_STATE_PASSWORD:-state_local_pass}"
export CDC_SDK_PASSWORD="${CDC_SDK_PASSWORD:-sdk_local_pass}"

DB_WAIT_TIMEOUT="${DB_WAIT_TIMEOUT:-120}"
API_WAIT_TIMEOUT="${API_WAIT_TIMEOUT:-120}"
VERIFY_WAIT_TIMEOUT="${VERIFY_WAIT_TIMEOUT:-90}"
CLEANUP="${CLEANUP:-1}"
RUN_ID="${RUN_ID:-qs-$(date -u +%Y%m%d%H%M%S)-$$}"
STACK_STARTED=0

usage() {
  cat <<'EOF'
Usage: ./support/deploy/local/quickstart.sh [options]

Local single-host Docker Compose verification for Pekko CDC.
Note: This script demonstrates and asserts local replication only; it does not
replace isolated three-database production certification.

Options:
  --no-cleanup   Keep the Docker Compose stack running after completion
  --cleanup      Tear down the Docker Compose stack on exit (default)
  -h, --help     Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-cleanup)
      CLEANUP=0
      shift
      ;;
    --cleanup)
      CLEANUP=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "ERROR: unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

sanitize_text() {
  local text="${1:-}"
  for secret in "$MYSQL_ROOT_PASSWORD" "$CDC_SOURCE_PASSWORD" "$CDC_STATE_PASSWORD" "$CDC_SDK_PASSWORD"; do
    if [[ -n "$secret" ]]; then
      text="${text//"$secret"/<redacted>}"
    fi
  done
  printf '%s' "$text"
}

die() {
  local msg
  msg="$(sanitize_text "$*")"
  echo "ERROR: $msg" >&2
  exit 1
}

compose() {
  CDC_SOURCE_LINEAGE="${CDC_SOURCE_LINEAGE:-00000000-0000-0000-0000-000000000000}" \
  CDC_STATE_LINEAGE="${CDC_STATE_LINEAGE:-00000000-0000-0000-0000-000000000000}" \
    docker compose -f "$COMPOSE_FILE" "$@"
}

cleanup() {
  local exit_code=$?
  if [[ "$STACK_STARTED" -eq 1 && "$CLEANUP" -eq 1 ]]; then
    echo "==> Cleaning up local Docker Compose stack started by this run..."
    compose down -v --remove-orphans >/dev/null 2>&1 || true
  elif [[ "$STACK_STARTED" -eq 1 && "$CLEANUP" -eq 0 ]]; then
    echo "==> Keeping local stack running (--no-cleanup). Tear down with:"
    echo "    docker compose -f support/deploy/local/docker-compose.yml down -v"
  fi
  exit "$exit_code"
}
trap cleanup EXIT

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || die "missing required command '$1'"
}

check_port_free() {
  local port="$1"
  python3 - "$port" <<'PY'
import socket, sys
port = int(sys.argv[1])
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
try:
    s.bind(("127.0.0.1", port))
except OSError:
    sys.exit(1)
finally:
    s.close()
PY
}

mysql_query_container() {
  local cid="$1"
  local db="$2"
  local sql="$3"
  docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$cid" \
    mysql --protocol=TCP -h 127.0.0.1 -uroot -N -B "$db" -e "$sql"
}

fetch_orders_canonical() {
  local cid="$1"
  local db="$2"
  local table="$3"
  mysql_query_container "$cid" "$db" \
    "SELECT CONCAT_WS('|', id, COALESCE(customer, '<NULL>'), FORMAT(amount, 2), COALESCE(status, '<NULL>')) FROM ${table} ORDER BY id;" \
    2>/dev/null || true
}

echo "==> [0/6] Checking prerequisites (runId=${RUN_ID})..."
require_cmd docker
require_cmd curl
require_cmd python3

[[ -f "$COMPOSE_FILE" ]] || die "compose file not found: $COMPOSE_FILE"
docker info >/dev/null 2>&1 || die "Docker daemon is not reachable"
docker compose version >/dev/null 2>&1 || die "Docker Compose v2 plugin is required"

docker image inspect "$CAPTURE_IMAGE" >/dev/null 2>&1 \
  || die "local image '$CAPTURE_IMAGE' not found; build it first with: sbt dockerBuild"
docker image inspect "$WORKER_IMAGE" >/dev/null 2>&1 \
  || die "local image '$WORKER_IMAGE' not found; build it first with: sbt dockerBuild"

EXISTING_CONTAINERS="$(compose ps -q 2>/dev/null || true)"
if [[ -n "$EXISTING_CONTAINERS" ]]; then
  die "dirty local compose environment detected; tear it down first with: docker compose -f support/deploy/local/docker-compose.yml down -v"
fi

for port in 3306 3307 8080; do
  check_port_free "$port" || die "host port ${port} is already in use; stop conflicting service before running quickstart"
done

echo "==> [1/6] Starting source-mysql and state-mysql containers (timeout=${DB_WAIT_TIMEOUT}s)..."
STACK_STARTED=1
compose up -d --wait --wait-timeout "$DB_WAIT_TIMEOUT" source-mysql state-mysql \
  || die "source-mysql or state-mysql failed to become healthy within ${DB_WAIT_TIMEOUT}s"

SOURCE_CID="$(compose ps -q source-mysql)"
STATE_CID="$(compose ps -q state-mysql)"
[[ -n "$SOURCE_CID" && -n "$STATE_CID" ]] || die "failed to resolve MySQL container IDs"

CDC_SOURCE_LINEAGE="$(mysql_query_container "$SOURCE_CID" "shop" "SELECT @@server_uuid" | tr -d '\r\n')"
CDC_STATE_LINEAGE="$(mysql_query_container "$STATE_CID" "cdc_state" "SELECT @@server_uuid" | tr -d '\r\n')"
export CDC_SOURCE_LINEAGE
export CDC_STATE_LINEAGE

UUID_RE='^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$'
[[ "$CDC_SOURCE_LINEAGE" =~ $UUID_RE ]] || die "invalid source MySQL server_uuid: '${CDC_SOURCE_LINEAGE}'"
[[ "$CDC_STATE_LINEAGE" =~ $UUID_RE ]] || die "invalid state MySQL server_uuid: '${CDC_STATE_LINEAGE}'"
[[ "$CDC_SOURCE_LINEAGE" != "$CDC_STATE_LINEAGE" ]] || die "source and state MySQL instances share the same server_uuid"

echo "    Source MySQL server_uuid = $CDC_SOURCE_LINEAGE"
echo "    State  MySQL server_uuid = $CDC_STATE_LINEAGE"

echo "==> [2/6] Launching pekko-cdc-worker (x2) and pekko-cdc-capture..."
compose up -d cdc-worker-1 cdc-worker-2 cdc-capture \
  || die "failed to start CDC runtime containers"

echo "==> [3/6] Waiting for Capture Master API & ADMISSION_READY (${API_BASE_URL}, timeout=${API_WAIT_TIMEOUT}s)..."
DEADLINE=$(( $(date +%s) + API_WAIT_TIMEOUT ))
API_READY=0
CAPTURE_READY=0
while [[ "$(date +%s)" -lt "$DEADLINE" ]]; do
  STATUS_JSON="$(curl -fsS --max-time 3 "${API_BASE_URL}/api/v1/cdc-status" 2>/dev/null || true)"
  if [[ -n "$STATUS_JSON" ]]; then
    API_READY="$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); print(1 if d.get("enabled") else 0)' "$STATUS_JSON" 2>/dev/null || echo 0)"
  fi
  if [[ "$API_READY" -eq 1 ]]; then
    CAPTURES_JSON="$(curl -fsS --max-time 3 "${API_BASE_URL}/api/v1/cdc-captures" 2>/dev/null || true)"
    if [[ -n "$CAPTURES_JSON" ]]; then
      CAPTURE_READY="$(python3 -c 'import json,sys; items=json.loads(sys.argv[1]).get("items",[]); print(1 if any(i.get("captureId")=="primary" and i.get("readiness")=="ADMISSION_READY" for i in items) else 0)' "$CAPTURES_JSON" 2>/dev/null || echo 0)"
    fi
  fi
  if [[ "$API_READY" -eq 1 && "$CAPTURE_READY" -eq 1 ]]; then
    break
  fi
  sleep 2
done
[[ "$API_READY" -eq 1 ]] || die "Capture HTTP API did not become reachable within ${API_WAIT_TIMEOUT}s"
[[ "$CAPTURE_READY" -eq 1 ]] || die "Capture reader 'primary' did not reach ADMISSION_READY within ${API_WAIT_TIMEOUT}s"

echo "==> [4/6] Submitting table sync task (shop.orders -> cdc_state.orders_mirror, runId=${RUN_ID})..."
SUBMIT_PAYLOAD="$(python3 -c 'import json,sys; print(json.dumps({"requestId": f"quickstart-orders-{sys.argv[1]}", "captureId": "primary", "table": "orders", "targetTable": "orders_mirror", "generation": sys.argv[1]}))' "$RUN_ID")"
SUBMIT_HTTP_BODY="$(mktemp)"
SUBMIT_CODE="$(curl -sS --max-time 10 -o "$SUBMIT_HTTP_BODY" -w '%{http_code}' \
  -X POST "${API_BASE_URL}/api/v1/cdc-tasks" \
  -H 'Content-Type: application/json' \
  -d "$SUBMIT_PAYLOAD")"
SUBMIT_RESPONSE="$(cat "$SUBMIT_HTTP_BODY")"
rm -f "$SUBMIT_HTTP_BODY"

[[ "$SUBMIT_CODE" == "202" ]] || die "task submission failed (HTTP ${SUBMIT_CODE}): ${SUBMIT_RESPONSE}"
TASK_ID="$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); print(d["task"]["taskId"])' "$SUBMIT_RESPONSE" 2>/dev/null || true)"
[[ -n "$TASK_ID" ]] || die "failed to extract taskId from submit response"
echo "    Accepted taskId = ${TASK_ID}"

echo "==> [5/6] Waiting for initial snapshot + STREAMING phase and asserting seed rows..."
EXPECTED_SEED=$'1001|alice|129.50|PAID\n1002|bob|89.00|PENDING\n1003|charlie|340.00|SHIPPED'
SEED_DEADLINE=$(( $(date +%s) + VERIFY_WAIT_TIMEOUT ))
SEED_VERIFIED=0
LAST_PHASE="UNKNOWN"
ACTUAL_SEED=""
while [[ "$(date +%s)" -lt "$SEED_DEADLINE" ]]; do
  TASK_JSON="$(curl -fsS --max-time 3 "${API_BASE_URL}/api/v1/cdc-tasks/${TASK_ID}" 2>/dev/null || true)"
  if [[ -n "$TASK_JSON" ]]; then
    LAST_PHASE="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("phase","UNKNOWN"))' "$TASK_JSON" 2>/dev/null || echo "UNKNOWN")"
    if [[ "$LAST_PHASE" == "PAUSED" || "$LAST_PHASE" == "CANCELED" ]]; then
      die "task ${TASK_ID} entered terminal/paused phase '${LAST_PHASE}' during bootstrap"
    fi
  fi
  if [[ "$LAST_PHASE" == "STREAMING" ]]; then
    ACTUAL_SEED="$(fetch_orders_canonical "$STATE_CID" "cdc_state" "orders_mirror")"
    if [[ "$ACTUAL_SEED" == "$EXPECTED_SEED" ]]; then
      SEED_VERIFIED=1
      break
    fi
  fi
  sleep 2
done
if [[ "$SEED_VERIFIED" -ne 1 ]]; then
  echo "--- Expected seed rows ---" >&2
  printf '%s\n' "$EXPECTED_SEED" >&2
  echo "--- Actual target rows (phase=${LAST_PHASE}) ---" >&2
  printf '%s\n' "$ACTUAL_SEED" >&2
  die "seed row assertion failed within ${VERIFY_WAIT_TIMEOUT}s"
fi
echo "    Seed rows verified (3/3 matched in STREAMING phase)."

echo "==> [6/6] Executing live INSERT (1004), UPDATE (1002), and DELETE (1003) and asserting mirror..."
mysql_query_container "$SOURCE_CID" "shop" \
  "INSERT INTO orders (id, customer, amount, status) VALUES (1004, 'diana', 520.00, 'PAID'); UPDATE orders SET status='DELIVERED' WHERE id=1002; DELETE FROM orders WHERE id=1003;" \
  || die "failed to execute incremental DML on source-mysql"

EXPECTED_POST_DML=$'1001|alice|129.50|PAID\n1002|bob|89.00|DELIVERED\n1004|diana|520.00|PAID'
DML_DEADLINE=$(( $(date +%s) + VERIFY_WAIT_TIMEOUT ))
DML_VERIFIED=0
ACTUAL_TARGET=""
ACTUAL_SOURCE=""
while [[ "$(date +%s)" -lt "$DML_DEADLINE" ]]; do
  ACTUAL_TARGET="$(fetch_orders_canonical "$STATE_CID" "cdc_state" "orders_mirror")"
  ACTUAL_SOURCE="$(fetch_orders_canonical "$SOURCE_CID" "shop" "orders")"
  if [[ "$ACTUAL_TARGET" == "$EXPECTED_POST_DML" && "$ACTUAL_TARGET" == "$ACTUAL_SOURCE" ]]; then
    DML_VERIFIED=1
    break
  fi
  sleep 2
done

if [[ "$DML_VERIFIED" -ne 1 ]]; then
  echo "--- Expected post-DML target rows ---" >&2
  printf '%s\n' "$EXPECTED_POST_DML" >&2
  echo "--- Actual source rows (shop.orders) ---" >&2
  printf '%s\n' "$ACTUAL_SOURCE" >&2
  echo "--- Actual target rows (cdc_state.orders_mirror) ---" >&2
  printf '%s\n' "$ACTUAL_TARGET" >&2
  die "live INSERT/UPDATE/DELETE assertion failed: target state diverged from expected"
fi

echo ""
echo "=== Verified Target Table: cdc_state.orders_mirror ==="
docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$STATE_CID" \
  mysql --protocol=TCP -h 127.0.0.1 -uroot cdc_state -t -e "SELECT * FROM orders_mirror ORDER BY id;"
echo "Quickstart assertions PASSED (seed + INSERT 1004 + UPDATE 1002 + DELETE 1003 verified, runId=${RUN_ID})."
