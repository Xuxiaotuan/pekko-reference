package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.TablePhase

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

final class TableActorAsyncMaterializeSpec extends AnyFlatSpec with Matchers {

  private def localActorSystem(name: String): ActorSystem[Nothing] =
    ActorSystem[Nothing](Behaviors.empty, name, ConfigFactory.parseString("pekko.actor.provider = local"))

  "TableActor" should "reply Failed and return to idle when asynchronous materialization throws" in {
    val system = localActorSystem("async-materialize-failure")
    try {
      val actor      = system.systemActorOf(TableActor(() => throw new IllegalStateException("boom")), "failing-actor")
      val replyProbe = TestProbe[TableActor.Reply]()(system)

      actor ! TableActor.Start(replyProbe.ref)
      replyProbe.expectMessage(5.seconds, TableActor.Failed("java.lang.IllegalStateException: boom"))

      val statusProbe = TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.Status(statusProbe.ref)
      statusProbe.expectMessage(5.seconds, TableActor.Running(false))
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
    }
  }

  it should "acknowledge Stop issued while the graph is still being built" in {
    val system    = localActorSystem("async-materialize-stop")
    val graphPool = Executors.newSingleThreadExecutor()
    val graphEc: ExecutionContext = ExecutionContext.fromExecutor(graphPool)
    try {
      val shard = system.systemActorOf(Behaviors.empty[ClusterSharding.ShardCommand], "noop-shard")

      val started = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val behavior = TableActor.shardedWithPolicy(
        tableId = "orders_stop_during_materialize",
        shard = shard,
        graph = () => {
          started.countDown()
          release.await(5, TimeUnit.SECONDS)
          throw new IllegalStateException("must not materialize")
        },
        policy = TableActor.Policy(maxTransientRetries = 0, graphEc = Some(graphEc)))

      val actor      = system.systemActorOf(behavior, "stopping-while-materializing")
      val startProbe = TestProbe[TableActor.Reply]()(system)
      val stopProbe  = TestProbe[TableActor.Reply]()(system)

      actor ! TableActor.Start(startProbe.ref)
      started.await(5, TimeUnit.SECONDS) shouldBe true

      actor ! TableActor.Stop(stopProbe.ref)

      // Same-sender ordering guarantees Stop was processed before this phase probe; the reply can
      // only be `Initializing` while the actor is in `materializing`, so the latch below cannot
      // race the piped failure.
      val phaseProbe = TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.GetPhase(phaseProbe.ref)
      phaseProbe.expectMessage(5.seconds, TableActor.PhaseReply(TablePhase.Initializing, None))

      release.countDown()

      startProbe.expectMessage(5.seconds, TableActor.Failed("must not materialize"))
      stopProbe.expectMessage(5.seconds, TableActor.Stopped)

      // Stop must win over the failed materialization: the entity is idle, not paused.
      val statusProbe = TestProbe[TableActor.Reply]()(system)
      actor ! TableActor.Status(statusProbe.ref)
      statusProbe.expectMessage(5.seconds, TableActor.Running(false))
    } finally {
      system.terminate()
      Await.result(system.whenTerminated, 10.seconds)
      graphPool.shutdownNow()
    }
  }
}
