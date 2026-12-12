# 万表批量 marker 实验

[临时源库脚本](source-mysql.sh) 在验收命名空间创建独立 MySQL、ClusterIP、配置、Secret 和 PVC。使用一次性名称。先确认同节点没有其他基准测量，批量建表也会产生磁盘负载。

```bash
name=bmsrc-$(openssl rand -hex 3)
bash source-mysql.sh provision --name "$name"
bash source-mysql.sh verify --name "$name"
bash source-mysql.sh seed --name "$name" --tables 10000
bash source-mysql.sh switch-plan --name "$name"
```

脚本只打印切换方案。Capture 和 Worker 必须指向同一个空状态库，`DB_NAME` 和 `CDC_STATE_DATABASE` 同时切换。不要复用已经绑定其他源 UUID 的 `primary` 状态。`CDC_SOURCE_LINEAGE` 取临时源库 UUID，`CDC_STATE_LINEAGE` 仍取状态库实例 UUID。源库账号密码从临时 Secret 引用，跨命名空间时仅复制 CDC 账号所需的键。

启用 `CDC_SUBSCRIBE_BATCH=true`，检查源端新建控制表的 `generation` 为 `MEDIUMTEXT`。已有短列会回退单条模式。MySQL 8.4 使用 `SHOW BINARY LOG STATUS`。本次源库配置为 ROW、FULL 和 GTID ON。

在能访问 ClusterIP 的节点上加载验收环境，覆盖 `SRC_*` 和 `STATE_DB`，运行 [cold_progress.py](../cold_progress.py)。脚本要求源表为 `t_00000` 至 `t_09999`，目标表添加随机后缀。准备目标表的时间单列，提交请求时开始计时。每五秒采一次任务阶段和订阅状态。连续五分钟在线数没有创新高或累计一小时会结束观测并报告未完成。最后核对源端控制记录数和批量载荷成员数，向最多 100 张在线表写入并核对目标值。批量写入后才开始读目标，延迟包含后续写入和采样时间。

保留输出后，先将服务切回原状态库和源库并验证，再清理本次临时源库。下列命令会删除临时 PVC 及其中数据。

```bash
bash source-mysql.sh cleanup --name "$name"
```
