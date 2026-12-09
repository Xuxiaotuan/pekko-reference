# Deployment & Operations Guide

In production, Pekko CDC runs as two decoupled container deployments sharing a single Pekko Cluster (mirroring Flink's `JobManager / TaskManager` and Spark's `Master / Executor` separation):
- **`pekko-cdc-capture`** (`capture/` module, main class `cn.xuyinyin.magic.cdc.capture.CaptureMain` — **Master & Source Manager**): joins with cluster role `capture`, serves the global REST Control Plane, Cluster-Aggregated Runtime Web UI (`/ui`), and `/metrics` on port `8080`, and hosts a **local** domain actor per capture via `LocalCaptureDomains` (deploy `2` replicas: both watch the lease and the previous owner's session lock, so no gossip is in the path — measured `514 ms` delete -> new owner holds the lease, `2.5 s` -> successor's domain started, `5.3 s` until a post-failure row lands in the target; see [Part 05 §3.1b](../articles/05-pekko-vs-flink-cdc.md)).
- **`pekko-cdc-worker`** (`worker/` module, main class `cn.xuyinyin.magic.cdc.worker.WorkerMain` — **Headless Elastic TaskManager**): joins with cluster role `worker`, shards `TableActor` state machines by `taskId`, executes distributed lockless snapshot chunks via `SnapshotChunkWorker`, reports live node telemetry every 2s to the Master UI, and exposes `:9090/metrics` (deploy `>= 2` replicas with HPA).

---

## 1. Building Artifacts & Container Images

```bash
# Stage standalone distributions for both roles
./support/scripts/package.sh

# Publish local Docker images (pekko-cdc-capture:0.1 and pekko-cdc-worker:0.1)
sbt dockerBuild
```

Both images use `eclipse-temurin:17-jre` (`amd64` / `arm64`):
- `pekko-cdc-capture` (Master) bundles `common + capture + pekko-http + io.debezium` and exposes ports `8080` (Global Runtime Web UI `/ui`, REST API `/api/v1/*`, & `/metrics`), `2551` (Artery TCP), and `8558` (Pekko Management `/ready` & `/alive`).
- `pekko-cdc-worker` (Headless TaskManager) bundles only `common + worker + postgresql` (**zero Debezium/Kafka Connect JARs and zero `pekko-http` JARs**) and exposes ports `2551` (Artery TCP), `8558` (Pekko Management `/ready` & `/alive`), and `9090` (`/metrics` Prometheus exporter).

---

## 2. Local Development & Docker Compose

### 2.1 Running Dual Roles via SBT
After provisioning your source and state MySQL schemas (see [Configuration Reference](configuration.md)), start each role in its own terminal:

```bash
# Terminal 1: Start Capture role
./support/scripts/run.sh capture -Dconfig.file=/path/to/capture.conf

# Terminal 2: Start Worker role
./support/scripts/run.sh worker -Dconfig.file=/path/to/worker.conf
```

### 2.2 Local Docker Compose Topology (Zero-Config Quickstart)
[`support/deploy/local/quickstart.sh`](../../support/deploy/local/quickstart.sh) automates the full local workflow on top of [`support/deploy/local/docker-compose.yml`](../../support/deploy/local/docker-compose.yml): it builds `pekko-cdc-capture:0.1` and `pekko-cdc-worker:0.1`, boots `source-mysql` (`GTID + ROW/FULL`, seeded `orders` table) and `state-mysql` (pre-initialized `J` and `T` schemas), extracts live `@@server_uuid` lineages automatically, launches `1` Capture + `2` Worker containers, waits for `ADMISSION_READY`, submits an `orders -> orders_mirror` task, and verifies live `INSERT / UPDATE / DELETE` replication:

```bash
# Run the complete end-to-end local verification
./support/deploy/local/quickstart.sh

# Tear down containers and volumes when finished
CLEANUP=1 ./support/deploy/local/quickstart.sh
# or manually:
docker compose -f support/deploy/local/docker-compose.yml down -v
```

---

## 3. Kubernetes Production Deployment (Kustomize)

Kubernetes manifests live under [`support/deploy/kubernetes/cdc-runtime/`](../../support/deploy/kubernetes/cdc-runtime):
- `capture-deployment.yaml`, `capture-service.yaml`: 2-replica Master & Capture `RollingUpdate` (`maxUnavailable: 0`) exposing `pekko-cdc-capture:8080` (`/ui`, `/api/v1/*`, `/metrics`), guarded by local domain election (`LocalCaptureDomains`) + session-scoped MySQL `GET_LOCK` and Pekko Management `/ready` + `/alive` HTTP probes (`8558`).
- `worker-deployment.yaml`, `worker-service.yaml`, `worker-hpa.yaml`: zero-downtime `RollingUpdate` (`maxUnavailable: 0, maxSurge: 1`) headless Worker TaskManager cluster (`:9090/metrics`) with `:8558/ready` cluster-membership readiness probes, headless DNS discovery service for Pekko Cluster Bootstrap, and CPU-driven `2..8` replica HorizontalPodAutoscaler.

### 3.1 Provision Secret & Apply Kustomization

