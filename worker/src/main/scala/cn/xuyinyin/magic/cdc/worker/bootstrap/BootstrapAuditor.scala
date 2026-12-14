package cn.xuyinyin.magic.cdc.worker.bootstrap

import cn.xuyinyin.magic.cdc.journal.BootstrapProgress
import cn.xuyinyin.magic.cdc.model.MySQLCdcGroup
import cn.xuyinyin.magic.cdc.sharedlog.store.{CaptureFence, CaptureSubscription}

import spray.json._

/**
 * Cryptographic baseline and bounded-delta auditor for [[BootstrapRunner]].
 *
 * Verifies four end-to-end invariants before certifying a table subscription as `STREAMING`:
 *   1. **Window Seal Integrity (`verifyWindow`)**: Confirms both `LOW` and `HIGH` fences are durably
 *      covered in `L`, hashes every `RAW` spool page against its sealed manifest, and recomputes the
 *      `groupRoot` Merkle chain across `(LOW, HIGH]`.
 *   2. **Contiguous Range Coverage (`verifyCompletedWindow`)**: Proves completed primary-key windows
 *      have zero ordinal gaps, zero key-range gaps/overlaps, and intact target page digests.
 *   3. **Bounded `(B, F]` Right-Overwrite Proof (`auditAll` / `BootstrapStepAudit`)**: Verifies every
 *      mutation group in `(B, F]` has been durably applied to target `T` (`pekko_sync_cdc_group_ledger`).
 *   4. **Streaming Retention Continuity**: Confirms `L` still retains the Journal's `deltaAfter` cursor.
 */
