#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/../../.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/support/deploy/local/docker-compose.yml"

export MYSQL_ROOT_PASSWORD="${MYSQL_ROOT_PASSWORD:-root_local_pass}"
export CDC_SOURCE_PASSWORD="${CDC_SOURCE_PASSWORD:-source_local_pass}"
export CDC_STATE_PASSWORD="${CDC_STATE_PASSWORD:-state_local_pass}"
export CDC_SDK_PASSWORD="${CDC_SDK_PASSWORD:-sdk_local_pass}"

echo "==> [1/5] Starting source-mysql and state-mysql containers..."
CDC_SOURCE_LINEAGE="00000000-0000-0000-0000-000000000000" \
CDC_STATE_LINEAGE="00000000-0000-0000-0000-000000000000" \
  docker compose -f "$COMPOSE_FILE" up -d --wait source-mysql state-mysql

SOURCE_CID="$(CDC_SOURCE_LINEAGE=x CDC_STATE_LINEAGE=x docker compose -f "$COMPOSE_FILE" ps -q source-mysql)"
STATE_CID="$(CDC_SOURCE_LINEAGE=x CDC_STATE_LINEAGE=x docker compose -f "$COMPOSE_FILE" ps -q state-mysql)"

export CDC_SOURCE_LINEAGE="$(docker exec "$SOURCE_CID" mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -Nse 'SELECT @@server_uuid')"
export CDC_STATE_LINEAGE="$(docker exec "$STATE_CID" mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -Nse 'SELECT @@server_uuid')"

echo "    Source MySQL server_uuid = $CDC_SOURCE_LINEAGE"
echo "    State  MySQL server_uuid = $CDC_STATE_LINEAGE"

echo "==> [2/5] Launching pekko-cdc-worker (x2) and pekko-cdc-capture..."
docker compose -f "$COMPOSE_FILE" up -d cdc-worker-1 cdc-worker-2 cdc-capture

echo "==> [3/5] Waiting for Capture Master API & Web UI (http://127.0.0.1:8080/ui)..."
for _ in $(seq 1 60); do
  if curl -fsS http://127.0.0.1:8080/api/v1/cdc-status >/dev/null 2>&1; then
    break
  fi
  sleep 2
done

echo "==> [4/5] Submitting resident table sync task (shop.orders -> cdc_state.orders_mirror)..."
curl -fsS -X POST http://127.0.0.1:8080/api/v1/cdc-tasks \
  -H 'Content-Type: application/json' \
  -d '{"requestId":"quickstart-orders-1","captureId":"primary","table":"orders","targetTable":"orders_mirror","generation":"quickstart-1"}'
echo ""

echo "==> [5/5] Inserting live incremental row (id=1004) on source-mysql and verifying mirror..."
sleep 6
docker exec "$SOURCE_CID" mysql -uroot -p"$MYSQL_ROOT_PASSWORD" shop \
  -e "INSERT INTO orders VALUES (1004, 'diana', 520.00, 'PAID'); UPDATE orders SET status='DELIVERED' WHERE id=1002;"
sleep 4

echo ""
echo "=== Target Table: cdc_state.orders_mirror ==="
docker exec "$STATE_CID" mysql -uroot -p"$MYSQL_ROOT_PASSWORD" cdc_state \
  -t -e "SELECT * FROM orders_mirror ORDER BY id;"
echo "Quickstart succeeded! Tear down anytime with: docker compose -f support/deploy/local/docker-compose.yml down -v"
