# Apache Pekko 原理与架构精讲（八）：Pekko Streams、Pekko HTTP 与生产可观测调优全景

作者：xuyinyin
[总目录](README.md) · [01. Actor 哲学](01-actor-model-and-reactive-foundation.md) · [02. Typed 内核](02-typed-actor-internals-mailbox-dispatcher.md) · [03. 交互模式](03-interaction-patterns-timers-stash-router.md) · [04. Artery 与序列化](04-remoting-artery-and-serialization.md) · [05. Cluster 与 SBR](05-cluster-gossip-failure-detector-sbr.md) · [06. Sharding 与 CRDT](06-cluster-sharding-singleton-and-crdt.md) · [07. Persistence 与 CQRS](07-persistence-event-sourcing-durable-state.md) · [08. Streams 与调优](08-streams-http-and-production-tuning.md)

普通 Actor 之间发消息默认是“纯推模式（Push）”——如果上游生产者每秒吐 50,000 条，下游消费者每秒只能落库 5,000 条，无界邮箱很快就会把 JVM 堆撑爆 OOM。

为了在**恒定有界内存**下跑出极致吞吐，Apache Pekko 在 Actor 内核之上构建了完整遵循 Reactive Streams 标准的 **Pekko Streams**，并基于它打造了全栈非阻塞流式 Web 服务器 **Pekko HTTP**。收官篇我们把 Streams 底层背压与融合优化、跨节点流原语、Pekko HTTP 以及一套拿来即用的**生产上线调优检查表**全部讲透。

---

## 1 Pekko Streams 核心原理：动态推拉背压（Dynamic Push-Pull）

Pekko Streams 的四大基石概念极其清晰：
- **`Source[Out, Mat]`**：1 个输出口（数据生产者，如 Kafka、JDBC 分页游标、TCP Socket）；
- **`Flow[In, Out, Mat]`**：1 进 1 出（转换、过滤、分批、异步并发写库）；
- **`Sink[In, Mat]`**：1 个输入口（最终消费落点）；
- **`RunnableGraph[Mat]`**：首尾闭合的蓝图——注意它只是**不可变描述对象**，直到调用 `.run()` 才会真正物化（Materialize）成后台运行的 Actor 与缓冲区！

```mermaid
flowchart LR
    SRC["Source (上游)"] ==>|"数据元素 (Push)"| FLW["Flow (mapAsync / groupedWithin)"] ==>|"数据元素 (Push)"| SNK["Sink (下游)"]
    SNK -.->|"Demand: Request(n) (Pull)"| FLW -.->|"Demand: Request(n) (Pull)"| SRC
```

**动态推拉（Dynamic Push-Pull）的精妙之处**：
- **当下游比上游慢时（背压模式）**：下游消费完才发 `Request(1)`，上游收到需求才推下一个元素，整条链路自动降速到下游的真实吞吐，内存永远恒定；
- **当下游比上游快时（高速推送模式）**：下游提前发出一批预留需求（如 `Request(16)`），上游只要产出数据就直接推送无需每次来回等握手，延迟与吞吐媲美纯内存队列！

---

## 2 算子融合（Operator Fusion）与 `.async` 异步边界

写出高性能 Pekko Streams 的第一课，是理解 **Operator Fusion（算子融合）**：

```scala
Source(1 to 1000000)
  .map(_ * 2)
  .filter(_ % 4 == 0)
  .map(_.toString)
  .runWith(Sink.ignore)
```

在默认开启自动融合下，上面整条管道并**不会**启动 4 个 Actor，而是被 Pekko 编译融合进**同一个底层 `ActorGraphInterpreter`（单线程同步函数调用）**！这省掉了所有跨线程切换和队列开销，单核每秒轻松跑出千万级元素。

