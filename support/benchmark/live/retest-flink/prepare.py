"""Materialize a fresh Flink-only benchmark bundle. Run from outside the source tree.

Transforms repository test fixtures to preserve the original measurement loops.
Each run gets new table, job, SQL file and result names. No SSH or cluster access here.
"""

from pathlib import Path
import secrets
import subprocess

here = Path(__file__).resolve().parent
base = here.parent
p = "f" + secrets.token_hex(4)
out = Path(p)
out.mkdir()
root = "/tmp/flink-bench/" + p
print(p, flush=True)


def save(name, s):
    s = (
        s.replace("/tmp/flink-bench", root)
        .replace(root + "/env.sh", "/tmp/flink-bench/env.sh")
        .replace("@@", p)
    )
    s = (
        "\n".join(
            line
            for line in s.splitlines()
            if line.strip() != "if drop:"
            and "DROP TABLE IF EXISTS" not in line
            and "DELETE FROM pekko_bootstrap_targets" not in line
        )
        + "\n"
    )
    if "DROP TABLE" in s or "DELETE FROM pekko_bootstrap_targets" in s:
        raise ValueError(f"unexpected destructive SQL in {name}")
    if name == "multi1.sh" and ("ARM A:" in s or "ARM_B n=" not in s):
        raise ValueError("expected Flink-only multi-table script")
    if name in ("dyn.py", "snap.sh") and p + "-" not in s:
        raise ValueError(f"missing job filter in {name}")
    f = out / name
    f.write_text(s)
    f.chmod(0o700)
    if name.endswith(".py"):
        compile(s, name, "exec")
    else:
        subprocess.run(["bash", "-n", str(f)], check=True)


def get(f):
    return (base / f).read_text()


save(
    "bench.py",
    get("bench.py").replace(
        '"txns": txns,', '"txns": txns, "visible_rows": cnt, "id_base": id_base,'
    ),
)
save("reset_pair.sh", get("reset_pair.sh"))
save(
    "flink_job.sh",
    get("flink_job.sh")
    .replace("flink-cdc-bench-", p + "-")
    .replace("/tmp/job.sql", "/tmp/" + p + ".sql")
    .replace("cat > /tmp/", "umask 077; cat > /tmp/"),
)
save(
    "snap.sh",
    get("p10g_flink_parallelism.sh")
    .replace("bench_p", p + "_p")
    .replace('if j["state"]', 'if j["name"].startswith("@@-") and j["state"]')
    .replace("--timeout 900", "--timeout 180"),
)
for k, file in [
    ("multi", "3_multitable_matched"),
    ("poison", "1_flink_poison"),
    ("take", "2_flink_takeover"),
]:
    for r in range(1, 2 if k == "multi" else 4):
        s = get("p9/p9_" + file + ".sh")
        tag = p + "-" + k + str(r)
        tb = tag.replace("-", "_")
        if k == "multi":
            s = (
                s[
                    : s.index("\ncancel_flink", s.index('echo "ARM_B'))
                    + len("\ncancel_flink")
                ]
                .replace("'p9' in", "'p9-' in")
                .replace("p9f_$TAG", tb)
            )
        s = (
            s.replace("p9-", tag + "-")
            .replace("p9_", tb + "_")
            .replace("cat > /tmp/", "umask 077; cat > /tmp/")
            .replace(
                "kill_ms=$(now_ms)",
                'python3 guard.py check "$jobid" || exit 1\nkill_ms=$(now_ms)',
            )
            .replace("--force >/dev/null 2>&1", "--force >/dev/null 2>&1 || exit 1")
        )
        s = s.replace("CONCAT('" + tag + "-',n)", "CONCAT('p9-',n)")
        save(k + str(r) + ".sh", s)
s = (
    get("p9_4_dynamic_add.py")
    .replace("dyn_", p + "_dyn_")
    .replace("dyn-add", p + "-dyn-add")
    .replace(
        'if j.get("state") not in',
        'if j.get("name")=="@@-dyn-add" and j.get("state") not in',
    )
    .replace("stale = cancel_tables(HOT + [NEW])", "stale = 0")
    .replace("cat > /tmp/", "umask 077; cat > /tmp/")
    .replace(
        '        print(f"  flink hot synced',
        '        assert healthy_sum() == 2000\n        print(f"  flink hot synced',
    )
)
save("dyn.py", s.replace("    make_pair(NEW, 0)", ""))
for f in ["guard.py", "go.sh"]:
    save(f, (here / (f + ".in")).read_text())

save("verify.py", (here / "verify.py").read_text())
