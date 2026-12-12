"""Pekko arm of §8.2.0. Pipe stdout to a new JSONL file per run.

Source env.sh and export STATE_DB to the isolated database used by the running
cluster. Use single subscription markers on a shared source. For example,
python3 -Bu pekko820.py snapshot multi burst stress dynamic poison

The optional takeover mode force-deletes one verified owner Pod and requires
ALLOW_OWNER_DELETE=yes. Fixtures and canceled task records remain for audit.
"""

import json
import os
import re
import secrets
import subprocess
import sys
import threading
import time
import urllib.parse
from time import monotonic as now
from time import sleep

import bench as b

E = os.environ
b.API = E["CDC_API"].rstrip("/")


def db(k):
    return b.Sql(
        {
            v: E[k + "_" + a]
            for v, a in [
                ("host", "HOST"),
                ("user", "USER"),
                ("port", "PORT"),
                ("password", "PASS"),
                ("db", "DB"),
            ]
        }
    )


def emit(**kw):
    print(json.dumps(dict(time=time.time(), **kw)), flush=True)


def kube(*args):
    return subprocess.check_output(
        ["kubectl", "-n", E["NS"], *args], text=True, timeout=30
    )


def wait(fn, timeout=180, step=0.25):
    end = now() + timeout
    while now() < end:
        if fn():
            return
        sleep(step)
    raise TimeoutError(fn)


def count(a):
    return int(t.scalar("select count(*) from " + a + "_mirror"))


def status(a):
    return d.scalar(
        f"select phase from pekko_cdc_tasks_v1 where table_name='{a}' and desired_state='RUNNING'"
    )


def pair(a, n=0):
    s.q(b.DDL.format(t=a))
    t.q(b.DDL.format(t=a + "_mirror"))
    if n:
        b.seed(s, a, n)


def reg(A):
    resp = b.register(A[0] + "g", "^(" + "|".join(A) + ")$")
    emit(registration={k: resp.get(k) for k in ("submitted", "created")})

    if resp.get("submitted") != len(A) or resp.get("created") != len(A):
        raise RuntimeError("batch registration incomplete")


def streaming(a):
    phase = status(a)
    if phase in ("PAUSED", "FAILED"):
        raise RuntimeError(f"{a} stopped during startup: {phase}")
    return phase == "STREAMING"


def eq(a):
    return b.checksum(s, a) == b.checksum(t, a + "_mirror")


def write(A, i):
    for a in A:
        s.q(f"insert into {a} values ({i},1,'x',1)")


def measure(a, tx, gap, base):
    r = b.burst_and_measure(s, t, a, a + "_mirror", tx, 135, gap, base, 150)
    visible = int(
        t.scalar(
            f"SELECT COUNT(*) FROM `{a}_mirror` WHERE id >= {base} AND id < {base + tx * 135}"
        )
    )
    r.update(id_base=base, visible_rows=visible)
    if visible != tx * 135 or r["p50_ms"] is None:
        raise RuntimeError(f"incomplete burst: {r}")
    return r


