package cn.xuyinyin.magic.cdc.cluster

import cn.xuyinyin.magic.cdc.cluster.CaptureRingProtocol.{GapHit, GapMiss}
import cn.xuyinyin.magic.cdc.cluster.WalWireProtocol.{WalWireAck, WalWireFrames}
import cn.xuyinyin.magic.cdc.model.CompressedPushBatch

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.serialization.{ByteBufferSerializer, SerializationExtension, SerializerWithStringManifest}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8

final class CdcBinaryWireSerializerSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private val system = ActorSystem(
    "cdc-binary-wire-spec",
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
  )

  override protected def afterAll(): Unit = {
    system.terminate()
    ()
  }

  test("PushCompressedBatch resolves to CdcBinaryWireSerializer instead of Jackson CBOR and round-trips via direct ByteBuffer") {
    val ext = SerializationExtension(system)
    val msg = TablePushProtocol.PushCompressedBatch(
      CompressedPushBatch("sub-orders-06", "deflated-binary-frame".getBytes(UTF_8), Some("00-abc-def-01"))
    )

    val ser = ext.findSerializerFor(msg)
    ser shouldBe a[CdcBinaryWireSerializer]
    ser.identifier shouldBe CdcBinaryWireSerializer.SerializerId

    val bbSer = ser.asInstanceOf[SerializerWithStringManifest with ByteBufferSerializer]
    val manifest = bbSer.manifest(msg)
    manifest shouldBe CdcBinaryWireSerializer.ManifestPushBatch

    val direct = ByteBuffer.allocateDirect(512)
    bbSer.toBinary(msg, direct)
    direct.flip()
    val decoded = bbSer.fromBinary(direct, manifest).asInstanceOf[TablePushProtocol.PushCompressedBatch]

    decoded.batch.subscriptionId shouldBe "sub-orders-06"
    decoded.batch.traceparent shouldBe Some("00-abc-def-01")
    new String(decoded.batch.compressedBytes, UTF_8) shouldBe "deflated-binary-frame"
  }

  test("GapHit, GapMiss, WalWireFrames, and WalWireAck round-trip cleanly across ByteBuffer and Array[Byte]") {
    val ext = SerializationExtension(system)
    val cases: Vector[AnyRef] = Vector(
      GapHit("sub-1", Array[Byte](1, 2, 3, 4, 5), empty = false),
      GapHit("sub-2", Array.emptyByteArray, empty = true),
      GapMiss("sub-3", evictedFloorSeq = 987654321L),
      WalWireFrames(epoch = 7L, prevSeq = 499L, prevEpoch = 6L, firstSeq = 500L, lastSeq = 512L, frameCount = 13, rawBytes = Array[Byte](9, 8, 7)),
      WalWireAck(replicaId = "capture-1", epoch = 7L, matchedSeq = 512L, success = true),
      WalWireAck(replicaId = "capture-2", epoch = 7L, matchedSeq = 499L, success = false, conflictEpoch = 6L, conflictSeq = 500L)
    )

    cases.foreach { original =>
      val ser = ext.findSerializerFor(original).asInstanceOf[CdcBinaryWireSerializer]
      val m   = ser.manifest(original)

      // Array[Byte] path
      val bytes = ser.toBinary(original)
      val fromArr = ser.fromBinary(bytes, m)

      // Direct ByteBuffer path
      val direct = ByteBuffer.allocateDirect(bytes.length + 16)
      ser.toBinary(original, direct)
      direct.flip()
      val fromDirect = ser.fromBinary(direct, m)

      (original, fromArr, fromDirect) match {
        case (a: GapHit, b: GapHit, c: GapHit) =>
          b.subscriptionId shouldBe a.subscriptionId
          b.empty shouldBe a.empty
          b.compressedGroups shouldEqual a.compressedGroups
          c.compressedGroups shouldEqual a.compressedGroups
        case (a: WalWireFrames, b: WalWireFrames, c: WalWireFrames) =>
          b.epoch shouldBe a.epoch
          b.prevSeq shouldBe a.prevSeq
          b.lastSeq shouldBe a.lastSeq
          b.frameCount shouldBe a.frameCount
          b.rawBytes shouldEqual a.rawBytes
          c.rawBytes shouldEqual a.rawBytes
        case _ =>
          fromArr shouldBe original
          fromDirect shouldBe original
      }
    }
  }
}
