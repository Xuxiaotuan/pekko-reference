#!/usr/bin/env python3
"""
Pekko CDC 500-Table Pareto Skewed OLTP Benchmark & Row-Level Checksum Verifier.

Zero third-party Python dependencies required (uses Python 3 stdlib + `mysql` CLI + optional `kubectl`).

Subcommands:
  provision   Create N source tables + empty target mirror tables and seed baseline rows
  onboard     Batch-onboard all N tables in one REST call and measure convergence to STREAMING
  workload    Drive 80/20 Pareto skewed OLTP mutations (hot tables vs passivating cold tables)
              while sampling Worker /api/v1/cdc-metrics and Kubernetes Pod RSS into Markdown
  verify      Compare row counts and deterministic CRC32 XOR digests across all N tables
"""
import argparse
import json
import os
import random
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path


def run_mysql(host: str, port: int, user: str, password: str, database: str, sql: str) -> str:
    env = os.environ.copy()
    env["MYSQL_PWD"] = password
    cmd = [
        "mysql",
        "-h",
        host,
        "-P",
        str(port),
        "-u",
        user,
        "-D",
        database,
        "--batch",
        "--raw",
        "--skip-column-names",
        "-e",
        sql,
    ]
    res = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if res.returncode != 0:
        raise RuntimeError(f"MySQL command failed ({host}:{port}/{database}): {res.stderr.strip()}")
    return res.stdout.strip()


def http_json(method: str, url: str, payload: dict | None = None) -> dict:
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    headers = {"Content-Type": "application/json"} if data is not None else {}
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def table_name(idx: int) -> str:
    return f"bench_tbl_{idx:04d}"


def cmd_provision(args: argparse.Namespace) -> None:
    print(f"[1/2] Provisioning {args.tables} source tables (seed_rows={args.seed_rows}) in {args.src_db}...")
    src_stmts = ["SET SESSION sql_log_bin = 1;"]
    tgt_stmts = []

    for i in range(1, args.tables + 1):
        src_t = table_name(i)
        tgt_t = f"{src_t}{args.target_suffix}"
        src_stmts.append(f"DROP TABLE IF EXISTS `{src_t}`;")
        src_stmts.append(
            f"""CREATE TABLE `{src_t}` (
              id BIGINT PRIMARY KEY,
              customer VARCHAR(64) NOT NULL,
              amount DECIMAL(12,2) NOT NULL,
              updated_seq BIGINT NOT NULL
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;"""
        )
        if args.seed_rows > 0:
            vals = ", ".join(
                f"({r}, 'cust_{i}_{r}', {(r * 1.25):.2f}, 1)" for r in range(1, args.seed_rows + 1)
            )
            src_stmts.append(f"INSERT INTO `{src_t}` VALUES {vals};")

        tgt_stmts.append(f"DROP TABLE IF EXISTS `{tgt_t}`;")
        tgt_stmts.append(
            f"""CREATE TABLE `{tgt_t}` (
              id BIGINT PRIMARY KEY,
              customer VARCHAR(64) NOT NULL,
              amount DECIMAL(12,2) NOT NULL,
              updated_seq BIGINT NOT NULL
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;"""
        )

        if i % 50 == 0 or i == args.tables:
            run_mysql(args.src_host, args.src_port, args.src_user, args.src_pass, args.src_db, "\n".join(src_stmts))
            run_mysql(args.tgt_host, args.tgt_port, args.tgt_user, args.tgt_pass, args.tgt_db, "\n".join(tgt_stmts))
            src_stmts = ["SET SESSION sql_log_bin = 1;"]
            tgt_stmts = []
            print(f"  Provisioned {i}/{args.tables} table pairs...")

    print("[2/2] Provisioning complete.")


def fetch_all_tasks(api_url: str) -> list[dict]:
    items: list[dict] = []
    after = None
    while True:
        q = f"{api_url}/api/v1/cdc-tasks?pageSize=100" + (f"&after={after}" if after else "")
        page = http_json("GET", q)
        items.extend(page.get("items", []))
        after = page.get("nextAfter")
        if not after:
            break
    return items


def cmd_onboard(args: argparse.Namespace) -> None:
    t0 = time.time()
    payload = {
        "captureId": args.capture_id,
        "generation": args.generation,
        "tablePattern": "^bench_tbl_[0-9]{4}$",
        "targetSuffix": args.target_suffix,
    }
    res = http_json("POST", f"{args.api_url}/api/v1/cdc-tasks/batch", payload)
    print(
        f"Batch onboarding accepted in {(time.time() - t0)*1000:.1f} ms: "
        f"submitted={res['submitted']}, created={res['created']}"
    )

    if args.wait_streaming:
        print(f"Waiting for {res['submitted']} tables to converge to STREAMING...")
        deadline = time.time() + args.timeout_sec
        while time.time() < deadline:
            tasks = [
                t for t in fetch_all_tasks(args.api_url) if t["table"].startswith("bench_tbl_")
            ]
            streaming = sum(1 for t in tasks if t["phase"] == "STREAMING")
            paused = sum(1 for t in tasks if t["phase"] == "PAUSED")
            print(f"  Progress: STREAMING={streaming}/{res['submitted']}, PAUSED={paused}")
            if streaming >= res["submitted"]:
                print(f"All {streaming} tables reached STREAMING in {time.time() - t0:.1f}s!")
                return
            if paused > 0:
                raise RuntimeError(f"{paused} table(s) entered PAUSED during onboarding")
            time.sleep(3)
        raise TimeoutError("Timed out waiting for all tables to reach STREAMING")


