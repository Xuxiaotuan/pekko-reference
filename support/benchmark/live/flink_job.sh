#!/usr/bin/env bash
# Submit one Flink CDC 3.6 (Flink 1.20) MySQL -> MySQL job for a single table.
# Usage: flink_job.sh <source_table> <server_id_range>
set -euo pipefail

TABLE="${1:?source table}"
SERVER_ID="${2:-6301-6304}"
NS="${NS:-bigdata-lab}"
JM="${JM:-deploy/flink-bench-jm}"

: "${SRC_PASS:?}"
: "${TGT_PASS:?}"
: "${SRC_HOST:?}" "${TGT_HOST:?}"

umask 077
sql=$(mktemp /tmp/flink-bench/job.XXXXXX.sql)
trap 'rm -f "$sql"' EXIT

cat > "$sql" <<SQL
SET 'execution.runtime-mode' = 'streaming';
SET 'execution.checkpointing.interval' = '3s';
SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE';
SET 'pipeline.name' = 'flink-cdc-bench-${TABLE}';
SET 'parallelism.default' = '1';

CREATE TABLE src_${TABLE} (
  id BIGINT,
  grp INT,
  payload STRING,
  sent_ms BIGINT,
  PRIMARY KEY (id) NOT ENFORCED
) WITH (
  'connector' = 'mysql-cdc',
  'hostname' = '${SRC_HOST}',
  'port' = '${SRC_PORT}',
  'username' = '${SRC_USER}',
  'password' = '${SRC_PASS}',
  'database-name' = '${SRC_DB}',
  'table-name' = '${TABLE}',
  'scan.startup.mode' = 'initial',
  'scan.incremental.snapshot.enabled' = 'true',
  'server-id' = '${SERVER_ID}',
  'server-time-zone' = 'Asia/Shanghai'
);

CREATE TABLE sink_${TABLE} (
  id BIGINT,
  grp INT,
  payload STRING,
  sent_ms BIGINT,
  PRIMARY KEY (id) NOT ENFORCED
) WITH (
  'connector' = 'jdbc',
  'url' = 'jdbc:mysql://${TGT_HOST}:${TGT_PORT}/${TGT_DB}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC',
  'username' = '${TGT_USER}',
  'password' = '${TGT_PASS}',
  'table-name' = '${TABLE}_mirror',
  'sink.buffer-flush.max-rows' = '1000',
  'sink.buffer-flush.interval' = '200ms',
  'sink.max-retries' = '3'
);

INSERT INTO sink_${TABLE} SELECT id, grp, payload, sent_ms FROM src_${TABLE};
SQL

timeout 300 kubectl -n "$NS" exec -i "$JM" -- bash -c '
  set -euo pipefail
  umask 077
  tmp=$(mktemp /tmp/flink_job.XXXXXX.sql)
  trap "rm -f \"$tmp\"" EXIT
  cat > "$tmp"
  /opt/flink/bin/sql-client.sh -f "$tmp" 2>&1 | sed -E "s/('\''password'\''[[:space:]]*=[[:space:]]*)'\''[^'\'']*'\''/\1'\''<REDACTED>'\''/g"
' < "$sql"