**但什么时候必须手动打断融合、加 `.async` 边界？**
- 当管道中某一步是**重 CPU 计算**（例如大型 JSON 序列化、Deflate 压缩、SHA-256 哈希）或耗时外部调用，而下一步也是重计算时：如果融合在同一个单线程里，两步只能串行跑！
- 在它们之间插入 **`.async`**，Pekko 会把前后拆成两个独立运行的 Actor 并自动在中间放一个有界缓冲队列（默认 `16` 个元素），两步立刻在多核 CPU 上真正并行流水重叠！

### 高频生产算子速查与避坑
| 算子 | 行为与关键细节 | 避坑提示 |
| --- | --- | --- |
| **`mapAsync(parallelism)(fn)`** | 最多同时飞 `parallelism` 个 `Future`，**按原始输入顺序严格保序输出** | 适合数据库写入等需保序场景；若其中 1 个 Future 卡住会阻塞后续输出（队头阻塞） |
| **`mapAsyncUnordered(p)(fn)`** | 谁先完成谁先往下游吐，吞吐更高 | 仅限对结果顺序无要求场景（如无序缓存预热、通知推送） |
| **`groupedWithin(n, duration)`** | 凑够 `n` 条**或**超时 `duration` 立即打包成 `Seq[T]` 发射 | **批量写库神技**（高流量满批吃满吞吐，低流量按 `duration` 迅速收尾不卡延迟） |
| **`buffer(size, OverflowStrategy)`** | 显式缓冲区；策略支持 `backpressure / dropHead / dropTail / fail` | 实时监控指标流可用 `dropHead` 丢旧保新；账务/CDC 数据流必须坚持 `backpressure` |
| **`KillSwitches.single`** | 注入外部停流开关，调用 `shutdown()` 优雅排空在途元素 | 常驻后台流必须挂载，配合 `PostStop` / `CoordinatedShutdown` 安全停机 |
| **`RestartSource.withBackoff`** | 底层源断连失败时自动按指数退避重启整段 Source | 防止单次网络闪断导致整个常驻流永久死亡 |

---

## 3 高级流原语：自定义 `GraphStage`、`WorkPulling` 与 `StreamRefs`

当内置算子不够用时，Pekko Streams 提供三把进阶利器：
1. **自定义 `GraphStage[Shape]`**：精确掌控 `onPush`、`onPull`、`TimerGraphStageLogic` 与外部异步回调 `getAsyncCallback`（如本仓 `CaptureBatchStage` 融合了内存直推队列 + RingBuffer 补洞 + 指数退避 SQL 轮询）；
2. **`WorkPullingProducerController` + `ConsumerController`**（`pekko-actor-typed` Reliable Delivery）：集群级需求驱动任务拉取，快节点多干、慢节点不积压、节点宕机由 DeathWatch 自动重派（如本仓 `SnapshotWorkPullingCoordinator`）；
3. **`StreamRefs`（`SourceRef` / `SinkRef`）**：把一条背压流安全跨越 Artery TCP 发给远端集群节点，专门用于传递百 MB/GB 级日志段或文件流，彻底告别 Artery 单帧 `256 KiB` 限制与 OOM（如本仓 `PekkoWalReplicationActor` 副本追赶）。

---

## 4 Pekko HTTP：全链路背压的响应式 Web 引擎

**Pekko HTTP** 并不是传统 Servlet（每请求绑一条阻塞线程）的封装，它的底层连接、HTTP 解析、请求体读取、响应体写出**100% 构建在 Pekko Streams 之上**！

```scala
val route: Route =
  pathPrefix("api" / "v1" / "tasks") {
    concat(
      get {
        parameters("limit".as[Int].withDefault(50)) { limit =>
          onSuccess(taskService.listAsync(limit)) { page =>
            complete(StatusCodes.OK, page)
          }
        }
      },
      post {
        entity(as[CreateTaskRequest]) { req =>
          onSuccess(taskService.submitAsync(req)) { accepted =>
            complete(StatusCodes.Accepted, accepted)
          }
        }
      }
    )
  }
```

