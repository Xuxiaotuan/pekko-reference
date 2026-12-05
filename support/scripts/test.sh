#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
exec sbt "$@" 'Test / compile' test