```bash
kubectl create namespace bigdata-lab

kubectl -n bigdata-lab create secret generic pekko-cdc-runtime-config \
  --from-literal=CDC_SOURCE_HOST='10.0.0.10' \
  --from-literal=CDC_SOURCE_PORT='3306' \
  --from-literal=CDC_SOURCE_DATABASE='shop' \
  --from-literal=CDC_SOURCE_USER='cdc_source' \
  --from-literal=CDC_SOURCE_PASSWORD='<replace>' \
  --from-literal=CDC_SOURCE_LINEAGE='<source-server-uuid>' \
  --from-literal=CDC_STATE_HOST='10.0.0.20' \
  --from-literal=CDC_STATE_PORT='3306' \
  --from-literal=CDC_STATE_DATABASE='cdc_state' \
  --from-literal=CDC_STATE_USER='cdc_control' \
  --from-literal=CDC_STATE_PASSWORD='<replace>' \
  --from-literal=CDC_STATE_SDK_USER='cdc_sdk_primary' \
  --from-literal=CDC_STATE_SDK_PASSWORD='<replace>' \
  --from-literal=CDC_STATE_LINEAGE='<state-server-uuid>'

kubectl apply -k support/deploy/kubernetes/cdc-runtime
```

---

## 4. Day-2 Operations & Troubleshooting

### 4.1 Verify Capture Admission Readiness
Even when the upstream MySQL database receives zero user writes at boot, `CdcCaptureRuntime` emits bounded `WAKE` markers to advance the first post-startup `ACK` and reach `ADMISSION_READY` within seconds:

```bash
curl -s http://127.0.0.1:8080/api/v1/cdc-captures | jq .
```

### 4.2 Live Runtime Web UI (`/ui`) & CLI (`cdc-ctl.sh`)

Open **`http://<capture-master-host>:8080/ui`** (or `http://127.0.0.1:8080/` via `kubectl -n bigdata-lab port-forward svc/pekko-cdc-capture 8080:8080`) in any browser to access the built-in Master Runtime Web UI (cluster-aggregated `D -> L -> J -> T` KPIs, Capture Master & Worker TaskManager node table, throughput sparkline, active vs passivated `TableActor` shards, upstream table discovery, batch onboarding, and one-click `Pause / Resume / Resync / Cancel` controls).

For terminal scripting, use [`support/scripts/cdc-ctl.sh`](../../support/scripts/cdc-ctl.sh) (set `CDC_API_URL=http://<capture-master-host>:8080` for remote clusters) or `curl` directly:

```bash
# Inspect cluster-wide Capture Master & Worker TaskManager node heartbeats and shared-log ledgers
./support/scripts/cdc-ctl.sh cluster

# Discover upstream primary-key tables matching a regex pattern
./support/scripts/cdc-ctl.sh discover primary '^order.*'

# Batch-onboard all matching PK tables in a single request (zero disruption to running tables)
./support/scripts/cdc-ctl.sh batch primary '^order.*' --gen gen-1 --suffix _mirror

# Lifecycle operations on an individual table task
./support/scripts/cdc-ctl.sh list PAUSED
./support/scripts/cdc-ctl.sh pause <taskId> "target index maintenance"
./support/scripts/cdc-ctl.sh resume <taskId>
./support/scripts/cdc-ctl.sh resync <taskId>
```

`202 Accepted` confirms durable registration; each sharded `TableActor` then drives `B_PENDING -> SCANNING -> REPLAYING -> ACTIVATING -> STREAMING` autonomously.

### 4.3 Common Operational States
- **`phase = PAUSED, failureCode = subscription_log_quota_exceeded`**: A stalled downstream table exceeded `per-table-max-log-bytes` in `pekko_capture_log`. `CdcCaptureRuntime` automatically sealed `STOP` (`K`) on that single subscription to protect the shared capture pool. Resolve the target bottleneck and re-onboard the table under a new `generation`.
- **`phase = PAUSED, failureCode = schema_incompatible`**: Upstream executed a destructive or narrowing DDL change (e.g., `DROP COLUMN` or primary-key alteration). Only the affected `TableActor` pauses; all sibling tables continue streaming unaffected.
- **Scale-Out & Cold-Table Passivation**: When HPA adds Worker pods, `LeastShardAllocationStrategy` rebalances active `TableActor` entities seamlessly from `event_journal` (`J`) and `pekko_sync_cdc_group_ledger` (`T`). Tables idle for 30 minutes automatically passivate out of JVM heap and wake transparently on the next Artery push or reconciliation tick.

### 4.4 Prometheus & Grafana Observability
Both Kubernetes deployments carry `prometheus.io/scrape: "true"` annotations (`:8080/metrics` on Capture Master pods and `:9090/metrics` on headless Worker TaskManager pods). Import [`support/grafana/pekko-cdc-overview.json`](../../support/grafana/pekko-cdc-overview.json) into Grafana to monitor active vs passivated `TableActor` counts, Artery fast-path push ratios, $O(1)$ dropped `L` partitions, upstream binlog lag, and `P50 / P95 / P99` target sink commit latency.

### 4.5 500-Table Pareto Benchmark & Kubernetes Chaos Verification
Use [`support/benchmark/pareto-500-tables.py`](../../support/benchmark/pareto-500-tables.py) and [`support/chaos/k8s-chaos-verify.sh`](../../support/chaos/k8s-chaos-verify.sh) to stress-test multi-hundred-table resident workloads and verify 100% row-level `CRC32` convergence across Capture `kill -9`, Worker shard rebalancing, poison-pill `DROP COLUMN` isolation, and online DDL evolution:

```bash
python3 support/benchmark/pareto-500-tables.py --tables 500 provision --seed-rows 200
python3 support/benchmark/pareto-500-tables.py --tables 500 onboard --wait-streaming
python3 support/benchmark/pareto-500-tables.py --tables 500 workload --duration-sec 180 --report-out target/bench.md
python3 support/benchmark/pareto-500-tables.py --tables 500 verify

./support/chaos/k8s-chaos-verify.sh
```
