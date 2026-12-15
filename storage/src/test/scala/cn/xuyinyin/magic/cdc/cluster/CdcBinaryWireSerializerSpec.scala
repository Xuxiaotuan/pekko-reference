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

import java.nio.{ByteBuffer, ByteOrder}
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
      WalWireFrames(
        epoch = 7L,
        prevSeq = 499L,
        prevEpoch = 6L,
        firstSeq = 500L,
        lastSeq = 512L,
        frameCount = 13,
        rawBytes = Array[Byte](9, 8, 7),
        leaderCommitSeq = 495L),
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
          b.leaderCommitSeq shouldBe a.leaderCommitSeq
          c.leaderCommitSeq shouldBe a.leaderCommitSeq
          b.frameCount shouldBe a.frameCount
          b.rawBytes shouldEqual a.rawBytes
          c.rawBytes shouldEqual a.rawBytes
        case _ =>
          fromArr shouldBe original
          fromDirect shouldBe original
      }
    }
  }

  test("Artery LITTLE_ENDIAN ByteBuffer and Array[Byte] BIG_ENDIAN interop never misreads lengths") {
    val ext = SerializationExtension(system)
    val msg = TablePushProtocol.PushCompressedBatch(
      CompressedPushBatch("sub-artery-le", "payload-12345".getBytes(UTF_8), Some("00-le-test-01"))
    )
    val ser = ext.findSerializerFor(msg).asInstanceOf[CdcBinaryWireSerializer]
    val m   = ser.manifest(msg)

    // Case 1: serialized to Array[Byte] (ShardingSerializer) and read from a LITTLE_ENDIAN ByteBuffer (Artery)
    val bytes = ser.toBinary(msg)
    val leBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val d1    = ser.fromBinary(leBuf, m).asInstanceOf[TablePushProtocol.PushCompressedBatch]
    d1.batch.subscriptionId shouldBe "sub-artery-le"
    leBuf.order() shouldBe ByteOrder.LITTLE_ENDIAN

    // Case 2: serialized into a LITTLE_ENDIAN direct ByteBuffer (Artery) and read via Array[Byte]
    val leDirect = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
    ser.toBinary(msg, leDirect)
    leDirect.order() shouldBe ByteOrder.LITTLE_ENDIAN
    leDirect.flip()
    val arr = new Array[Byte](leDirect.remaining())
    leDirect.get(arr)
    val d2 = ser.fromBinary(arr, m).asInstanceOf[TablePushProtocol.PushCompressedBatch]
    d2.batch.subscriptionId shouldBe "sub-artery-le"
    new String(d2.batch.compressedBytes, UTF_8) shouldBe "payload-12345"
  }

  test("CapturePayloadCodec V2 deduplicates uniform batch headers (raw & deflated) and preserves canonicalJson reuse") {
    import cn.xuyinyin.magic.cdc.model._
    import cn.xuyinyin.magic.cdc.sharedlog.codec.CapturePayloadCodec
    import spray.json._

    val smallUniform = (1 to 3).toVector.map { i =>
      PushedCaptureGroup("sub-u", "orders", "sch-1", i.toLong, i.toLong - 1L, s"""{"id":$i}""", prebound = true, Some("tp-1"))
    }
    val packedSmall = CapturePayloadCodec.packPushBatch(smallUniform)
    packedSmall(0) shouldBe 0.toByte // Small batch skips Deflate
    CapturePayloadCodec.unpackPushBatch(packedSmall) shouldBe smallUniform

    val largeUniform = (1 to 64).toVector.map { i =>
      PushedCaptureGroup("sub-u", "orders", "sch-1", i.toLong, i.toLong - 1L, s"""{"id":$i,"pad":"${"x" * 64}"}""", prebound = true, Some("tp-1"))
    }
    val packedLarge = CapturePayloadCodec.packPushBatch(largeUniform)
    packedLarge(0) shouldBe 1.toByte // Large batch uses Deflate
    CapturePayloadCodec.unpackPushBatch(packedLarge) shouldBe largeUniform

    val mixed = Vector(
      PushedCaptureGroup("sub-a", "t1", "s1", 1L, 0L, """{"id":1}""", prebound = true, None),
      PushedCaptureGroup("sub-b", "t2", "s2", 2L, 0L, """{"id":2}""", prebound = false, Some("tp-2"))
    )
    CapturePayloadCodec.unpackPushBatch(CapturePayloadCodec.packPushBatch(mixed)) shouldBe mixed

    // Verify parsePreboundCanonical reuses exact canonical JSON string without re-encoding
    val proto = MySQLCdcGroupProtocol("sub-u", "gen-1", "uuid-1")
    val env = MySQLCdcEnvelope(
      version = 1,
      op = CdcOperation.Create,
      key = JsObject("id" -> JsNumber(7)),
      before = None,
      after = Some(JsObject("id" -> JsNumber(7), "v" -> JsString("ok"))),
      source = MySQLCdcSourcePosition("c1", "shop", "orders", snapshot = false, Some("bin.001"), Some(100L), Some(0), Some(1700000000L))
    )
    val orig = MySQLCdcGroup(MySQLCdcGroup.id(proto, env), Vector("single.c" -> env))
    val canonical = orig.canonicalJson
    val parsed = MySQLCdcGroup.parsePreboundCanonical(canonical, proto)
    (parsed.canonicalJson eq canonical) shouldBe true
    parsed.canonicalJson shouldBe CdcFastJson.encodeCanonicalGroup(parsed.groupId, parsed.members)
  }

  test("legacy WF (v1, without leaderCommitSeq) wire bytes decode cleanly alongside WF2 (v2)") {
    val ext = SerializationExtension(system)
    val payload = Array.tabulate[Byte](284)(i => (i % 127).toByte)
    val wfV2 = WalWireFrames(
      epoch = 4L,
      prevSeq = 10L,
      prevEpoch = 3L,
      firstSeq = 11L,
      lastSeq = 12L,
      frameCount = 2,
      rawBytes = payload,
      leaderCommitSeq = 9L)
    val ser = ext.findSerializerFor(wfV2).asInstanceOf[CdcBinaryWireSerializer]

    // Current writer emits WF2 manifest
    ser.manifest(wfV2) shouldBe CdcBinaryWireSerializer.ManifestWalFramesV2

    // Encode exact legacy v1 WF wire format: 5 Longs + 1 Int + length-prefixed payload (NO leaderCommitSeq)
    val v1Size = 8 * 5 + 4 + 4 + payload.length
    val v1Buf  = ByteBuffer.allocate(v1Size).order(ByteOrder.BIG_ENDIAN)
    v1Buf.putLong(4L)
    v1Buf.putLong(10L)
    v1Buf.putLong(3L)
    v1Buf.putLong(11L)
    v1Buf.putLong(12L)
    v1Buf.putInt(2)
    v1Buf.putInt(payload.length)
    v1Buf.put(payload)
    val v1Bytes = v1Buf.array()

    // Decode v1 via Array[Byte]
    val fromArr = ser.fromBinary(v1Bytes, CdcBinaryWireSerializer.ManifestWalFrames).asInstanceOf[WalWireFrames]
    fromArr.epoch shouldBe 4L
    fromArr.prevSeq shouldBe 10L
    fromArr.prevEpoch shouldBe 3L
    fromArr.firstSeq shouldBe 11L
    fromArr.lastSeq shouldBe 12L
    fromArr.frameCount shouldBe 2
    fromArr.leaderCommitSeq shouldBe 0L
    fromArr.rawBytes shouldEqual payload

    // Decode v1 via Direct ByteBuffer
    val direct = ByteBuffer.allocateDirect(v1Bytes.length)
    direct.put(v1Bytes)
    direct.flip()
    val fromDirect = ser.fromBinary(direct, CdcBinaryWireSerializer.ManifestWalFrames).asInstanceOf[WalWireFrames]
    fromDirect.frameCount shouldBe 2
    fromDirect.leaderCommitSeq shouldBe 0L
    fromDirect.rawBytes shouldEqual payload
  }
}
