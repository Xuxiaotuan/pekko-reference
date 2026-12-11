#!/usr/bin/env python3
"""One-off: annotate the remaining swallowed-exception sites with the reason they are safe.

Idempotent: a site that already carries `swallowed:` is skipped, so re-running after a line shift is harmless.
Each entry is (file, 1-based line of the `catch` line, reason).
"""
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]

SITES = [
    # --- resource cleanup on a path that is already unwinding or shutting down ---
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcRuntimeLeaseStore.scala", 62,
     "rollback on the failure path; the original error is rethrown immediately after"),
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcSourceCatalogDiscovery.scala", 79,
     "closing a discovery connection in a finally; the result is already built"),
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/jdbc/CdcConnectionPool.scala", 121,
     "closing a pool during shutdown; the pool is already removed from the map"),
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureControlClient.scala", 250,
     "closing a control connection in a finally; any real error is already propagating"),
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/telemetry/WormholeHeartbeatDatamarker.scala", 77,
     "closing the heartbeat connection in a finally; the epoch was already returned"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresLogicalCaptureEngine.scala", 607,
     "closing the owner connection; the reference is nulled either way so it cannot be reused"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresSlotWalStreamSource.scala", 63,
     "closing the previous poll connection after it is detached from the field"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/guard/CaptureStartupGuard.scala", 165,
     "unregistering a stale MBean left by a prior incarnation; absence is the normal case"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunLoop.scala", 315,
     "closing the lease connection on the GET_LOCK failure path, which rethrows the original error"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunLoop.scala", 322,
     "closing the lease connection after GET_LOCK returned not-acquired; the caller retries"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/BootstrapRunLoop.scala", 391,
     "closing the lease connection in a finally after the guarded work has completed"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/LedgerRetentionGuard.scala", 125,
     "closing the retention connection; failures here are already reported as a failed trim pass"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala", 670,
     "rollback helper used while unwinding; the caller throws the original failure"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala", 675,
     "close helper used in finally blocks; an unclosed connection is returned by the pool's own eviction"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/mysql/MySQLCdcApplyEngine.scala", 679,
     "logging callback failure must never replace the error being reported"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala", 239,
     "closing the apply connection in a finally; the original error is rethrown"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/sink/postgres/PostgresSinkApplyEngine.scala", 591,
     "rollback helper used while unwinding"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcCaptureRuntime.scala", 402,
     "requesting reader close during drain; the reader is discarded regardless"),

    # --- best-effort hints: the authoritative path is durable state, not this call ---
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/ddata/CdcNodeTelemetryActor.scala", 129,
     "node heartbeat telemetry only; a missed beat shows up as staleness in the cluster view"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala", 87,
     "push hint; the reader falls back to polling L when a push is missed"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala", 190,
     "quarantine notification; the subscription is already marked quarantined in durable state"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedCaptureCallbackRouter.scala", 392,
     "auto-route hint; the schema itself is already persisted by rememberSchema above"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/mysql/SharedMySQLCapture.scala", 661,
     "diagnostic observer failure must not fail the capture callback it describes"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/postgres/PostgresLogicalCaptureEngine.scala", 293,
     "push hint; the reader falls back to polling the slot"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CaptureGarbageCollector.scala", 117,
     "pause notification; the subscription row is already written by the statement above"),
    ("capture/src/main/scala/cn/xuyinyin/magic/cdc/capture/runtime/CdcCaptureRuntime.scala", 477,
     "auto-route evaluation hint; a missed evaluation is reported by the next catalog sweep"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableActor.scala", 657,
     "best-effort wake after passivation; the reconciler re-wakes this table on its next tick"),
    ("worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala", 130,
     "hotness bookkeeping only; it affects the active-entity gauge, not whether the table streams"),

    # --- deliberate: the object may legitimately be absent ---
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStoreSchema.scala", 165,
     "legacy manifest rewrite; the table or column does not exist on a fresh install"),
    ("common/src/main/scala/cn/xuyinyin/magic/cdc/control/CdcTaskStoreSchema.scala", 170,
     "legacy manifest rewrite; the table or column does not exist on a fresh install"),
]


def main() -> int:
    changed = 0
    for rel, lineno, reason in SITES:
        path = ROOT / rel
        lines = path.read_text().splitlines(keepends=True)
        idx = lineno - 1
        if idx >= len(lines):
            print(f"MISS {rel}:{lineno} (file has {len(lines)} lines)", file=sys.stderr)
            return 1
        target = lines[idx]
        if "swallowed:" in target:
            continue
        if "catch" not in target:
            # The site moved; find the nearest `catch` within a small window so a one-line shift is not fatal.
            window = range(max(0, idx - 3), min(len(lines), idx + 4))
            moved = [i for i in window if "catch" in lines[i] and "NonFatal(_) => ()" in lines[i]]
            if len(moved) != 1:
                print(f"AMBIGUOUS {rel}:{lineno} -> {moved}", file=sys.stderr)
                return 1
            idx = moved[0]
            target = lines[idx]
        indent = target[: len(target) - len(target.lstrip())]
        stripped = target.rstrip("\r\n")
        lines[idx] = f"{stripped} // swallowed: {reason}\n"
        path.write_text("".join(lines))
        changed += 1
    print(f"annotated {changed} site(s)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
