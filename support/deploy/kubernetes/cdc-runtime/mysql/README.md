# Two MySQL instances, two domains

This directory exists because one instance serving both domains is not a neutral default - it silently caps throughput
and makes variance measurements an artifact of the other domain's workload.

| Instance | NodePort | Holds | Buffer pool | Limit |
| :--- | ---: | :--- | ---: | :--- |
| `state-mysql` | `32373` | `L` capture log, `J` actor journal, `D` source anchors, control catalog | `512M` | `2 CPU / 2 GiB` |
| `target-mysql` | `32374` | `T` business mirrors + that target's group ledger | `512M` | `2 CPU / 3 GiB` |

Both are `mysql:8` on node `xjw`, each with its own `local-path` PVC, its own `Recreate` strategy and its own restart
domain. The tuning ConfigMap is shared so the two can never drift into different durability settings.

## What was wrong before

One instance, `emptyDir` storage, stock 128 MB buffer pool, holding ~1.1 GB of live data:

```text
TARGET (T)          10,318 tables    958.0 MB
STATE  (L/J/D)          30 tables    175.5 MB
innodb_buffer_pool_size               128 MB
```

Two consequences, both measured rather than assumed:

1. **Cache pressure was published as ledger cost.** The group ledger's primary key is a random SHA-256 digest, so
   once the table stops fitting in what the instance can keep readable, every insert costs a random B+tree page
   touch. The same 277 rows measured `12 ms` with sequential keys and `205 ms` with random digests (`17x`). The
   headline `1.1 ms/row` was this, and four isolated probes were needed to separate the two.
2. **A pod recreation wiped the run.** `emptyDir` means the state domain and the target domain disappear together on
   any pod restart - indistinguishable from a test that "produced no numbers". Observed three times as a cumulative
   counter going backwards mid-run.

## Why the group ledger stays with `T`

It is committed in the same local transaction as the business DML. Moving it to the state instance would turn that
local transaction into a two-phase problem and destroy the property `T` exists for. What is separated is the *whole
target domain*, not the ledger alone.

## Why the state endpoint is not checked against the implicit target

`CdcTargetConfig.forTarget` derives the target endpoint from the control state endpoint, so the implicit path is
coupled by construction. A hard failure there would break every existing deployment without a way to comply, so that
path emits a startup WARN naming the consequence instead. Explicitly configured `targets[]` **are** checked: a MySQL
target that resolves to the state instance's `host:port` fails startup with
`STATE_AND_TARGET_SHARE_AN_INSTANCE`.

## Applying

```bash
kubectl apply -f support/deploy/kubernetes/cdc-runtime/mysql/tuning-configmap.yaml
kubectl apply -f support/deploy/kubernetes/cdc-runtime/mysql/state-mysql.yaml
kubectl apply -f support/deploy/kubernetes/cdc-runtime/mysql/target-mysql.yaml
```

After both instances are ready, run `provision.sh` on the benchmark host before starting CDC. It creates the MySQL
group ledger on the target only. When copying the script out of the checkout, also copy the
[ledger DDL](../../../../../common/src/main/resources/db/mysql/pekko-sync-cdc-group-ledger-schema.sql) and pass its
path as the first script argument. Do not recreate or clear an existing ledger to recover a running task.

Recreating `state-mysql` from `emptyDir` to a PVC **discards whatever the old pod held**. Dump first:

```bash
mysqldump -h 192.168.31.115 -P 32373 -u... -p... \
  --single-transaction --routines --triggers --events --set-gtid-purged=OFF \
  --databases cdc_runtime_b9f6daf | gzip > ~/cdc-backup/cdc_runtime_b9f6daf-$(date +%Y%m%d-%H%M).sql.gz
```