def run(mode, A):
    a = A[0]
    m = a + "_mirror"
    n = dict(snapshot=128000, multi=20000, dynamic=400, poison=200, takeover=2000).get(
        mode, 0
    )
    for x in A:
        pair(x, n)
    if mode == "snapshot":
        r = b.snapshot_measure(s, t, a, m, n, lambda: reg(A), timeout=180)
        r["target_rows"] = count(a)
        emit(snapshot=r)
        assert r["checksum_equal"] and count(a) == n
        return
    start = now()
    reg(A)
    if mode == "multi":
        wait(lambda: all(count(x) == n for x in A), 240, 2)
        elapsed = round(1000 * (now() - start))
        checks = [eq(x) for x in A]
        emit(elapsed_ms=elapsed, checksum=checks)
        assert all(checks)
        return
    wait(lambda: all(streaming(x) for x in A))
    emit(ready_s=now() - start)
    if mode in ("burst", "stress"):
        sleep(15)
        warm = measure(a, 15, 5, 940000)
        emit(warmup=warm)
        assert eq(a)
        sleep(3)
        tx, gap = (37, 5) if mode == "burst" else (148, 0)
        mem = b.MemSampler("pekko-cdc")
        mem.start()
        try:
            r = measure(a, tx, gap, 9500000 if mode == "burst" else 9700000)
        finally:
            emit(memory=mem.stop_it())
        ok = eq(a)
        emit(burst=r, checksum=ok)
        assert ok and count(a) == (15 + tx) * 135
        return
    if mode == "dynamic":
        hot = A[:]
        new = a + "new"
        A.append(new)
        pair(new)
        stop = threading.Event()
        samples = []

        def writer():
            i = 100000
            while not stop.is_set():
                i += 1
                write(hot, i)
                stop.wait(1)

        def observe():
            while not stop.is_set():
                samples.append((now(), [count(x) for x in hot]))
                stop.wait(2)

        threads = [threading.Thread(target=f, daemon=True) for f in (writer, observe)]
        for u in threads:
            u.start()
        try:
            sleep(25)
            b.seed(s, new, 20000)
            start = now()
            reg([new])
            first = sync = None
            while now() - start < 420:
                if first is None and count(new):
                    first = now() - start
                if sync is None and streaming(new) and count(new) == 20000:
                    sync = now() - start
                if first and sync and now() - start >= 70:
                    break
                sleep(1)
            assert all(u.is_alive() for u in threads)
        finally:
            stop.set()
            for u in threads:
                u.join(10)
        data = [(round(z - start, 3), v) for z, v in samples]
        w = [(z, sum(v)) for z, v in data if 0 <= z <= 70]
        stall = 0
        since = None
        for (_, v0), (z, v) in zip(w, w[1:]):
            if v <= v0:
                since = since if since is not None else z
                stall = max(stall, z - since)
            else:
                since = None
        emit(
            healthy_rows_during_add=w[-1][1] - w[0][1],
            add_first_row_s=first,
            add_synced_s=sync,
            stall_s=stall,
            samples=data,
        )
        assert first and sync and w[-1][1] > w[0][1]
        wait(lambda: all(eq(x) for x in A))
        return
    wait(lambda: all(count(x) == n for x in A))
    if mode == "poison":
        hot = A[1:]
        q = (
            "select table_name,phase,execution_id,retry_count,failure_code from pekko_cdc_tasks_v1 where table_name in ("
            + ",".join(repr(x) for x in A)
            + ") order by table_name"
        )
        for i in range(1001, 1006):
            write(A, i)
            sleep(1)
        emit(before=d.q(q))
        start = now()
        s.q("alter table " + a + " drop column payload")
        paused = None
        for i in range(1006, 1096):
            s.q(f"insert into {a} (id,grp,sent_ms) values ({i},1,1)")
            write(hot, i)
            sleep(1)
            phase = status(a)
            if phase == "PAUSED" and paused is None:
                paused = now() - start
            if (i - 1005) % 10 == 0:
                emit(
                    elapsed=now() - start,
                    bad_count=count(a),
                    counts=[count(x) for x in hot],
                    tasks=d.q(q),
                )
        wait(lambda: all(eq(x) for x in hot), 60)
        emit(paused_s=paused, after=d.q(q), counts=[count(x) for x in hot])
        return
    if mode == "takeover":

        def epoch():
            return d.scalar(
                "select owner_epoch from pekko_cdc_capture_owner_v1 where capture_id='primary'"
            )

        pods = json.loads(
            kube("get", "pods", "-l", "app=pekko-cdc-capture", "-o", "json")
        )["items"]
        assert len(pods) == 2 and all(
            any(
                c["type"] == "Ready" and c["status"] == "True"
                for c in p["status"]["conditions"]
            )
            for p in pods
        )
        write(A, 900001)
        wait(lambda: count(a) == 2001)
        old = epoch()
        owners = [
            p["metadata"]["name"]
            for p in pods
            if re.search(
                r"CDC capture lease acquired capture=primary epoch=" + old + r"\b",
                kube("logs", p["metadata"]["name"], "--tail=100000"),
            )
        ]
        if len(owners) != 1 or epoch() != old or E.get("ALLOW_OWNER_DELETE") != "yes":
            raise RuntimeError("owner or permission not verified")
        emit(owner=owners[0], epoch=old)
        start = now()
        kube("delete", "pod", owners[0], "--grace-period=0", "--force", "--wait=false")
        sleep(0.4)
        write(A, 910001)
        commit = now()
        wait(
            lambda: t.scalar(f"SELECT COUNT(*) FROM {m} WHERE id=910001") == "1",
            180,
            0.2,
        )
        end = now()
        emit(
            delete_ms=round((end - start) * 1000),
            commit_ms=round((end - commit) * 1000),
            epoch=epoch(),
            target_rows=count(a),
            checksum=eq(a),
        )
        assert epoch() != old and count(a) == 2002 and eq(a)
        return


if __name__ == "__main__":
    if not __debug__ or len(sys.argv) == 1:
        raise SystemExit(__doc__)
    if "takeover" in sys.argv and E.get("ALLOW_OWNER_DELETE") != "yes":
        raise SystemExit("takeover requires ALLOW_OWNER_DELETE=yes")
    s, t, d = map(db, ["SRC", "TGT", "STATE"])
    for mode in sys.argv[1:]:
        assert mode in (
            "snapshot",
            "multi",
            "burst",
            "stress",
            "dynamic",
            "poison",
            "takeover",
        )
        assert (
            d.scalar(
                "select count(*) from pekko_cdc_tasks_v1 where desired_state='RUNNING'"
            )
            == "0"
        ), "other tasks active"
        prefix = "bench_r" + secrets.token_hex(6)
        A = [
            prefix + "_" + str(i)
            for i in range(dict(multi=4, dynamic=5, poison=6).get(mode, 1))
        ]
        emit(mode=mode, prefix=prefix)
        try:
            run(mode, A)
        finally:
            for a in A:
                for id in d.q(
                    f"select task_id from pekko_cdc_tasks_v1 where table_name='{a}' and generation in ('{A[0]}g','{A[0]}newg') and desired_state='RUNNING'"
                ):
                    b.api(
                        "/api/v1/cdc-tasks/"
                        + urllib.parse.quote(id, safe="")
                        + "/cancel",
                        "POST",
                    )
            wait(lambda: all(status(x) is None for x in A), 90)
        emit(done=mode)
