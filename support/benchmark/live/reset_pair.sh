#!/usr/bin/env bash
# Reset one benchmark table pair (source + target mirror) to an empty, schema-identical state.
# Requires env.example.sh (see README).
set -euo pipefail
T="${1:?table name}"
: "${SRC_PASS:?}" "${TGT_PASS:?}"

MYSQL_PWD="$SRC_PASS" mysql -h "$SRC_HOST" -P "$SRC_PORT" -u "$SRC_USER" -D "$SRC_DB" <<SQL
DROP TABLE IF EXISTS \`$T\`;
CREATE TABLE \`$T\` (
  id BIGINT NOT NULL,
  grp INT NOT NULL,
  payload VARCHAR(256) NOT NULL,
  sent_ms BIGINT NOT NULL,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
SQL

MYSQL_PWD="$TGT_PASS" mysql -h "$TGT_HOST" -P "$TGT_PORT" -u "$TGT_USER" -D "$TGT_DB" <<SQL
DROP TABLE IF EXISTS \`${T}_mirror\`;
CREATE TABLE \`${T}_mirror\` (
  id BIGINT NOT NULL,
  grp INT NOT NULL,
  payload VARCHAR(256) NOT NULL,
  sent_ms BIGINT NOT NULL,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
DELETE FROM pekko_bootstrap_targets WHERE table_name = '${T}_mirror';
SQL

echo "reset $T / ${T}_mirror"
