# Apache Pekko 原理与架构精讲（四）：Pekko Remoting 与 Artery 引擎——多通道传输、序列化体系与零拷贝优化

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

当你在代码里写下 `remoteActorRef ! PushBatch(data)` 时，这条消息在两台机器之间究竟经历了什么？为什么有时候发一个 2 MB 的大消息，整个集群的心跳都会突然断连？为什么生产环境**严禁使用 Java 原生序列化**？

这一篇我们拆开 Pekko 跨节点通信的物理引擎——**Artery**，讲清它的多通道架构、序列化插件体系、零拷贝 `ByteBufferSerializer` 规范与网络隔离（Quarantine）机制。

---

## 1 从 Classic Netty 到 Artery：为什么重写传输层？

早期 Akka Classic 使用 Netty 3 作为网络传输层，存在锁竞争重、内存拷贝次数多、大消息与集群心跳混在同一条 TCP 流里互相阻塞等历史包袱。**Artery** 是完全基于 Pekko Streams（TCP 模式）或 Aeron（UDP 模式）重写的下一代高性能传输引擎，也是 Apache Pekko 1.x 的**唯一默认传输层**：

- **`artery.transport = tcp`**（生产默认首选，K8s/云网络最省心）：基于 Pekko Streams TCP，兼容所有容器网络插件（Calico / Cilium / Flannel）、Service 负载均衡与 TLS；
- **`artery.transport = aeron-udp`**（超低延迟内网/金融交易场景）：基于共享内存与 UDP 协议栈，避免内核 TCP 队列抖动，但对容器 `/dev/shm` 与 UDP 防火墙有额外运维要求。

---

## 2 Artery 三通道隔离架构：彻底消灭控制面队头阻塞

Artery 最精妙的设计之一，是在两台集群节点之间默认拆分出 **三条独立的逻辑传输通道（Lanes）**，防止大流量业务数据饿死集群控制消息：

```mermaid
flowchart LR
    subgraph NODEA["Node A (发送端 Artery)"]
        CTRL["系统控制消息<br/>Heartbeat / Gossip / Watch"]
        ORD["普通业务消息<br/>Command / PushBatch (<= 256 KiB)"]
        LRG["大消息通道<br/>Configured Large Messages"]
    end

    subgraph WIRE["三条独立流 (互不阻塞)"]
        L1["Control Stream (最高优先)"]
        L2["Ordinary Stream (并发序列化池)"]
        L3["Large Messages Stream (独立分块)"]
    end

    subgraph NODEB["Node B (接收端 Artery)"]
        IN["反序列化 + 路由投递至目标 Mailbox"]
    end

    CTRL --> L1 --> IN
    ORD  --> L2 --> IN
    LRG  --> L3 --> IN
```

1. **Control Stream（系统控制流）**：专门承载 Cluster 心跳、Gossip 状态同步、DeathWatch 监控、`ClusterSharding` 协调消息——**即使业务通道正在每秒狂推 50 MB 数据，心跳包也永远走独立 VIP 车道，绝不会被堵死误判宕机！**
2. **Ordinary Stream（常规消息流）**：承载绝大部分应用消息，支持多线程并行序列化（`advanced.outbound-lanes`）与复用直接内存缓冲区（`ByteBuffer` 池），将 GC 压力压到极低；
3. **Large Messages Stream（大消息独立流）**：可在 HOCON 中把已知的大载荷消息类配置进 `pekko.remote.artery.large-message-destinations`，使其走单独通道，避免堵塞其他高频小消息（同时注意 `maximum-frame-size` 默认 `256 KiB`，超大流传输应优先使用第五篇/第八篇讲的 **`StreamRefs`** 而非盲目调大单帧上限！）。

---

## 3 Pekko 序列化体系：禁止 Java 序列化与三档选型

在分布式集群中，**序列化往往是仅次于磁盘 I/O 的第二大 CPU 与内存分配热点**。Apache Pekko 默认直接禁用不安全且极慢的 Java 原生序列化（`allow-java-serialization = off`），推荐按业务吞吐分级选用三种序列化器：

| 序列化方案 | 典型吞吐与体积 | 演进兼容性 | 适用消息类型 |
| --- | --- | --- | --- |
| **Jackson JSON / CBOR**（`pekko-serialization-jackson`） | 中高（CBOR 二进制比 JSON 省 30%+ 体积，零代码生成） | 好（增减可选字段天然兼容） | 控制面命令、DData 心跳/QoS DTO、常规业务实体命令 |
| **Protobuf**（Google Protocol Buffers） | 很高（紧凑变长编码 + 跨语言） | **极佳**（基于 Tag 编号，前后向兼容最强） | 长期落盘的 `Persistence` 事件/状态、跨版本滚动升级核心协议 |
| **定制 `ByteBufferSerializer`**（零拷贝二进制帧） | **极致**（直接读写 Artery 复用 `ByteBuffer`，0 中间数组分配） | 需自行维护 Manifest 版本号 | 每秒数千上万次的高频数据面热路径（如本仓 `PushCompressedBatch` / WAL 副本帧） |

