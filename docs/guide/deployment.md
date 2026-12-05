# 部署与运维手册

Pekko CDC 在生产环境中由两个职责独立的应用镜像组成：
- **`pekko-cdc-capture`**（模块 `capture/`，入口 `cn.xuyinyin.magic.cdc.capture.CaptureMain`）：加入集群 `capture` 角色，按 `captureId` 分片承载单源共享 `SharedMySQLCapture`（推荐部署 `2` 副本，1 主激活 + 1 热备毫秒级切换）。
- **`pekko-cdc-worker`**（模块 `worker/`，入口 `cn.xuyinyin.magic.cdc.worker.WorkerMain`）：加入集群 `worker` 角色，暴露 `8080` 管控 API，按 `taskId` 分片调度 `TableActor` 并通过 `SnapshotChunkWorker` 并行执行无锁全量切片（推荐部署 `>= 2` 副本并挂载 HPA）。

---

## 1. 构建发布包与容器镜像

```bash
# 生成 capture 与 worker 两个模块的可执行 Stage 目录
./support/scripts/package.sh

# 构建本地 Docker 镜像 (pekko-cdc-capture:0.1 与 pekko-cdc-worker:0.1)
sbt dockerBuild
```

两个镜像均基于 `eclipse-temurin:17-jre`（支持 `amd64` / `arm64`）：
- `pekko-cdc-capture` 仅打包 `common + capture + io.debezium`，暴露 `2551`（Artery TCP）与 `8558`（Pekko Management）；
- `pekko-cdc-worker` 仅打包 `common + worker + pekko-http`（不含 Debezium 引擎），暴露 `8080`（HTTP API）、`2551`（Artery TCP）与 `8558`（Pekko Management）。

---

## 2. 本地开发与 Docker Compose 演练

### 2.1 SBT 直接启动双角色进程
准备好源库与状态库（按 [配置与账号规范](configuration.md) 执行初始化 SQL）后，可在两个终端分别拉起捕获节点与工作节点：

```bash
# 终端 1：启动捕获节点
./support/scripts/run.sh capture -Dconfig.file=/path/to/capture.conf

# 终端 2：启动工作节点
./support/scripts/run.sh worker -Dconfig.file=/path/to/worker.conf
```

### 2.2 本地容器编排
[`support/deploy/local/docker-compose.yml`](../../support/deploy/local/docker-compose.yml) 提供了完整的本地拓扑模板（1 个开启 GTID/ROW/FULL 的 `source-mysql`、1 个自动挂载初始化脚本的 `state-mysql`、1 个 `cdc-capture` 与 2 个 `cdc-worker`）：

```bash
sbt dockerBuild
export MYSQL_ROOT_PASSWORD='root-local-password'
export CDC_SOURCE_PASSWORD='source-local-password'
export CDC_STATE_PASSWORD='state-local-password'
docker compose -f support/deploy/local/docker-compose.yml up -d
```

---

## 3. Kubernetes 生产部署（Kustomize）

生产级清单位于 [`support/deploy/kubernetes/cdc-runtime/`](../../support/deploy/kubernetes/cdc-runtime)，包含：
- `capture-deployment.yaml`：双副本 `RollingUpdate`（`maxUnavailable: 0`），通过 `CaptureDomainSharding` + MySQL 会话级 `GET_LOCK` 实现无脑裂平滑滚动升级。
- `worker-deployment.yaml` + `worker-service.yaml` + `worker-hpa.yaml`：多副本工作集群、Headless DNS 服务发现（供 Pekko Cluster Bootstrap 组网）与基于 CPU 利用率的 `2..8` 副本自动弹性扩缩容。

### 3.1 创建凭据 Secret 并应用清单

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

## 4. 日常任务提交与运维巡检

### 4.1 检查捕获域准入就绪度
即使源库处于零业务写入的静默期，`CdcCaptureRuntime` 也会通过有界 `WAKE` 脉冲在数秒内推进首个 `ACK` 并解锁 `ADMISSION_READY`：

```bash
curl -s http://127.0.0.1:8080/api/v1/cdc-captures | jq .
```

### 4.2 动态提交新表常驻同步（不影响已有表）

```bash
curl -s -X POST http://127.0.0.1:8080/api/v1/cdc-tasks \
  -H 'Content-Type: application/json' \
  -d '{
    "captureId": "primary",
    "table": "orders",
    "targetTable": "orders_mirror",
    "generation": "gen-1"
  }' | jq .
```

返回 `202 Accepted` 代表控制面已持久化受理；随后任务自动经历 `B_PENDING -> SCANNING -> REPLAYING -> ACTIVATING -> STREAMING`。

### 4.3 常见运维状态排查
- **`phase = PAUSED, failureCode = subscription_log_quota_exceeded`**：单表下游长期停滞导致其在 `pekko_capture_log` 中的未消费积压超过 `per-table-max-log-bytes`；系统已自动摘除该订阅以保护同源其他表，排查目标表阻塞后以新 `generation` 重新初始化该表即可。
- **`phase = PAUSED, failureCode = schema_incompatible`**：源表发生了删列、改主键或缩窄类型等非兼容 DDL；仅该表原地安全暂停，同集群其余表不受影响。
- **优雅停机与扩缩容**：`worker` 扩容时，`LeastShardAllocationStrategy` 自动将部分活跃 `TableActor` 迁移至新 Pod，新实例从 `event_journal`（`J`）与目标账本（`T`）无缝续跑；长期无变更的冷表在空闲 30 分钟后自动 `Passivate` 释放内存，有新变更推送时毫秒级透明唤醒。
