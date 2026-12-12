#!/usr/bin/env bash
# Temporary, isolated MySQL source for the 10k-table SUBSCRIBE_BATCH measurement.
#
# Guardrails:
#   - only creates uniquely named `bmsrc-*` resources in cdc-runtime-acceptance;
#   - refuses to touch any resource it did not name itself;
#   - ClusterIP only: no NodePort, LoadBalancer or Ingress;
#   - credentials are generated on xjw, stored only in the new Secret, and never printed;
#   - no CDC load is started and no Pekko resource is modified.
#
# The acceptance API server is reachable only from xjw, so every kubectl call runs there.
set -euo pipefail

SSH_HOST=${SSH_HOST:-xjw}
NS=${NS:-cdc-runtime-acceptance}
DB=${DB:-cdc_bm}
IMAGE=${IMAGE:-mysql:8}
NAME=${NAME:-}
TABLES=${TABLES:-10000}

usage() {
  cat <<'EOF'
usage: source-mysql.sh <provision|verify|status|switch-plan|seed|cleanup> [--name bmsrc-xxxxxx] [--tables N]

  provision    create Secret, ConfigMap, PVC, Deployment and ClusterIP Service, then the DB/user
  verify       connect from xjw through the ClusterIP and print sanitized GTID/ROW/FULL facts
  status       show the resources, pod node and service type (never credential values)
  switch-plan  print the CDC_SOURCE_* switch steps; never applies them
  seed         create N empty tables in the source DB (not run by provision, starts no CDC load)
  cleanup      delete exactly the named resources; the PVC and its data are removed

  SSH_HOST (default xjw), NS, DB, IMAGE may be overridden by environment.
EOF
}
die() { echo "ERROR: $*" >&2; exit 1; }

cmd=${1:-}
[ -n "$cmd" ] || { usage; exit 2; }
shift || true
while [ $# -gt 0 ]; do
  case "$1" in
    --name) NAME=${2:?--name needs a value}; shift 2 ;;
    --tables) TABLES=${2:?--tables needs a value}; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

case "$cmd" in
  provision|verify|status|switch-plan|seed|cleanup) ;;
  *) usage; die "unknown command: $cmd" ;;
esac

if [ "$cmd" = provision ] && [ -z "$NAME" ]; then
  NAME="bmsrc-$(openssl rand -hex 3)"
fi
[ -n "$NAME" ] || die "--name is required for $cmd"
# Never let status/cleanup address an existing state-mysql or target-mysql.
[[ "$NAME" =~ ^bmsrc-[0-9a-f]{6}$ ]] || die "name must match bmsrc-<6 hex>"
[[ "$NS" == cdc-runtime-acceptance && "$DB" == cdc_bm ]] || die "unexpected namespace or database"
[[ "$IMAGE" =~ ^[a-zA-Z0-9_./:@-]+$ ]] || die "unexpected image reference"
[[ "$TABLES" =~ ^[0-9]+$ ]] || die "--tables must be numeric"

echo "target: ns=$NS name=$NAME db=$DB image=$IMAGE (via ssh $SSH_HOST)"
ssh -o BatchMode=yes -o ConnectTimeout=8 "$SSH_HOST" \
  "NS='$NS' DB='$DB' IMAGE='$IMAGE' NAME='$NAME' TABLES='$TABLES' CMD='$cmd' bash -c \"\$(cat)\"" <<'REMOTE'
set -euo pipefail
k() { kubectl -n "$NS" "$@"; }
die() { echo "ERROR: $*" >&2; exit 1; }
exists() { k get "$1" >/dev/null 2>&1; }
need() { exists "$1" || die "missing $1"; }
pod_name() { k get pod -l "cdc.test/run=$NAME" -o jsonpath='{.items[0].metadata.name}'; }
service_ip() { k get service "$NAME" -o jsonpath='{.spec.clusterIP}'; }
cdc_password() { k get secret "$NAME-credentials" -o jsonpath='{.data.cdc-password}' | base64 -d; }

