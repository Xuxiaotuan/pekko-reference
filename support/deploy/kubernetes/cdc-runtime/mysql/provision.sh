#!/usr/bin/env bash
# Provisions the two MySQL instances with the roles the CDC runtime expects.
#
# Credentials are read from the Secrets the CDC runtime already mounts, so this script never introduces a second copy
# of a password and never prints one. `set -x` is deliberately not used for that reason.
#
# Roles:
#   cdc_control  state domain (L capture log, J journal, D anchors, control catalog) and, on the target instance, the
#                business tables plus the group ledger. Two instances, two separate accounts with the same name only
#                because the runtime configuration names one user per endpoint.
#   cdc_sdk      capture-log writer; separately accountable so a log-append problem is attributable.
#   cdc_gc       partition/GC maintenance, so a destructive operation cannot be issued by the hot path account.
set -euo pipefail

NS=cdc-runtime-acceptance
# The runtime Secret lives with the CDC pods, which are not in the MySQL namespace.
RUNTIME_NS=bigdata-lab
STATE_PORT=32373
TARGET_PORT=32374

secret_value() {
  local ns=$1 name=$2 key=$3
  kubectl -n "$ns" get secret "$name" -o jsonpath="{.data.$key}" | base64 -d
}

STATE_ROOT=$(secret_value "$NS" state-root password)
TARGET_ROOT=$(secret_value "$NS" target-root password)
CONTROL_PASSWORD=$(secret_value "$RUNTIME_NS" pekko-cdc-runtime-config CDC_STATE_PASSWORD)
SDK_PASSWORD=$(secret_value "$RUNTIME_NS" pekko-cdc-runtime-config CDC_STATE_SDK_PASSWORD)

STATE_DB=${STATE_DB:-cdc_state}
TARGET_DB=${TARGET_DB:-cdc_target}

apply_state() {
  mysql -h 127.0.0.1 -P "$STATE_PORT" -uroot -p"$STATE_ROOT" 2>/dev/null <<SQL
CREATE DATABASE IF NOT EXISTS \`$STATE_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
CREATE USER IF NOT EXISTS 'cdc_control'@'%' IDENTIFIED BY '$CONTROL_PASSWORD';
CREATE USER IF NOT EXISTS 'cdc_sdk'@'%'     IDENTIFIED BY '$SDK_PASSWORD';
CREATE USER IF NOT EXISTS 'cdc_gc'@'%'      IDENTIFIED BY '$CONTROL_PASSWORD';
ALTER USER 'cdc_control'@'%' IDENTIFIED BY '$CONTROL_PASSWORD';
ALTER USER 'cdc_sdk'@'%'     IDENTIFIED BY '$SDK_PASSWORD';
ALTER USER 'cdc_gc'@'%'      IDENTIFIED BY '$CONTROL_PASSWORD';
GRANT ALL PRIVILEGES ON \`$STATE_DB\`.* TO 'cdc_control'@'%';
GRANT ALL PRIVILEGES ON \`$STATE_DB\`.* TO 'cdc_sdk'@'%';
GRANT ALL PRIVILEGES ON \`$STATE_DB\`.* TO 'cdc_gc'@'%';
FLUSH PRIVILEGES;
SQL
}

apply_target() {
  mysql -h 127.0.0.1 -P "$TARGET_PORT" -uroot -p"$TARGET_ROOT" 2>/dev/null <<SQL
CREATE DATABASE IF NOT EXISTS \`$TARGET_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
CREATE USER IF NOT EXISTS 'cdc_control'@'%' IDENTIFIED BY '$CONTROL_PASSWORD';
ALTER USER 'cdc_control'@'%' IDENTIFIED BY '$CONTROL_PASSWORD';
GRANT ALL PRIVILEGES ON \`$TARGET_DB\`.* TO 'cdc_control'@'%';
FLUSH PRIVILEGES;
SQL
}

verify() {
  local port=$1 root=$2 db=$3
  local pool
  pool=$(mysql -h 127.0.0.1 -P "$port" -uroot -p"$root" -N -e "SELECT @@innodb_buffer_pool_size/1024/1024" 2>/dev/null)
  local count
  count=$(mysql -h 127.0.0.1 -P "$port" -u cdc_control -p"$CONTROL_PASSWORD" -N -e \
    "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='$db'" 2>/dev/null)
  echo "port=$port db=$db buffer_pool_mb=$pool schema_visible=$count"
  if [ "$count" != "1" ]; then
    echo "FAIL: cdc_control cannot see $db on port $port" >&2
    exit 1
  fi
}

# Use the checked-in DDL before streaming is enabled. Never recreate an existing ledger or erase its evidence.
script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
ledger_ddl=${1:-"$script_dir/../../../../../common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-schema.sql"}
if [[ ! -r "$ledger_ddl" ]]; then
  echo "Target ledger DDL not readable; pass its path as the first argument." >&2
  exit 1
fi
apply_state
apply_target
MYSQL_PWD="$CONTROL_PASSWORD" mysql -h 127.0.0.1 -P "$TARGET_PORT" -u cdc_control -D "$TARGET_DB" < "$ledger_ddl"
verify "$STATE_PORT" "$STATE_ROOT" "$STATE_DB"
verify "$TARGET_PORT" "$TARGET_ROOT" "$TARGET_DB"
echo "provision: OK"
