"""Requires batch-marker/source-mysql.sh seed --tables 10000 and an empty state DB. Keep the full timeline on stdout."""

import concurrent.futures
import json
import os
import secrets
import time
import urllib.request

import bench


def emit(**fields):
    print(json.dumps(dict(unix=time.time(), **fields)), flush=True)


def prepare(prefix):
    src = bench.Sql(bench.SRC)
    try:
        names = src.q(
            "SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name REGEXP '^t_[0-9]{5}$' ORDER BY table_name"
        )
        if names != [f"t_{i:05d}" for i in range(10000)] or bench.SRC["db"] != "cdc_bm":
            raise RuntimeError("Unexpected source catalog")
    finally:
        src.close()
    db = bench.Sql(bench.TGT)
    try:
        for i in range(0, 10000, 100):
            db.q(
                ";".join(
                    f"CREATE TABLE t_{j:05d}_{prefix} "
                    "(id BIGINT PRIMARY KEY, v VARCHAR(64)) ENGINE=InnoDB"
                    for j in range(i, i + 100)
                )
            )
    finally:
        db.close()


def register(prefix, start):
    data = dict(
        captureId="primary",
        generation=prefix,
        tablePattern="^t_[0-9]{5}$",
        targetSuffix="_" + prefix,
    )
    req = urllib.request.Request(
        bench.API + "/api/v1/cdc-tasks/batch",
        data=json.dumps(data).encode(),
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=900) as response:
        reply = json.load(response)
    emit(
        api_elapsed_s=round(time.monotonic() - start, 3),
        accepted=reply.get("submitted"),
        created=reply.get("created"),
    )


def warm(prefix, tables):
    src, tgt = bench.Sql(bench.SRC), bench.Sql(bench.TGT)
    pending = {}
    for table in tables:
        pending[table] = time.monotonic()
        src.q(f"INSERT INTO {table} VALUES (1,'{prefix}')")
    deadline = time.monotonic() + 120
    while pending and time.monotonic() < deadline:
        rows = tgt.q(
            " UNION ALL ".join(
                f"SELECT '{t}' FROM {t}_{prefix} WHERE id=1 AND v='{prefix}'"
                for t in pending
            )
        )
        observed = time.monotonic()
        for table in rows:
            emit(table=table, observed_ms=round(1000 * (observed - pending.pop(table))))
        if pending:
            time.sleep(0.2)
    emit(sample=len(tables), missing=list(pending))
    if pending:
        raise RuntimeError("Missing warm writes")
    src.close()
    tgt.close()


def main():
    db = bench.Sql(
        {
            k: os.environ["STATE_" + ("PASS" if k == "password" else k.upper())]
            for k in bench.SRC
        }
    )
    if db.scalar("SELECT COUNT(*) FROM pekko_cdc_tasks_v1") != "0":
        raise RuntimeError("Requires empty task catalog")
    prefix = "cold" + secrets.token_hex(4)
    emit(prefix=prefix, event="prepare")
    prepare(prefix)
    with concurrent.futures.ThreadPoolExecutor(1) as pool:
        start = time.monotonic()
        emit(event="submit")
        request = pool.submit(register, prefix, start)
        where = f"FROM pekko_cdc_tasks_v1 WHERE generation='{prefix}'"
        last_change, best = start, -1
        while True:
            phases = {
                p: int(n)
                for p, n in (
                    r.split("\t")
                    for r in db.q("SELECT phase,count(*) " + where + " GROUP BY phase")
                )
            }
            ready = db.q(
                "SELECT status,count(*) FROM pekko_capture_subscriptions GROUP BY status"
            )
            now = time.monotonic()
            emit(elapsed_s=round(now - start, 3), phases=phases, capture=ready)
            online = phases.get("STREAMING", 0)
            if online > best:
                best, last_change = online, now
            if request.done() and request.exception() and not phases:
                request.result()
            if online == 10000 or now - last_change > 300 or now - start > 3600:
                break
            time.sleep(5)
        if request.exception():
            emit(api_error=type(request.exception()).__name__)
    tables = db.q(
        "SELECT table_name "
        + where
        + " AND phase='STREAMING' ORDER BY table_name LIMIT 100"
    )
    source = bench.Sql(bench.SRC)
    marker_rows = source.q(
        "SELECT action,COUNT(*),SUM(CASE WHEN action='SUBSCRIBE_BATCH' THEN JSON_LENGTH(generation) ELSE 1 END) FROM pekko_capture_control WHERE action IN ('SUBSCRIBE','SUBSCRIBE_BATCH') GROUP BY action"
    )
    emit(
        markers=marker_rows,
        active=db.q(
            "SELECT status,count(*) FROM pekko_capture_subscriptions GROUP BY status"
        ),
    )
    source.close()
    warm(prefix, tables)
    db.close()
    if online != 10000:
        raise SystemExit("Incomplete startup")


if __name__ == "__main__":
    main()
