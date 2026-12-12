"""Restart only the PVC-backed acceptance target. Run from the benchmark node."""

import json
import os
import secrets
import subprocess
import time
import urllib.parse

import bench


def kube(*args):
    return subprocess.check_output(
        ["kubectl", "-n", "cdc-runtime-acceptance", *args], text=True, timeout=45
    )


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def eventually(test, seconds=180):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if test():
            return
        time.sleep(0.2)
    raise TimeoutError(test.__name__)


def target_up():
    probe = bench.Sql(bench.TGT)
    try:
        return probe.scalar("SELECT 1") == "1"
    except RuntimeError:
        return False
    finally:
        probe.close()


def main():
    spec = json.loads(kube("get", "deploy/target-mysql", "-o", "json"))["spec"]
    claims = [
        v.get("persistentVolumeClaim", {}).get("claimName")
        for v in spec["template"]["spec"]["volumes"]
    ]
    service = json.loads(kube("get", "svc/target-mysql", "-o", "json"))["spec"]
    require(
        os.environ.get("RESTART_ACCEPTANCE_TARGET") == "yes"
        and spec["replicas"] == 1
        and spec["strategy"]["type"] == "Recreate"
        and "target-mysql-data" in claims
        and bench.TGT["db"] == "cdc_target"
        and bench.TGT["port"] in [p.get("nodePort") for p in service["ports"]],
        "Unexpected target or restart not enabled",
    )
    state = bench.Sql(
        {
            k: os.environ["STATE_" + ("PASS" if k == "password" else k.upper())]
            for k in bench.SRC
        }
    )
    src, tgt = bench.Sql(bench.SRC), bench.Sql(bench.TGT)
    name = "fault_" + secrets.token_hex(6)
    mirror = name + "_mirror"
    where = f"FROM pekko_cdc_tasks_v1 WHERE table_name='{name}' AND generation='{name}' AND desired_state='RUNNING'"
    start = time.monotonic()

    def log(event, **fields):
        print(
            json.dumps(
                dict(
                    event=event,
                    table=name,
                    unix=time.time(),
                    elapsed_s=round(time.monotonic() - start, 3),
                    **fields,
                )
            ),
            flush=True,
        )

    def converged():
        return state.scalar("SELECT phase " + where) == "STREAMING" and src.q(
            f"SELECT * FROM {name} ORDER BY id"
        ) == tgt.q(f"SELECT * FROM {mirror} ORDER BY id")

    src.q(bench.DDL.format(t=name))
    tgt.q(bench.DDL.format(t=mirror))
    src.q(f"INSERT INTO {name} VALUES (1,1,'before',1),(2,1,'delete',1)")
    try:
        bench.register(name, "^" + name + "$")
        eventually(converged)
        tgt.close()
        log("restart_requested")
        kube("rollout", "restart", "deployment/target-mysql")
        eventually(lambda: not target_up(), 60)
        log("target_unreachable")
        values = ",".join(f"({i},2,'during',{i})" for i in range(3, 103))
        src.q(
            f"BEGIN; UPDATE {name} SET payload='changed' WHERE id=1; DELETE FROM {name} WHERE id=2; INSERT INTO {name} VALUES {values}; COMMIT"
        )
        offline = not target_up()
        log("committed", still_unreachable=offline)
        eventually(target_up)
        log("target_reachable")
        tgt = bench.Sql(bench.TGT)
        eventually(converged)
        log("backlog_converged")
        src.q(f"INSERT INTO {name} VALUES (103,3,'after',103)")
        eventually(converged)
        require(
            tgt.scalar(f"SELECT COUNT(*) FROM {mirror}") == "102", "unexpected count"
        )
        log("exact_match", rows=102, phase="STREAMING")
        require(offline, "Target returned before offline commit could be confirmed")
    finally:
        for task in state.q("SELECT task_id " + where):
            bench.api(
                "/api/v1/cdc-tasks/" + urllib.parse.quote(task, safe="") + "/cancel",
                "POST",
            )
        for conn in (src, tgt, state):
            conn.close()


if __name__ == "__main__":
    main()
