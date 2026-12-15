# Apache Pekko 实战（五）：Pekko Streams、Artery 定制零拷贝协议与工程测试体系

作者：xuyinyin
[教材目录](README.md) · [第一篇：Typed Actor 范式](01-pekko-typed-actor-paradigm.md) · [第二篇：Cluster 与 DData CRDT](02-pekko-cluster-ddata-coordination.md) · [第三篇：Cluster Sharding 万级治理](03-pekko-cluster-sharding-scale.md) · [第四篇：Persistence 持久化演进](04-pekko-persistence-event-to-durable.md) · [第五篇：Streams、Artery 与测试](05-pekko-streams-artery-testing.md)

前四篇解决了控制面与状态管理，但真正决定系统能不能跑出每秒数千乃至上万行吞吐、内存稳如直线不 OOM 的，是 **Pekko Streams** 与底层的 **Artery TCP 序列化层**。

这一篇作为收官之作，直接解剖本仓最高频的四块数据面引擎源码：
1. **自定义背压 `GraphStage`**（[`CaptureTableGraphAccess.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala)）与 **`KillSwitch` 优雅停流**（[`TableCdcGraph.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala)）；
2. **Typed Reliable Delivery 需求拉取**（[`SnapshotWorkPullingCoordinator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotWorkPullingCoordinator.scala)）与 **跨节点流传输 `StreamRefs`**（[`PekkoWalReplicationActor.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalReplicationActor.scala)）；
3. **零拷贝 Artery `ByteBufferSerializer`**（[`CdcBinaryWireSerializer.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala)）以及我们踩过的 **Artery 默认 `LITTLE_ENDIAN` OOM 真实血案**；
4. **工程级测试金字塔**：如何在 20 秒内零外部数据库跑完 `546` 条 Pekko 自动化测试。

---

## 1 Pekko Streams 核心：背压、自定义 `GraphStage` 与 `KillSwitch`

Pekko Streams 遵循 Reactive Streams 规范，最核心的一句话是：**“下游不拉（`onPull`），上游绝不推（`push`）”**——这让内存占用天然有界，不会因为生产快、消费慢把 JVM 撑爆。

### 1.1 何时需要手写自定义 `GraphStage`？
常规管道用 `Source.mapAsync(1)(...).runWith(Sink.ignore)` 就够了。但当你的数据源同时需要**“监听外部 Actor 推送队列 + 队列空时走异步非阻塞远程补洞 + 补洞未命中再回退 SQL 查库 + 空闲指数退避定时器”**时，就需要继承 `GraphStage[SourceShape[Out]]` + `TimerGraphStageLogic`（见 [`CaptureTableGraphAccess.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/client/CaptureTableGraphAccess.scala) 中的 `CaptureBatchStage`）：

```mermaid
flowchart TB
    PULL["下游触发 onPull()"] --> CHECK{"内存 pushQueue<br/>有连续帧?"}
    CHECK -->|"命中 (prevSeq 连续)"| PUSH["立刻 push(out, batch)<br/>0 查库、微秒级发射!"]
    CHECK -->|"队列空或断链"| RING{"RingBuffer<br/>异步补洞?"}
    RING -->|"GapHit"| PUSH
    RING -->|"GapMiss / 未启用"| DB["异步投递 blockingEc 读 L<br/>AsyncCallback 回传 Stage 线程"]
    DB -->|"读到数据"| PUSH
    DB -->|"空结果"| BACKOFF["scheduleOnce(PollKey, delay)<br/>指数退避 100ms -> 1600ms"]
```