def sample_k8s_rss(namespace: str) -> str:
    try:
        res = subprocess.run(
            ["kubectl", "-n", namespace, "top", "pod", "--no-headers"],
            capture_output=True,
            text=True,
            timeout=5,
        )
        if res.returncode == 0 and res.stdout.strip():
            return "; ".join(line.strip() for line in res.stdout.strip().splitlines() if "pekko-cdc" in line)
    except Exception:
        pass
    return "n/a"


def cmd_workload(args: argparse.Namespace) -> None:
    hot_count = max(1, int(args.tables * args.hot_ratio))
    hot_tables = list(range(1, hot_count + 1))
    cold_tables = list(range(hot_count + 1, args.tables + 1))
    next_id = args.seed_rows + 1000
    seq = 2

    print(
        f"Running Pareto OLTP workload for {args.duration_sec}s "
        f"(hot_tables=1..{hot_count}, cold_tables={hot_count+1}..{args.tables}, batch_tx={args.batch_size})..."
    )
    samples: list[dict] = []
    start = time.time()
    last_report = 0.0

    while time.time() - start < args.duration_sec:
        stmts = ["START TRANSACTION;"]
        for _ in range(args.batch_size):
            # 95% of traffic hits hot tables; 5% wakes random cold tables
            if not cold_tables or random.random() < 0.95:
                tbl_idx = random.choice(hot_tables)
            else:
                tbl_idx = random.choice(cold_tables)
            tbl = table_name(tbl_idx)
            op_roll = random.random()
            if op_roll < 0.50:
                next_id += 1
                stmts.append(
                    f"INSERT INTO `{tbl}` VALUES ({next_id}, 'live_{next_id}', {(next_id % 500) + 0.50:.2f}, {seq});"
                )
            elif op_roll < 0.85 and args.seed_rows > 2:
                rid = random.randint(1, args.seed_rows)
                stmts.append(
                    f"UPDATE `{tbl}` SET amount = amount + 1.00, updated_seq = {seq} WHERE id = {rid};"
                )
            elif args.seed_rows > 5:
                rid = random.randint(1, args.seed_rows)
                stmts.append(f"DELETE FROM `{tbl}` WHERE id = {rid};")
                stmts.append(
                    f"INSERT INTO `{tbl}` VALUES ({rid}, 'reborn_{seq}', {(seq % 300) + 0.99:.2f}, {seq});"
                )
            seq += 1
        stmts.append("COMMIT;")
        run_mysql(args.src_host, args.src_port, args.src_user, args.src_pass, args.src_db, "\n".join(stmts))

        elapsed = time.time() - start
        if elapsed - last_report >= 5.0:
            last_report = elapsed
            mt = http_json("GET", f"{args.api_url}/api/v1/cdc-metrics")
            rss = sample_k8s_rss(args.k8s_namespace) if args.k8s_namespace else "n/a"
            sample = {
                "elapsedSec": round(elapsed, 1),
                "rowsAppliedTotal": mt.get("rowsAppliedTotal", 0),
                "workerActiveEntities": mt.get("workerActiveEntities", 0),
                "directPushHitRatio": mt.get("directPushHitRatio", 0),
                "partitionsDroppedTotal": mt.get("partitionsDroppedTotal", 0),
                "journalWritesCoalesced": mt.get("journalWritesCoalesced", 0),
                "k8sPodTop": rss,
            }
            samples.append(sample)
            print(f"  [t={sample['elapsedSec']}s] applied={sample['rowsAppliedTotal']} hotActors={sample['workerActiveEntities']} pushRatio={sample['directPushHitRatio']} droppedParts={sample['partitionsDroppedTotal']}")

    if args.report_out:
        out_path = Path(args.report_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        lines = [
            "# Pekko CDC Pareto Multi-Table Benchmark Report",
            "",
            f"- **Tables**: `{args.tables}` (`{hot_count}` hot tables receiving 95% writes, `{len(cold_tables)}` cold tables)",
            f"- **Duration**: `{args.duration_sec}s`",
            "",
            "| Elapsed (s) | Applied Groups | Active JVM TableActors | Direct Push Ratio | Dropped L Partitions | Coalesced J Writes | K8s Pod CPU/RSS |",
            "| ---: | ---: | ---: | ---: | ---: | ---: | :--- |",
        ]
        for s in samples:
            lines.append(
                f"| {s['elapsedSec']} | {s['rowsAppliedTotal']} | {s['workerActiveEntities']} | "
                f"{s['directPushHitRatio']} | {s['partitionsDroppedTotal']} | {s['journalWritesCoalesced']} | `{s['k8sPodTop']}` |"
            )
        out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        print(f"Benchmark report written to {out_path}")


def table_digest(host: str, port: int, user: str, password: str, db: str, tbl: str) -> tuple[int, int]:
    sql = (
        f"SELECT COUNT(*), COALESCE(BIT_XOR(CRC32(CONCAT_WS('#', id, customer, amount, updated_seq))), 0) "
        f"FROM `{tbl}`;"
    )
    out = run_mysql(host, port, user, password, db, sql)
    parts = out.split("\t")
    return int(parts[0]), int(parts[1])


def cmd_verify(args: argparse.Namespace) -> None:
    print(f"Verifying row-level count & CRC32 XOR checksum across {args.tables} table pairs...")
    mismatches = []
    total_rows = 0
    for i in range(1, args.tables + 1):
        src_t = table_name(i)
        tgt_t = f"{src_t}{args.target_suffix}"
        src_cnt, src_xor = table_digest(args.src_host, args.src_port, args.src_user, args.src_pass, args.src_db, src_t)
        tgt_cnt, tgt_xor = table_digest(args.tgt_host, args.tgt_port, args.tgt_user, args.tgt_pass, args.tgt_db, tgt_t)
        total_rows += src_cnt
        if (src_cnt, src_xor) != (tgt_cnt, tgt_xor):
            mismatches.append((src_t, (src_cnt, src_xor), (tgt_cnt, tgt_xor)))
        if i % 100 == 0 or i == args.tables:
            print(f"  Verified {i}/{args.tables} tables (cumulative rows={total_rows})...")

    if mismatches:
        for tbl, s, t in mismatches[:10]:
            print(f"  MISMATCH {tbl}: source={s} != target={t}", file=sys.stderr)
        raise SystemExit(f"FAILED: {len(mismatches)}/{args.tables} tables diverged!")

    print(f"PASS: 100% row-level consistency across all {args.tables} tables ({total_rows} rows)!")


def main() -> None:
    p = argparse.ArgumentParser(description="Pekko CDC 500-Table Pareto Benchmark & Verifier")
    p.add_argument("--api-url", default=os.environ.get("CDC_API_URL", "http://127.0.0.1:8080"))
    p.add_argument("--capture-id", default="primary")
    p.add_argument("--tables", type=int, default=500)
    p.add_argument("--target-suffix", default="_mirror")
    p.add_argument("--src-host", default=os.environ.get("CDC_SOURCE_HOST", "127.0.0.1"))
    p.add_argument("--src-port", type=int, default=int(os.environ.get("CDC_SOURCE_PORT", "13306")))
    p.add_argument("--src-db", default=os.environ.get("CDC_SOURCE_DATABASE", "shop"))
    p.add_argument("--src-user", default=os.environ.get("CDC_SOURCE_USER", "root"))
    p.add_argument("--src-pass", default=os.environ.get("CDC_SOURCE_PASSWORD", ""))
    p.add_argument("--tgt-host", default=os.environ.get("CDC_TARGET_HOST", "127.0.0.1"))
    p.add_argument("--tgt-port", type=int, default=int(os.environ.get("CDC_TARGET_PORT", "13307")))
    p.add_argument("--tgt-db", default=os.environ.get("CDC_TARGET_DATABASE", "cdc_state"))
    p.add_argument("--tgt-user", default=os.environ.get("CDC_TARGET_USER", "root"))
    p.add_argument("--tgt-pass", default=os.environ.get("CDC_TARGET_PASSWORD", ""))

    sub = p.add_subparsers(dest="cmd", required=True)

    sp_prov = sub.add_parser("provision")
    sp_prov.add_argument("--seed-rows", type=int, default=200)

    sp_onb = sub.add_parser("onboard")
    sp_onb.add_argument("--generation", default="gen-1")
    sp_onb.add_argument("--wait-streaming", action="store_true", default=True)
    sp_onb.add_argument("--timeout-sec", type=int, default=600)

    sp_wk = sub.add_parser("workload")
    sp_wk.add_argument("--duration-sec", type=int, default=120)
    sp_wk.add_argument("--seed-rows", type=int, default=200)
    sp_wk.add_argument("--hot-ratio", type=float, default=0.04)
    sp_wk.add_argument("--batch-size", type=int, default=25)
    sp_wk.add_argument("--k8s-namespace", default=os.environ.get("TARGET_NAMESPACE", "bigdata-lab"))
    sp_wk.add_argument("--report-out", default="")

    sub.add_parser("verify")

    args = p.parse_args()
    if args.cmd == "provision":
        cmd_provision(args)
    elif args.cmd == "onboard":
        cmd_onboard(args)
    elif args.cmd == "workload":
        cmd_workload(args)
    elif args.cmd == "verify":
        cmd_verify(args)


if __name__ == "__main__":
    main()