**Pekko HTTP 两大生产铁律**：
1. **流式上传/下载恒定低内存**：即便客户端上传 10 GB 文件或下载百万行导出 CSV，通过 `extractDataBytes` 直接把 `Source[ByteString, Any]` 接进下游文件/对象存储 `Sink`，整个过程背压传递到 TCP 滑动窗口，JVM 堆占用恒为几 MB；
2. **Route 内部绝不做同步阻塞调用**：如果后端服务是同步 JDBC，必须扔进独立阻塞池 `Future(blocking(...))(controlBlockingEc)` 后用 `onSuccess` 异步响应，严禁堵死 HTTP Dispatcher！

---

## 5 生产上线调优与可观测性检查清单（Checklist）

把一个 Apache Pekko 集群推上生产前，逐项核对下面这张检查表，可以提前躲开 90% 的线上故障：

| 检查域 | 必须落地的生产配置与红线 |
| --- | --- |
| **1. Dispatcher 隔离** | `default-dispatcher` 严禁执行任何阻塞 I/O；JDBC / 磁盘 / 同步 SDK 一律隔离到独立 `fixed-pool-size` 阻塞池 |
| **2. 序列化安全** | 保持 `allow-java-serialization = off`；跨节点协议用 Jackson CBOR / Protobuf，数据面热路径自定义 `ByteBufferSerializer` 时强制 `BIG_ENDIAN` + 边界校验 |
| **3. 集群防脑裂（SBR）** | 生产必须启用 `SplitBrainResolverProvider`（奇数节点 `keep-majority`，偶数/金融级用 K8s `lease-majority`）；云/K8s 环境 `failure-detector.threshold` 调至 `10.0 ~ 12.0` |
| **4. 优雅上下线** | K8s 必须使用 `SIGTERM` + 足够长的 `terminationGracePeriodSeconds` 让 `CoordinatedShutdown` 完成 Sharding/Singleton 优雅迁移；双节点反亲和部署配 `maxUnavailable=1, maxSurge=0` |
| **5. JVM 与 GC** | JDK 17+ 推荐 **G1GC**（或大堆低延迟选 **ZGC**），容器显式设置 `-XX:MaxRAMPercentage` 留足堆外 DirectBuffer 空间（Artery / Netty / Deflater JNI） |
| **6. 可观测性** | 暴露 Prometheus 指标（Mailbox 深度、DeadLetters 计数、Sharding 活跃实体数、GC 停顿、流背压延迟）+ 零唤醒 `GetClusterShardingStats` 巡检接口 |
| **7. 测试防护网** | 坚持三层测试：**纯函数逻辑单测** + **`ActorTestKit / PersistenceTestKit / StreamTestKit`**（严禁 `Thread.sleep`，一律 `TestProbe`）+ **故障注入测试**（断网/丢包/字节序回归） |

---

## 八篇全集结语

到这里，你已经完整走完了 **Apache Pekko 原理与架构精讲** 的全部八篇：
- 从 **Actor 模型第一性原理** 与 **Typed 运行时内核**（第 01~02 篇）；
- 到 **七大异步交互模式** 与 **Artery 零拷贝网络序列化**（第 03~04 篇）；
- 再到 **去中心化 Cluster Gossip / Phi Accrual / SBR 防脑裂** 与 **Sharding / Singleton / Daemon / CRDT**（第 05~06 篇）；
- 最后收口于 **Persistence / DurableState / CQRS** 与 **Streams / HTTP / 生产调优**（第 07~08 篇）。

如果你准备把理论立刻变成肌肉记忆，现在就可以切去读本仓配套的 **[《用生产级 CDC 项目学透 Apache Pekko（5 篇实战教材）》](../pekko-guide/README.md)**，一边看真实代码一边跑 `sbt testAll`，亲手感受这套分布式运行时在真实工程里的力量。
