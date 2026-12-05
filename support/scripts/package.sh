#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
exec sbt "$@" \
  'pekko-cdc-capture/Universal/stage' \
  'pekko-cdc-worker/Universal/stage' \
  'pekko-cdc-capture/Docker/stage' \
  'pekko-cdc-worker/Docker/stage'
