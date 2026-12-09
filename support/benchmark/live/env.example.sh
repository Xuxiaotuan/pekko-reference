#!/usr/bin/env bash
# Endpoint contract for the live harness. Copy to `env.sh`, fill in your own values, then `source` it.
#
# The recorded 2026-12-09 campaign used a source replica on :32372 and a separate target/state MySQL on
# :32373. Those addresses are deliberately NOT stored here: this repository is public, and the harness needs
# endpoints, not a captured cluster. Any MySQL 8 pair with binlog enabled will do.
#
# Passwords are read from the environment on purpose. Never commit `env.sh`.

# --- source (the instance being captured, must have binlog_format=ROW) ---
export SRC_HOST="${SRC_HOST:-127.0.0.1}"
export SRC_PORT="${SRC_PORT:-3306}"
export SRC_DB="${SRC_DB:-pekko_cdc_runtime_acceptance}"
export SRC_USER="${SRC_USER:-pekko_cdc_runtime}"
export SRC_PASS="${SRC_PASS:?set SRC_PASS}"

# --- target / state (control plane, shared log L, per-table journals J, and the benchmark tables) ---
export TGT_HOST="${TGT_HOST:-127.0.0.1}"
export TGT_PORT="${TGT_PORT:-3306}"
export TGT_DB="${TGT_DB:-cdc_runtime}"
export TGT_USER="${TGT_USER:-cdc_control}"
export TGT_PASS="${TGT_PASS:?set TGT_PASS}"

# --- control plane (NodePort of the capture API) ---
export CDC_API="${CDC_API:-http://127.0.0.1:31380}"

# --- Kubernetes names, only needed by the Flink arm ---
export NS="${NS:-bigdata-lab}"
export JM="${JM:-deploy/flink-bench-jm}"