**手写 `GraphStage` 的三条铁律**：
1. **所有外部异步回调必须包一层 `getAsyncCallback[T](...)`**：绝不能在 `Future.onComplete` 线程里直接调用 `push(out, elem)` 或修改 Stage 内部字段！`AsyncCallback` 会安全地把结果投递回 Stage 专属的执行线程；
2. **永远先判断 `isAvailable(out)` 再 `push(out, elem)`**：重复 `push` 会直接抛出 `IllegalArgumentException: Cannot push port twice`；
3. **用 `KillSwitches.single` 实现优雅停流**：在 [`TableCdcGraph.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/TableCdcGraph.scala) 中，当实体被 `Passivate` 或暂停时，调用 `killSwitch.shutdown()` 让正在提交的当前批次安全落盘、触发收尾钩子刷完合并进度后才完成流，绝不粗暴打断半截事务。

---

## 2 跨节点流协作利器：`WorkPulling` 与 `StreamRefs`

当数据流跨越多台 Worker/Capture Pod 时，Pekko 提供了两个被严重低估的宝藏原语：

### 2.1 `WorkPullingProducerController`：告别慢节点木桶效应
传统做法是协调者把 100 个任务轮询（Round-Robin）`ask` 推给 4 个 Worker。如果 Worker-3 正在 Full GC，它手里分到的 25 个任务会卡住整场作业。

改用 Pekko Typed 的 **Work-Pulling 模式**（[`SnapshotWorkPullingCoordinator.scala`](../../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/stream/SnapshotWorkPullingCoordinator.scala)）后，角色彻底反转：
- 每个 Worker 启动一个 `ConsumerController` 注册到共享 `ServiceKey`；
- 谁干完手头任务、发回 `delivery.confirmTo ! ConsumerController.Confirmed`，谁就立刻拉走下一个任务——**快节点多干、慢节点不积压、新扩容节点中途自动加入、节点被 `SIGKILL` 强杀时未确认任务由 Pekko DeathWatch 自动重派！**

```scala
// SnapshotWorkPullingCoordinator.scala —— 消费者端：干完确认即自动触发下一波需求拉取
Behaviors.receiveMessage { delivery =>
  val work = delivery.message
  executeWithRetry(work).onComplete {
    case Success(res) =>
      work.resultSink ! ChunkCompleted(work.rangeIndex, res)
      delivery.confirmTo ! ConsumerController.Confirmed // 确认后 ConsumerController 自动向 Producer 要新活！
    case Failure(err) => ...
  }(blockingEc)
  Behaviors.same
}
```

> **实战细节提醒**：`ConsumerController.Settings.withFlowControlWindow(flowControlWindow)` 必须 `>= 4`（因为 Pekko 在消费到半窗时自动补发需求令牌，设成 1 或 2 会触发初始化断言失败）。

### 2.2 `StreamRefs`：跨 JVM 零 OOM 流式传输大文件/日志段
在 3 副本顺序段 WAL（[`PekkoWalReplicationActor.scala`](../../../storage/src/main/scala/cn/xuyinyin/magic/cdc/sharedlog/wal/PekkoWalReplicationActor.scala)）中，当一个宕机重连的 Follower 落后了 50 万条帧时，绝不能把 50 万条帧塞进一个 `Vector` 当普通 Actor 消息发过去（立刻超出 Artery `maximum-frame-size` 甚至直接 OOM）。

用 **Pekko `StreamRefs`** 只需两行代码就能把本地 `Source` 变成一条可跨节点发给远端 Actor 的背压流句柄 `SourceRef[T]`：
```scala
// Leader 端：把本地 WAL 追赶 Source 物化为跨节点 SourceRef 发给 Follower
val sourceRef: SourceRef[WalWireFrames] = catchUpSource.runWith(StreamRefs.sourceRef())
followerRef ! CatchUpStreamReady(sourceRef)

// Follower 端：像消费本地流一样接入，自动享受跨 TCP 端到端背压！
sourceRef.source.mapAsync(1)(applyCatchUpBatch).runWith(Sink.ignore)
```

---

## 3 Artery 定制 `ByteBufferSerializer` 与一场惊心动魄的字节序 OOM 血案

默认情况下，Pekko Cluster 节点间消息走 Jackson CBOR 序列化——对控制面命令完全够用，但在每秒数千批数据面热推下，JSON/CBOR 字段名与中间对象分配会白白吃掉可观 CPU。

Pekko Artery 原生支持 **`ByteBufferSerializer`** 接口：允许你把对象**直接写进 Artery 复用的堆外/直接 `ByteBuffer`**，实现零中间 `Array[Byte]` 分配的高速二进制传输（见 [`CdcBinaryWireSerializer.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala)，注册 ID `20261214`）。

### 生产级血泪坑：Artery 传入的 `ByteBuffer` 默认是 `LITTLE_ENDIAN`！
这是我们在 Stage 5 上线前亲手踩穿、花了一轮压测才揪出来的**教科书级深坑**：
- 写单元测试时，我们自己用 `ByteBuffer.allocate(size)` 测试 `toBinary(obj, buf)` / `fromBinary(buf, manifest)`，Java 默认 `ByteBuffer.allocate` 是 **`BIG_ENDIAN`**，单测 100% 绿灯！
- 结果一进真实多容器 Artery TCP 运行环境，Worker 节点刚收到第一帧推送就当场 **`OutOfMemoryError: Requested array size exceeds VM limit`**！
- **真相**：Pekko Artery Aeron/TCP 底层为了匹配 x86_64 / ARM64 CPU 原生字节序，传进 `ByteBufferSerializer` 的复用缓冲区被设为了 **`ByteOrder.LITTLE_ENDIAN`**；一旦两端编解码假设不一致或与 `toBinary(o): Array[Byte]` 混用，一个 `256` 字节的长度前缀 `0x00000100` 按反字节序读出来就变成了 `0x00010000` 甚至十几亿字节，紧接着 `new Array[Byte](len)` 直接把 JVM 炸穿！