provision() {
  for r in "deployment/$NAME" "service/$NAME" "configmap/$NAME-tuning" "secret/$NAME-credentials" "pvc/$NAME-data"; do
    exists "$r" && die "refusing to modify existing $r"
  done

  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  umask 077
  printf '%s' "$(openssl rand -hex 32)" > "$tmp/password"
  printf '%s' "$(openssl rand -hex 32)" > "$tmp/cdc-password"
  [ "$(wc -c < "$tmp/password")" -eq 64 ] || die "root password must be 64 bytes"
  [ "$(wc -c < "$tmp/cdc-password")" -eq 64 ] || die "cdc password must be 64 bytes"
  k create secret generic "$NAME-credentials" \
    --from-file=password="$tmp/password" --from-file=cdc-password="$tmp/cdc-password" >/dev/null
  rm -f "$tmp/password" "$tmp/cdc-password"

  server_id=$(( (RANDOM << 15 | RANDOM) % 900000 + 100000 ))

  k create -f - <<YAML
apiVersion: v1
kind: ConfigMap
metadata:
  name: $NAME-tuning
  labels: {cdc.test/run: "$NAME", cdc.test/component: source-mysql}
data:
  my.cnf: |
    [mysqld]
    server_id = $server_id
    gtid_mode = ON
    enforce_gtid_consistency = ON
    binlog_format = ROW
    binlog_row_image = FULL
    binlog_expire_logs_seconds = 86400
    innodb_buffer_pool_size = 512M
    max_connections = 200
---
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: $NAME-data
  labels: {cdc.test/run: "$NAME", cdc.test/component: source-mysql}
spec:
  accessModes: ["ReadWriteOnce"]
  storageClassName: local-path
  resources:
    requests:
      storage: 20Gi
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: $NAME
  labels: {cdc.test/run: "$NAME", cdc.test/component: source-mysql}
spec:
  replicas: 1
  strategy:
    type: Recreate
  selector:
    matchLabels: {cdc.test/run: "$NAME"}
  template:
    metadata:
      labels: {cdc.test/run: "$NAME", cdc.test/component: source-mysql}
    spec:
      nodeSelector:
        kubernetes.io/hostname: xjw
      containers:
        - name: mysql
          image: $IMAGE
          imagePullPolicy: IfNotPresent
          args: ["--defaults-extra-file=/etc/mysql/conf.d/my.cnf"]
          env:
            - name: MYSQL_ROOT_PASSWORD
              valueFrom:
                secretKeyRef: {name: "$NAME-credentials", key: password}
          ports:
            - containerPort: 3306
              name: mysql
          readinessProbe:
            exec:
              command: ["sh", "-c", "MYSQL_PWD=\$MYSQL_ROOT_PASSWORD mysql -uroot -Nse 'SELECT 1' >/dev/null"]
            initialDelaySeconds: 10
            periodSeconds: 5
            timeoutSeconds: 3
          resources:
            limits: {cpu: "2", memory: 3Gi}
            requests: {cpu: 200m, memory: 768Mi}
          volumeMounts:
            - {mountPath: /var/lib/mysql, name: data}
            - {mountPath: /etc/mysql/conf.d, name: tuning}
      volumes:
        - name: data
          persistentVolumeClaim: {claimName: "$NAME-data"}
        - name: tuning
          configMap: {name: "$NAME-tuning"}
---
apiVersion: v1
kind: Service
metadata:
  name: $NAME
  labels: {cdc.test/run: "$NAME", cdc.test/component: source-mysql}
spec:
  type: ClusterIP
  selector: {cdc.test/run: "$NAME"}
  ports:
    - name: mysql
      port: 3306
      targetPort: mysql
YAML

  k rollout status "deployment/$NAME" --timeout=240s >/dev/null
  pod=$(pod_name)
  [ -n "$pod" ] || die "pod not found for $NAME"

  pw=$(cdc_password)
  k exec -i "$pod" -- sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot' <<SQL
CREATE DATABASE IF NOT EXISTS \`$DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
CREATE USER IF NOT EXISTS 'cdc_source'@'%' IDENTIFIED BY '$pw';
ALTER USER 'cdc_source'@'%' IDENTIFIED BY '$pw';
GRANT SELECT, PROCESS, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'cdc_source'@'%';
GRANT ALL PRIVILEGES ON \`$DB\`.* TO 'cdc_source'@'%';
FLUSH PRIVILEGES;
SQL
  unset pw
  echo "provisioned name=$NAME"
  verify
}

verify() {
  need "service/$NAME"
  [ "$(k get service "$NAME" -o jsonpath='{.spec.type}')" = "ClusterIP" ] || die "service is not ClusterIP"
  ip=$(service_ip)
  [ -n "$ip" ] || die "service has no ClusterIP"
  pod=$(pod_name)
  node=$(k get pod "$pod" -o jsonpath='{.spec.nodeName}')
  pw=$(cdc_password)
  facts=$(MYSQL_PWD="$pw" mysql -h "$ip" -P 3306 -u cdc_source -D "$DB" --connect-timeout=5 -N -B -e \
    "SELECT VERSION(), @@server_id, @@server_uuid, @@gtid_mode, @@enforce_gtid_consistency, @@binlog_format, @@binlog_row_image, @@read_only, @@log_bin")
  MYSQL_PWD="$pw" mysql -h "$ip" -P 3306 -u cdc_source -D "$DB" --connect-timeout=5 -N -e \
    "SHOW BINARY LOG STATUS" >/dev/null 2>&1 ||
    MYSQL_PWD="$pw" mysql -h "$ip" -P 3306 -u cdc_source -D "$DB" --connect-timeout=5 -N -e \
      "SHOW MASTER STATUS" >/dev/null || die "binary log status failed (REPLICATION CLIENT missing)"
  unset pw

  echo "mysql_client=ok via=${ip}:3306 type=ClusterIP node=${node}"
  echo "$facts" | awk -F'\t' '{printf "version=%s server_id=%s\nserver_uuid=%s\ngtid_mode=%s enforce_gtid_consistency=%s binlog_format=%s binlog_row_image=%s read_only=%s log_bin=%s\n", $1, $2, $3, $4, $5, $6, $7, $8, $9}'
  [ "$(echo "$facts" | cut -f4)" = "ON" ] || die "gtid_mode is not ON"
  [ "$(echo "$facts" | cut -f6)" = "ROW" ] || die "binlog_format is not ROW"
  [ "$(echo "$facts" | cut -f7)" = "FULL" ] || die "binlog_row_image is not FULL"
  grep -qx "1" <<<"$(echo "$facts" | cut -f9)" || die "log_bin is not 1"
  echo "verification=ok"
}

status() {
  need "deployment/$NAME"
  k get deployment "$NAME" -o wide
  k get service "$NAME" -o wide
  k get pod -l "cdc.test/run=$NAME" -o wide
  k get pvc "$NAME-data"
  # Keys only; values are never printed.
  k get secret "$NAME-credentials" -o go-template='{{.metadata.name}} keys={{range $key, $value := .data}}{{$key}} {{end}}{{"\n"}}'
}

switch_plan() {
  need "service/$NAME"
  ip=$(service_ip)
  pw=$(cdc_password)
  uuid=$(MYSQL_PWD="$pw" mysql -h "$ip" -P 3306 -u cdc_source -D "$DB" --connect-timeout=5 -N -e "SELECT @@server_uuid")
  unset pw
  cat <<PLAN
# Not applied by this harness: the Pekko runtime Secret is in bigdata-lab, out of scope.
# 1. Point a NEW capture id at this instance. pekko_capture_readers pins lineage per
#    capture id (CaptureStoreSchema.initialize), so the existing \`primary\` row cannot be
#    repointed; a fresh state database also works.
# 2. Required runtime values:
CDC_SOURCE_HOST=$NAME.$NS.svc.cluster.local   # or $ip
CDC_SOURCE_PORT=3306
CDC_SOURCE_DATABASE=$DB
CDC_SOURCE_USER=cdc_source
CDC_SOURCE_PASSWORD=                          # secret/$NAME-credentials key cdc-password; never print
CDC_SOURCE_LINEAGE=$uuid
# 3. invariant: source @@server_uuid == CDC_SOURCE_LINEAGE (SharedCaptureStartupSupport.inspectSourcePreconditions)
#    and @@binlog_format=ROW, @@binlog_row_image=FULL.
# 4. state-lineage stays the state-mysql @@server_uuid and must differ from the source lineage.
# 5. first startup creates pekko_capture_control.generation as MEDIUMTEXT; supportsBatchMarkers
#    decides whether the page fits. An old VARCHAR column falls back to per-table markers.
PLAN
}

seed() {
  need "deployment/$NAME"
  pod=$(pod_name)
  [ -n "$pod" ] || die "pod not found for $NAME"
  k exec -i "$pod" -- sh -c "MYSQL_PWD=\"\$MYSQL_ROOT_PASSWORD\" mysql -uroot -D '$DB'" <<SQL
DROP PROCEDURE IF EXISTS seed_bm_tables;
DELIMITER //
CREATE PROCEDURE seed_bm_tables(IN n INT)
BEGIN
  DECLARE i INT DEFAULT 0;
  WHILE i < n DO
    SET @ddl = CONCAT('CREATE TABLE IF NOT EXISTS t_', LPAD(i, 5, '0'), ' (id BIGINT PRIMARY KEY, v VARCHAR(64)) ENGINE=InnoDB');
    PREPARE st FROM @ddl;
    EXECUTE st;
    DEALLOCATE PREPARE st;
    SET i = i + 1;
  END WHILE;
END//
DELIMITER ;
CALL seed_bm_tables($TABLES);
DROP PROCEDURE seed_bm_tables;
SQL
  echo "seeded tables=$TABLES db=$DB (no CDC load started)"
}

cleanup() {
  k delete "deployment/$NAME" "service/$NAME" "configmap/$NAME-tuning" "secret/$NAME-credentials" "pvc/$NAME-data" \
    --ignore-not-found --wait=true
  echo "cleaned $NAME (PVC data deleted)"
}

case "$CMD" in
  provision) provision ;;
  verify) verify ;;
  status) status ;;
  switch-plan) switch_plan ;;
  seed) seed ;;
  cleanup) cleanup ;;
esac
REMOTE
