"""Measure new bindings after an upgrade without replaying the original catalog."""

import os
from contextlib import ExitStack
import secrets
import time

import bench
from cold_progress import emit, warm


def main():
    if bench.SRC["db"] != "cdc_bm" or os.environ["STATE_DB"] != "cdc10kr1212":
        raise RuntimeError("Only the isolated batch marker fixture is supported")
    state = bench.Sql(
        {
            k: os.environ["STATE_" + ("PASS" if k == "password" else k.upper())]
            for k in bench.SRC
        }
    )
    src, tgt = bench.Sql(bench.SRC), bench.Sql(bench.TGT)
    prefix = "probe" + secrets.token_hex(4)
    names = [f"{prefix}_{i:03d}" for i in range(256)]
    creation_attempted = False
    try:
        # Reject collisions without ever deleting pre-existing tables.
        for db, suffix in [(src, ""), (tgt, "_" + prefix)]:
            existing = db.q(
                "SELECT table_name FROM information_schema.tables "
                f"WHERE table_schema=DATABASE() AND table_name IN ({','.join(repr(n + suffix) for n in names)})"
            )
            if existing:
                raise RuntimeError(f"Refusing to reuse existing fixture tables: {existing[:3]}")
        creation_attempted = True
        emit(event="fixture", prefix=prefix)
        for db, suffix in [(src, ""), (tgt, "_" + prefix)]:
            db.q(
                ";".join(
                    f"CREATE TABLE {name}{suffix} (id BIGINT PRIMARY KEY, v VARCHAR(64)) ENGINE=InnoDB"
                    for name in names
                )
            )
        start = time.monotonic()
        response = bench.register(prefix, "^" + prefix + "_[0-9]{3}$", "_" + prefix)
        emit(api_s=time.monotonic() - start, created=response["created"])
        if response["created"] != len(names):
            raise RuntimeError("Unexpected admission count")
        while time.monotonic() - start < 900:
            result = state.q(
                f"SELECT COUNT(*),SUM(s.status='CAPTURE_READY'),SUM(t.capture_readiness='CAPTURE_READY'),SUM(t.phase='STREAMING'),SUM(t.phase='PAUSED') FROM pekko_cdc_tasks_v1 t LEFT JOIN pekko_capture_subscriptions s ON t.task_id=s.request_id AND t.capture_id=s.capture_id WHERE t.generation='{prefix}'"
            )
            total, bound, ready, online, paused = [
                int(x) if x != "NULL" else 0 for x in result[0].split("\t")
            ]
            emit(
                elapsed_s=round(time.monotonic() - start, 3),
                total=total,
                bound=bound,
                ready=ready,
                online=online,
                paused=paused,
            )
            if online == len(names):
                warm(prefix, names[:100])
                return
            time.sleep(2)
        raise TimeoutError("Projection or activation incomplete")
    finally:
        # DDL or registration may have committed even when the client saw an
        # error. Preserve fixtures until cancellation and release are proven;
        # prefix matching alone is never sufficient authority to drop tables.
        with ExitStack() as closing:
            for db in (src, tgt, state):
                closing.callback(db.close)
            if creation_attempted:
                emit(
                    event="fixture_retained",
                    prefix=prefix,
                    reason="Cancel this generation and verify release before explicit cleanup",
                )


if __name__ == "__main__":
    main()
