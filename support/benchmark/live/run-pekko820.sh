#!/usr/bin/env bash
# Run from an isolated staging directory containing bench.py and pekko820.py.
set -eo pipefail
umask 077
source ../env.sh >/dev/null
set -u
export STATE_DB=cdc820r1212
: "${ALLOW_OWNER_DELETE:?Set yes to authorize the three takeover trials}"
[[ $ALLOW_OWNER_DELETE == yes ]]
exec 9>.pekko820.lock
flock -n 9
out=${1:-pekko820_$(date -u +%Y%m%dT%H%M%SZ)}
case "${2:-full}" in
    full) mkdir "$out" ;;
    takeover-only)
        # Fresh directory with the 19 completed non-takeover trials from the same run.
        [[ $(find "$out" -name '*.jsonl' | wc -l) -eq 19 ]]
        [[ ! -e "$out/sha256.txt" ]] && ! compgen -G "$out/takeover*" >/dev/null || exit 1
        ;;
    *) exit 2 ;;
esac
sha256sum bench.py pekko820.py run-pekko820.sh summarize_pekko820.py verify_pekko820.py >"$out/sha256.txt"
trial() {
    local mode=$1 rep=$2
    local name=$mode$rep
    echo "$(date -u +%FT%TZ) $out/$name"
    python3 -Bu pekko820.py "$mode" >"$out/$name.jsonl.part" 2>"$out/$name.stderr"
    mv "$out/$name.jsonl.part" "$out/$name.jsonl"
    if [[ $mode == takeover ]]; then
        kubectl -n "$NS" rollout status deploy/pekko-cdc-capture --timeout=180s
    fi
}
if [[ ${2:-full} == full ]]; then
    for i in {1..6}; do trial snapshot "$i"; done
    trial multi 1
    for i in {1..3}; do trial burst "$i"; trial stress "$i"; done
    for m in dynamic poison; do for i in {1..3}; do trial "$m" "$i"; done; done
fi
for i in {1..3}; do trial takeover "$i"; done
python3 -B summarize_pekko820.py "$out" >"$out/summary.json"
echo "$(date -u +%FT%TZ) complete $out"