**铁律写法（务必背下来，见 [`CdcBinaryWireSerializer.scala`](../../../common/src/main/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializer.scala#L48-L98)）**：
```scala
override def toBinary(o: AnyRef, buf: ByteBuffer): Unit = {
  val prevOrder = buf.order()
  buf.order(ByteOrder.BIG_ENDIAN) // ① 强制显式统一字节序！
  try {
    // ... 编码逻辑 ...
  } finally {
    buf.order(prevOrder)          // ② 用完务必恢复 Artery 复用缓冲区的原字节序！
  }
}

// ③ 解码时永远做剩余长度边界校验，拒绝畸形长度直接分配大数组！
private def readBytes(buf: ByteBuffer): Array[Byte] = {
  val len = buf.getInt()
  if (len < 0 || len > buf.remaining())
    throw new IllegalArgumentException(s"Invalid binary wire length=$len remaining=${buf.remaining()}")
  val arr = new Array[Byte](len)
  buf.get(arr)
  arr
}
```
写完后，**一定要在单元测试里专门加一条传入 `ByteBuffer.allocate(...).order(ByteOrder.LITTLE_ENDIAN)` 的回归测试**（见 [`CdcBinaryWireSerializerSpec.scala`](../../../storage/src/test/scala/cn/xuyinyin/magic/cdc/cluster/CdcBinaryWireSerializerSpec.scala)）！

---

## 4 工程级 Pekko 测试金字塔：如何 20 秒零外设跑完 546 条测试？

很多团队怕用 Pekko，是因为觉得“异步分布式代码太难测、动不动 `Thread.sleep` 导致 CI 天天闪红”。本仓之所以能稳稳跑出 **546 条全绿测试且单次全量执行仅 ~21 秒**，靠的是严格分层的三层测试纪律：

1. **第一层（最快、最稳）：剥离纯函数内核单测**
   - 把状态机决策、热点再均衡（`HotShardLoadBalancer.planMigrations`）、WAL 帧编解码（`PekkoWalFrameCodec`）、配置开关解析（`CdcV2FeatureFlags`）写成无 Actor 依赖的纯函数，普通 `AnyFunSuite` 毫秒级跑完几百个边界条件。
2. **第二层：单 JVM 内嵌 `ActorTestKit` + `TestProbe` + `PersistenceTestKit` + `TestSink`**
   - 绝不用 `Thread.sleep` 猜异步完成，一律用 `probe.expectMessage(...)`、`probe.receiveMessage(3.seconds)` 或 `eventually` 断言；
   - 测试完成后必须在 `afterAll()` 中调用 `testKit.shutdownTestKit()` 回收 `ActorSystem`，防止多线程池残留拖慢或污染后续套件。
3. **第三层：内存模拟故障注入（代理拦截 / 丢包 / 断连）**
   - 如 `ChaosAndParetoResilienceSpec` 在单 JVM 内故意丢弃 Artery 直推包验证 `CaptureBatchStage` 自动无损回退补洞；`PekkoWalQuorumAndCatchUpSpec` 在单 JVM 内用 3 个真实 `PekkoWalReplicationActor` 验证 2/3 Quorum 多数派写入、孤立旧 Leader 脏尾截断与 `StreamRefs` 追赶。

---

## 5 动手实验：亲手跑通本篇三大核心套件

```bash
# 1. 验证 Artery ByteBufferSerializer (含 LITTLE_ENDIAN 回归测试)
sbt "pekko-cdc-storage/testOnly cn.xuyinyin.magic.cdc.cluster.CdcBinaryWireSerializerSpec"

# 2. 验证 3 副本 WAL Quorum、脏尾截断与 StreamRefs 追赶
sbt "pekko-cdc-storage/testOnly cn.xuyinyin.magic.cdc.sharedlog.wal.PekkoWalQuorumAndCatchUpSpec"

# 3. 验证 WorkPullingProducerController 需求拉取与 Worker 故障自动重派
sbt "pekko-cdc-worker/testOnly cn.xuyinyin.magic.cdc.worker.stream.SnapshotWorkPullingSpec"

# 4. 挑战全仓 5 模块 546 条测试一键全绿！
sbt -batch 'Test / compile' testAll
```

---

## 全系列结语：学完这五篇，你带走了什么？

从单机 `Behaviors.receiveMessage` 出发，一路穿过 `ClusterBootstrap`、`Receptionist`、`ShardedDaemonProcess`、`LWWMap/PNCounter CRDT`、`ClusterSharding` 万级钝化与零唤醒内省、`EventSourced` 到 `DurableState` 演进、自定义背压 `GraphStage`、`WorkPulling`、`StreamRefs` 以及零拷贝 `ByteBufferSerializer`——你现在掌握的已经不是某个零碎 API，而是**一整套可以直接设计高可用分布式状态引擎的 Apache Pekko 工程方法论**。

接下来，建议你带着这份 Pekko 视角，回过头去读[《Pekko CDC 内核剖析（五篇）》](../articles/README.md)，或者直接在本地改一改 `CdcV2FeatureFlagsSpec` / `HotShardLoadBalancerSpec` 亲手做实验——最好的学习方式，永远是把一套真实的生产级代码拆开、改坏、再亲手修绿。
