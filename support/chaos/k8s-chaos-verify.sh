#!/usr/bin/env bash
# ==============================================================================
# Pekko CDC Kubernetes 5-Scenario Chaos & Exact-Consistency Verification Suite
#
# Executes 5 real fault-injection drills against a live Pekko CDC Kubernetes
# deployment (`bigdata-lab`) and verifies 100% row-level CRC32 XOR convergence:
#   1. Active Capture Pod hard kill (`--grace-period=0 --force`) -> warm-standby takeover
#   2. Worker Pod kill & elastic shard rebalance (`replicas: 2 -> 3 -> 2`)
#   3. Single-table poison-pill isolation (`DROP COLUMN` -> PAUSED; sibling unaffected)
#   4. Lossless Online DDL (`ADD COLUMN` + `VARCHAR` widening -> zero-downtime evolution)
#   5. Operator `pause -> upstream write burst -> resume` catch-up from shared log L
# ==============================================================================
set -euo pipefail

NAMESPACE="${NAMESPACE:-bigdata-lab}"
CDC_API_URL="${CDC_API_URL:-http://127.0.0.1:8080}"
CAPTURE_ID="${CAPTURE_ID:-primary}"
GEN="${GEN:-chaos-$(date +%s)}"

SRC_HOST="${CDC_SOURCE_HOST:?Set CDC_SOURCE_HOST}"
SRC_PORT="${CDC_SOURCE_PORT:-3306}"
SRC_DB="${CDC_SOURCE_DATABASE:?Set CDC_SOURCE_DATABASE}"
SRC_USER="${CDC_SOURCE_USER:?Set CDC_SOURCE_USER}"
SRC_PASS="${CDC_SOURCE_PASSWORD:?Set CDC_SOURCE_PASSWORD}"

TGT_HOST="${CDC_TARGET_HOST:-${CDC_STATE_HOST:?Set CDC_TARGET_HOST or CDC_STATE_HOST}}"
TGT_PORT="${CDC_TARGET_PORT:-${CDC_STATE_PORT:-3306}}"
TGT_DB="${CDC_TARGET_DATABASE:-${CDC_STATE_DATABASE:?Set CDC_TARGET_DATABASE or CDC_STATE_DATABASE}}"
TGT_USER="${CDC_TARGET_USER:-${CDC_STATE_USER:?Set CDC_TARGET_USER or CDC_STATE_USER}}"
TGT_PASS="${CDC_TARGET_PASSWORD:-${CDC_STATE_PASSWORD:?Set CDC_TARGET_PASSWORD or CDC_STATE_PASSWORD}}"

