#!/bin/bash
# Which public API paths hang, and which answer? Run inside a capture pod.
set -u
for path in /api/v1/cdc-captures "/api/v1/cdc-tasks?pageSize=2" /health /api/v1/cdc-tasks; do
  code=$(curl -s -m 6 -o /dev/null -w '%{http_code}' "http://127.0.0.1:8080${path}" 2>/dev/null)
  printf '%-30s %s\n' "$path" "${code:-none}"
done