### 3.1 Jackson CBOR 标准配置范式（标记接口绑定）
定义一个空的标记 trait（如本仓的 `trait CborSerializable`），在 `application.conf` 中统一绑定，所有需要跨节点或持久化的 `case class` 混入即可：

```hocon
pekko.actor {
  serializers {
    jackson-cbor = "org.apache.pekko.serialization.jackson.JacksonCborSerializer"
    cdc-binary   = "cn.xuyinyin.magic.cdc.cluster.CdcBinaryWireSerializer"
  }
  serialization-bindings {
    "cn.xuyinyin.magic.cdc.model.CborSerializable"                 = jackson-cbor
    "cn.xuyinyin.magic.cdc.cluster.TablePushProtocol$PushCompressedBatch" = cdc-binary
  }
}
```
> **重要规则**：不要使用 `java.io.Serializable` 作为绑定键，否则第三方库里的普通异常或集合也会被意外卷入自定义序列化器；永远使用**项目自有标记 trait**！

### 3.2 定制 `ByteBufferSerializer` 的三条铁律
如果你想压榨极致网络吞吐，可以实现 `SerializerWithStringManifest with ByteBufferSerializer`（参见本仓 [`CdcBinaryWireSerializer.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala)），但必须死守三条铁律：
1. **全局唯一 `identifier`**：不要占用 `0..100`（Pekko 框架保留区间），选用固定魔数 ID（如 `20261214`）；
2. **显式强制 `ByteOrder.BIG_ENDIAN` 并在 `finally` 中还原**：Artery 传入的复用 `ByteBuffer` 在 x86/ARM64 上默认是 **`LITTLE_ENDIAN`**！如果不显式统一字节序，一进真实网络就会把长度头读反、直接触发 `OutOfMemoryError`；
3. **解码前强制做 `len >= 0 && len <= buf.remaining()` 边界校验**：防止损坏帧或版本错位诱导 JVM 分配几 GB 数组。

---

## 4 消息投递语义与隔离（Quarantine）机制

### 4.1 Pekko 默认的投递语义是什么？
**At-Most-Once（至多一次） + 同发送方到同接收方保序（Pairwise FIFO）**：
- Actor A 依次向 Actor B 发送 `M1, M2, M3`，B 绝不会以 `M2` 在 `M1` 之前的顺序收到（最多可能丢掉中间某条，例如网络闪断时只收到 `M1, M3`）；
- **为什么默认不做“恰好一次”？** 因为网络传输层的“恰好一次”在数学上无法端到端保证应用层幂等（消费方落库崩溃照样要重放），把去重交给业务层/可靠投递协议（如 `WorkPullingProducerController`、或本仓的 `prevSubscriptionSeq` 链表 + 目标库 `group_ledger`）才能做到真正的端到端精确一次！

### 4.2 什么是 Quarantine（网络隔离）？
当节点 A 与节点 B 失联超过集群容忍阈值并被移出集群后，节点 A 会把节点 B 的旧 `UID` 永久打入 **Quarantine（隔离黑名单）**：
- 即使底层 TCP 稍后突然恢复，来自旧 `UID` 的迟到数据包也会被 Artery 彻底丢弃，防止“假死僵尸节点”苏醒后破坏新主状态；
- 被隔离的节点无法自己“原地复活”重新加入集群，**必须重启 JVM 进程生成全新的 `UID`**（在 Kubernetes 里配置 `pekko.cluster.downing-provider-class` + `exit-jvm = on`，由 Kubelet 秒级拉起干净新 Pod 即可自动恢复）。

---

## 小结

Artery 用 **三通道流隔离** 护住了集群控制面心跳，用 **可插拔序列化注册表 + 零拷贝 `ByteBufferSerializer`** 拿下了高吞吐，用 **`UID` 级别的 Quarantine 隔离** 守住了僵尸节点安全线。

有了可靠的跨 JVM 传输引擎之后，多台机器究竟是如何不靠 ZooKeeper 自己组成一个高可用集群、又是如何判断谁真死了谁只是 GC 卡顿、发生网络分区脑裂时该听谁的？下一篇深入 **Pekko Cluster 的核心分布式协议**——见[第五篇：Pekko Cluster 内核原理](05-cluster-gossip-failure-detector-sbr.md)。