final private[bootstrap] class BootstrapAuditor(runner: BootstrapRunner) {
  import runner.{
    activationFence,
    boundDefinition,
    id,
    limits,
    log,
    logStore,
    retentionConsumer,
    spool,
    target,
    windowContext
  }

  private def schemaId: String = runner.source.codec.schemaId

  private def canonical(v: JsValue): String = MySQLCdcGroup.canonical(v)

  private def number(spec: String, name: String): String =
    spec.parseJson.asJsObject.fields(name).asInstanceOf[JsString].value

  private def lower(spec: String): Option[String] =
    spec.parseJson.asJsObject.fields("lower") match {
      case JsNull      => None
      case JsString(v) => Some(v)
      case _           => throw new IllegalArgumentException("invalid window lower")
    }

  def verifyWindow(w: String, m: String): Unit = {
    val manifest = m.parseJson.asJsObject.fields
    require(manifest("spec") == spool.spec(w).parseJson, "sealed window spec changed")
    val proof = manifest("proof").asJsObject.fields
    val lo    = logStore.fence(w + "_L").get
    val hi    = logStore.fence(w + "_H").get
    require(
      lo.covered && hi.covered && lo.subscriptionId == id && hi.subscriptionId == id &&
        lo.context == windowContext(w) && hi.context == windowContext(w),
      "sealed window fence proof missing")
    require(
      proof("LOW") == lo.point.get.json.parseJson && proof("HIGH") == hi.point.get.json.parseJson &&
        proof("lowSequence") == JsNumber(lo.sequence.get) && proof("highSequence") == JsNumber(hi.sequence.get),
      "sealed window fence proof changed")
    val raw = proof("rawPages").asInstanceOf[JsArray].elements
    require(raw.size == spool.pageCount(w, "RAW"), "sealed input pages missing")
    raw.zipWithIndex.foreach { case (h, i) =>
      require(
        h == JsString(MySQLCdcGroup.hash(canonical(JsArray(spool.page(w, "RAW", i))))),
        "sealed input page proof changed")
    }
    var after = lo.sequence.get
    var root  = ""
    var count = 0L
    var more  = true
    while (more) {
      val rows = logStore.readThroughForConsumer(id, after, hi.id, limits.groupBatch, retentionConsumer)
      more = rows.nonEmpty
      rows.foreach { r => root = MySQLCdcGroup.hash(root + r.group.canonicalJson); count += 1; after = r.sequence }
    }
    require(proof("groupRoot") == JsString(root) && proof("groups") == JsNumber(count), "sealed input L proof changed")
  }

  private def verifyCompletedWindow(
      i: Long,
      w: String,
      parent: String,
      expected: String,
      ordinal: Long,
      root: String,
      bound: Option[String]): String = {
    require(i == ordinal && parent == root, "bootstrap completed index has gaps")
    val spec = spool.spec(w)
    require(lower(spec) == bound, "bootstrap completed ranges have gaps/overlaps")
    val manifest = spool.manifest(w).get
    verifyWindow(w, manifest)
    val digest = MySQLCdcGroup.hash(parent + "|" + i + "|" + w + "|" + MySQLCdcGroup.hash(manifest))
    require(expected == digest, "bootstrap completion root corrupted")
    val pages = manifest.parseJson.asJsObject.fields("pages").asInstanceOf[JsArray].elements.size
    (0 until math.max(1, pages)).foreach { p =>
      target.verifyPage(w, p, manifest, if (pages == 0) Vector.empty else spool.verifyFinal(w, p, manifest))
    }
    number(spec, "upper")
  }

  private def activationProof(root: String, ordinal: Long, sub: CaptureSubscription, f: CaptureFence): String =
    canonical(
      JsObject(
        "version"       -> JsNumber(1),
        "bootstrap"     -> JsString(id),
        "definition"    -> JsString(MySQLCdcGroup.hash(boundDefinition)),
        "baselineRoot"  -> JsString(root),
        "windows"       -> JsNumber(ordinal),
        "B"             -> sub.b.get.json.parseJson,
        "F"             -> f.point.get.json.parseJson,
        "fenceSequence" -> JsNumber(f.sequence.get),
        "schema"        -> JsString(schemaId)))

  def auditAll(s: BootstrapProgress): String = {
    var ordinal               = 0L
    var root                  = ""
    var bound: Option[String] = None
    if (limits.fastSnapshot) {
      ordinal = s.index
      root = s.completionRoot
      bound = s.upper
    } else {
      var done = false
      while (!done) {
        val rows = spool.completed(ordinal - 1, 128)
        done = rows.isEmpty
        rows.foreach { case (i, w, parent, expected) =>
          val upper = verifyCompletedWindow(i, w, parent, expected, ordinal, root, bound)
          root = expected
          bound = Some(upper)
          ordinal += 1
        }
      }
      require(
        ordinal == s.index && root == s.completionRoot && bound == s.upper,
        "bootstrap baseline coverage proof incomplete")
    }
    val sub   = logStore.subscription(id).get
    val f     = activationFence(s.fence, sub)
    var after = sub.bSequence.get
    var more  = f.id != id + "_B"
    while (more) {
      val entries = logStore.readThroughForConsumer(id, after, f.id, limits.groupBatch, retentionConsumer)
      more = entries.nonEmpty
      if (entries.nonEmpty) {
        val b = log.readBatch(id, after, entries.size, "source", s.executionId, 0, Some(retentionConsumer)).get
        b.rows.foreach(g => target.verifyGroup(g, b.cursor.upperBound))
        after = entries.last.sequence
      }
    }
    activationProof(root, ordinal, sub, f)
  }

  def newStepAudit(accepted: BootstrapProgress): BootstrapStepAudit = new BootstrapStepAudit(accepted)

  final class BootstrapStepAudit(val accepted: BootstrapProgress) {
    private var ordinal               = if (limits.fastSnapshot) accepted.index else 0L
    private var root                  = if (limits.fastSnapshot) accepted.completionRoot else ""
    private var bound: Option[String] = if (limits.fastSnapshot) accepted.upper else None
    private var baseline              = !limits.fastSnapshot
    private val sub                   = logStore.subscription(id).get
    private val f                     = activationFence(accepted.fence, sub)
    private var after                 = sub.bSequence.get
    private var finite                = true
    private var proof: Option[String] = None

    /** Advances exactly one completed window or one group batch; never blocks on a table-wide loop in one step. */
    def advance(): Option[String] = {
      if (baseline) {
        val rows = spool.completed(ordinal - 1, 1)
        if (rows.nonEmpty) {
          val (i, w, parent, expected) = rows.head
          val upper                    = verifyCompletedWindow(i, w, parent, expected, ordinal, root, bound)
          root = expected
          bound = Some(upper)
          ordinal += 1
        } else {
          require(
            ordinal == accepted.index && root == accepted.completionRoot && bound == accepted.upper,
            "bootstrap baseline coverage proof incomplete")
          baseline = false
        }
        None
      } else if (finite) {
        val entries =
          if (f.id == id + "_B") Vector.empty
          else logStore.readThroughForConsumer(id, after, f.id, limits.groupBatch, retentionConsumer)
        if (entries.nonEmpty) {
          val b = log.readBatch(id, after, entries.size, "source", accepted.executionId, 0, Some(retentionConsumer)).get
          b.rows.foreach(g => target.verifyGroup(g, b.cursor.upperBound))
          after = entries.last.sequence
          None
        } else {
          val p = activationProof(root, ordinal, sub, f)
          proof = Some(p)
          finite = false
          after = f.sequence.get
          if (accepted.phase == "STREAMING") {
            require(target.activation.contains(p), "durable STREAMING has no target activation proof")
            if (after == accepted.deltaAfter) proof else None
          } else proof
        }
      } else if (accepted.phase == "STREAMING") {
        val entries = logStore
          .readForConsumer(id, after, limits.groupBatch, retentionConsumer)
          .takeWhile(_.sequence <= accepted.deltaAfter)
        if (entries.nonEmpty) {
          val b = log.readBatch(id, after, entries.size, "source", accepted.executionId, 0, Some(retentionConsumer)).get
          b.rows.foreach(g => target.verifyGroup(g, b.cursor.upperBound))
          after = entries.last.sequence
          if (after == accepted.deltaAfter) proof else None
        } else {
          require(after == accepted.deltaAfter, "streaming Journal cursor is not retained in L")
          proof
        }
      } else proof
    }
  }
}