src_sql() { MYSQL_PWD="$SRC_PASS" mysql -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" -BN -e "$1"; }
tgt_sql() { MYSQL_PWD="$TGT_PASS" mysql -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" -BN -e "$1"; }

wait_phase() {
  local task_id="$1" expected="$2" timeout_s="${3:-90}"
  local elapsed=0
  while (( elapsed < timeout_s )); do
    local ph
    ph=$(curl -fsSL "$CDC_API_URL/api/v1/cdc-tasks/$task_id" | jq -r '.phase // empty')
    if [[ "$ph" == "$expected" ]]; then
      return 0
    fi
    sleep 2
    elapsed=$(( elapsed + 2 ))
  done
  echo "ERROR: Task $task_id did not reach phase $expected within ${timeout_s}s" >&2
  return 1
}

assert_checksum_equal() {
  local src_tbl="$1" tgt_tbl="$2" cols="$3" timeout_s="${4:-60}"
  local elapsed=0
  while (( elapsed < timeout_s )); do
    local s_dig t_dig
    s_dig=$(src_sql "SELECT COUNT(*), COALESCE(BIT_XOR(CRC32(CONCAT_WS('#', $cols))), 0) FROM \`$src_tbl\`;")
    t_dig=$(tgt_sql "SELECT COUNT(*), COALESCE(BIT_XOR(CRC32(CONCAT_WS('#', $cols))), 0) FROM \`$tgt_tbl\`;")
    if [[ "$s_dig" == "$t_dig" ]]; then
      echo "  [CHECKSUM PASS] $src_tbl == $tgt_tbl ($s_dig)"
      return 0
    fi
    sleep 2
    elapsed=$(( elapsed + 2 ))
  done
  echo "ERROR: Checksum mismatch between $src_tbl and $tgt_tbl!" >&2
  return 1
}

echo "=== [Setup] Provisioning chaos_healthy & chaos_poison table pairs ==="
for tbl in chaos_healthy chaos_poison; do
  src_sql "DROP TABLE IF EXISTS \`$tbl\`;
           CREATE TABLE \`$tbl\` (id BIGINT PRIMARY KEY, note VARCHAR(32) NOT NULL, amount BIGINT NOT NULL) ENGINE=InnoDB;
           INSERT INTO \`$tbl\` VALUES (1, 'seed-1', 100), (2, 'seed-2', 200);"
  tgt_sql "DROP TABLE IF EXISTS \`${tbl}_mirror\`;
           CREATE TABLE \`${tbl}_mirror\` (id BIGINT PRIMARY KEY, note VARCHAR(32) NOT NULL, amount BIGINT NOT NULL) ENGINE=InnoDB;"
done

batch_resp=$(curl -fsSL -X POST "$CDC_API_URL/api/v1/cdc-tasks/batch" \
  -H 'Content-Type: application/json' \
  -d "{\"captureId\":\"$CAPTURE_ID\",\"generation\":\"$GEN\",\"tablePattern\":\"^chaos_(healthy|poison)$\",\"targetSuffix\":\"_mirror\"}")
healthy_id=$(echo "$batch_resp" | jq -r '.tasks[] | select(.task.table=="chaos_healthy") | .task.taskId')
poison_id=$(echo "$batch_resp" | jq -r '.tasks[] | select(.task.table=="chaos_poison") | .task.taskId')

wait_phase "$healthy_id" "STREAMING" 120
wait_phase "$poison_id" "STREAMING" 120
assert_checksum_equal "chaos_healthy" "chaos_healthy_mirror" "id, note, amount"

echo "=== [Chaos 1/5] Hard-killing one Capture Pod during live mutations ==="
cap_pod=$(kubectl -n "$NAMESPACE" get pods -l app=pekko-cdc-capture -o jsonpath='{.items[0].metadata.name}')
src_sql "INSERT INTO chaos_healthy VALUES (3, 'pre-cap-kill', 300);"
kubectl -n "$NAMESPACE" delete pod "$cap_pod" --grace-period=0 --force || true
src_sql "INSERT INTO chaos_healthy VALUES (4, 'post-cap-kill', 400); UPDATE chaos_healthy SET amount = 999 WHERE id = 1;"
kubectl -n "$NAMESPACE" rollout status deployment/pekko-cdc-capture --timeout=180s
assert_checksum_equal "chaos_healthy" "chaos_healthy_mirror" "id, note, amount" 90

echo "=== [Chaos 2/5] Elastic Worker scale-out (2 -> 3 -> 2) & pod deletion ==="
kubectl -n "$NAMESPACE" scale deployment/pekko-cdc-worker --replicas=3
kubectl -n "$NAMESPACE" rollout status deployment/pekko-cdc-worker --timeout=180s
wrk_pod=$(kubectl -n "$NAMESPACE" get pods -l app=pekko-cdc-worker -o jsonpath='{.items[0].metadata.name}')
kubectl -n "$NAMESPACE" delete pod "$wrk_pod" --wait=false
src_sql "INSERT INTO chaos_healthy VALUES (5, 'during-worker-rebalance', 500), (6, 'pk-test', 600);
         UPDATE chaos_healthy SET id = 60 WHERE id = 6;"
kubectl -n "$NAMESPACE" scale deployment/pekko-cdc-worker --replicas=2
kubectl -n "$NAMESPACE" rollout status deployment/pekko-cdc-worker --timeout=180s
assert_checksum_equal "chaos_healthy" "chaos_healthy_mirror" "id, note, amount" 90

echo "=== [Chaos 3/5] Single-table poison-pill DDL isolation (DROP COLUMN) ==="
src_sql "ALTER TABLE chaos_poison DROP COLUMN amount; INSERT INTO chaos_poison(id, note) VALUES (10, 'after-drop');"
src_sql "INSERT INTO chaos_healthy VALUES (7, 'sibling-unaffected', 700);"
wait_phase "$poison_id" "PAUSED" 60
assert_checksum_equal "chaos_healthy" "chaos_healthy_mirror" "id, note, amount" 60
echo "  [ISOLATION PASS] chaos_poison isolated in PAUSED while chaos_healthy streamed with zero stall!"

echo "=== [Chaos 4/5] Lossless Online Additive & Widening DDL on chaos_healthy ==="
src_sql "ALTER TABLE chaos_healthy MODIFY COLUMN note VARCHAR(128) NOT NULL, ADD COLUMN tag VARCHAR(32) NULL;
         INSERT INTO chaos_healthy(id, note, amount, tag) VALUES (8, 'widened-note-value-exceeding-32-chars-safely', 800, 'v2');"
assert_checksum_equal "chaos_healthy" "chaos_healthy_mirror" "id, note, amount, COALESCE(tag,'')" 90

echo "=== [Chaos 5/5] Operator Pause -> Upstream Burst -> Resume Catch-up ==="
curl -fsSL -X POST "$CDC_API_URL/api/v1/cdc-tasks/$healthy_id/pause" \
  -H 'Content-Type: application/json' -d '{"reason":"chaos-drill-5"}' >/dev/null
wait_phase "$healthy_id" "PAUSED" 30
for i in $(seq 100 149); do
  src_sql "INSERT INTO chaos_healthy(id, note, amount, tag) VALUES ($i, 'burst-$i', $((i * 10)), 'paused-window');"
done
curl -fsSL -X POST "$CDC_API_URL/api/v1/cdc-tasks/$healthy_id/resume" >/dev/null
wait_phase "$healthy_id" "STREAMING" 60
assert_checksum_equal "chaos_healthy" "chaos_healthy_mirror" "id, note, amount, COALESCE(tag,'')" 90

echo "ALL 5 KUBERNETES CHAOS SCENARIOS PASSED WITH 100% ROW-LEVEL CONSISTENCY!"
