#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
ROLE="${1:-worker}"
case "$ROLE" in
  capture) exec sbt runCdcCapture ;;
  worker)  exec sbt runCdcWorker ;;
  *)       echo "Usage: $0 [capture|worker]" >&2; exit 1 ;;
esac
