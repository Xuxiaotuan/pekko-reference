package cn.xuyinyin.magic.cdc.capture.api

import cn.xuyinyin.magic.cdc.capture.api.CdcTopologyJsonProtocol._
import cn.xuyinyin.magic.cdc.cluster.TablePushProtocol
import cn.xuyinyin.magic.cdc.config.{CdcPlatformException, CdcPlatformSettings}
import cn.xuyinyin.magic.cdc.control.{CdcClusterTelemetryStore, CdcTaskStore}

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import org.apache.pekko.util.Timeout
import spray.json._

import scala.concurrent.duration._
import scala.concurrent.{ExecutionContext, Future, blocking}
import scala.util.control.NonFatal

/**
 * Layer-2 per-table closed-loop DAG & non-waking cross-pod `InspectActor` detail builder
 * (`/api/v1/cdc-tasks/{id}/actor-detail`), extracted from [[CdcTopologyInspector]].
 */
final private[api] class CdcActorDetailInspector(
    settings: CdcPlatformSettings,
    store: CdcTaskStore,
    telemetryStore: CdcClusterTelemetryStore,
    captureMaxBytes: Map[String, Long],
    shardingSystemOpt: Option[ActorSystem[_]],
    systemNameFn: () => String,
    numberOfShardsFn: () => Int,
    blockingEc: ExecutionContext
  )(implicit ec: ExecutionContext) {

  private def blockingFuture[A](thunk: => A): Future[A] =
    Future(blocking(thunk))(blockingEc)

  private def readCaptureSubscriptionAndJournalMeta(
      taskId: String): (Option[CaptureSubMetaDto], JournalMetaDto) = {
    val conn = store.open()
    try {
      def nonEmptyOpt(v: String): Option[String] = Option(v).filter(_.nonEmpty)

      val subOpt: Option[CaptureSubMetaDto] = {
        val st =
          conn.prepareStatement("""SELECT state, desired_state, capture_readiness, owner_attempt, capture_owner_epoch,
                                  |       capture_lease_id, b_offset, high_offset, f_offset, k_offset, updated_at
                                  |FROM pekko_cdc_capture_subscription_v1 WHERE task_id = ?""".stripMargin)
        try {
          st.setString(1, taskId)
          val rs = st.executeQuery()
          try {
            if (rs.next()) {
              Some(
                CaptureSubMetaDto(
                  state = nonEmptyOpt(rs.getString("state")),
                  desiredState = nonEmptyOpt(rs.getString("desired_state")),
                  captureReadiness = nonEmptyOpt(rs.getString("capture_readiness")),
                  ownerAttempt = nonEmptyOpt(rs.getString("owner_attempt")),
                  captureOwnerEpoch = Option(rs.getObject("capture_owner_epoch")).map(_.toString.toLong),
                  captureLeaseId = nonEmptyOpt(rs.getString("capture_lease_id")),
                  bOffset = nonEmptyOpt(rs.getString("b_offset")),
                  highOffset = nonEmptyOpt(rs.getString("high_offset")),
                  fOffset = nonEmptyOpt(rs.getString("f_offset")),
                  kOffset = nonEmptyOpt(rs.getString("k_offset")),
                  updatedAt = rs.getLong("updated_at")
                )
              )
            } else None
          } finally rs.close()
        } catch {
          case NonFatal(_) => None
        } finally st.close()
      }

      val persistenceId = s"bootstrap-v1-$taskId"
      val journalMeta: JournalMetaDto = {
        var eventCount = 0L
        var maxSeqNr   = 0L
        try {
          val jst = conn.prepareStatement(
            "SELECT COUNT(*) AS cnt, COALESCE(MAX(sequence_number), 0) AS max_seq FROM event_journal WHERE persistence_id = ?")
          try {
            jst.setString(1, persistenceId)
            val jrs = jst.executeQuery()
            try {
              if (jrs.next()) {
                eventCount = jrs.getLong("cnt")
                maxSeqNr = jrs.getLong("max_seq")
              }
            } finally jrs.close()
          } finally jst.close()
        } catch {
          case NonFatal(_) => ()
        }
        JournalMetaDto(
          persistenceId = persistenceId,
          journalPlugin = "jdbc-journal (pekko-persistence-jdbc)",
          snapshotPlugin = "jdbc-snapshot-store",
          persistedEventsCount = eventCount,
          maxSequenceNr = maxSeqNr
        )
      }

      (subOpt, journalMeta)
    } finally conn.close()
  }

  def taskActorDetailJson(taskId: String): Future[JsObject] = {
    val baseF = blockingFuture {
      val task                  = store.get(taskId).getOrElse(throw new CdcPlatformException("NOT_FOUND"))
      val now                   = System.currentTimeMillis()
      val sum                   = telemetryStore.aggregate(now, captureMaxBytes, store.counts)
      val (subOpt, journalMeta) = readCaptureSubscriptionAndJournalMeta(taskId)
      (task, now, sum, subOpt, journalMeta)
    }

    baseF.flatMap { case (t, now, summary, subOpt, journalMeta) =>
      val shards       = numberOfShardsFn()
      val sysName      = systemNameFn()
      val shardId      = math.abs(t.taskId.hashCode % shards)
      val capShardId   = math.abs(t.captureId.hashCode % shards)
      val workerNodes  = summary.nodes.filter(_.role == "worker")
      val captureNodes = summary.nodes.filter(_.role == "capture")
      val ledgerByCap  = summary.captureLedgers.map(l => l.captureId -> l).toMap
      val capById      = settings.captures.map(c => c.id -> c).toMap

      val ownerWorkerOpt = workerNodes.find(_.activeEntityIds.contains(t.taskId))
      val isHot          = ownerWorkerOpt.isDefined

      val activeCapOpt = ledgerByCap
        .get(t.captureId)
        .flatMap(_.incarnation)
        .flatMap(inc => captureNodes.find(_.incarnation == inc))
        .orElse(captureNodes.find(_.activeEntities > 0))
        .orElse(captureNodes.headOption)

      val headSeq  = ledgerByCap.get(t.captureId).map(_.nextSeq).getOrElse(0L)
      val ackFloor = summary.consumerFloors.getOrElse(t.taskId, 0L)
      val seqLag   = if (ackFloor > 0L && headSeq > ackFloor) headSeq - ackFloor else 0L

      val liveInspectF: Future[Option[TablePushProtocol.ActorInspectionReply]] =
        if (isHot && shardingSystemOpt.isDefined) {
          val sys                          = shardingSystemOpt.get
          implicit val askTimeout: Timeout = Timeout(1200.millis)
          try {
            ClusterSharding(sys)
              .entityRefFor(TablePushProtocol.TypeKey, t.taskId)
              .ask(TablePushProtocol.InspectActor(_))
              .map(Some(_))
              .recover { case NonFatal(_) => None }
          } catch {
            case NonFatal(_) => Future.successful(None)
          }
        } else Future.successful(None)

      liveInspectF.map { liveOpt =>
        val capCfgOpt = capById.get(t.captureId)
        val srcEndpoint = capCfgOpt
          .map(c => s"${c.source.host}:${c.source.port}/${c.source.database}")
          .getOrElse(t.captureId)
        val sharedLogUri = capCfgOpt
          .map(c => s"${c.targetHost}:${c.targetPort}/${c.targetDatabase}#pekko_capture_log")
          .getOrElse("pekko_capture_log")
        val targetLabel = t.targetId
          .flatMap(tid => settings.targets.find(_.id == tid).map(ep => s"${ep.id} (${ep.dialect})"))
          .getOrElse("default (mysql)")
        val resolvedAddr = ownerWorkerOpt.map(_.address).getOrElse("sharded")

        val liveActorDto: Option[LiveActorDetailDto] = liveOpt.map { r =>
          val idleMs = math.max(0L, now - r.lastActivityAtMs)
          val passivateRemMs =
            if (r.passivateIdleAfterMs > 0L) math.max(0L, r.passivateIdleAfterMs - idleMs) else 0L
          LiveActorDetailDto(
            actorPath = r.actorPath,
            actorUid = r.actorUid,
            behaviorState = r.behaviorState,
            dispatcherId = r.dispatcherId,
            createdAtMs = r.createdAtMs,
            uptimeMs = math.max(0L, now - r.createdAtMs),
            lastActivityAtMs = r.lastActivityAtMs,
            idleForMs = idleMs,
            passivateIdleAfterMs = r.passivateIdleAfterMs,
            passivateRemainingMs = passivateRemMs,
            messagesProcessed = r.messagesProcessed,
            arteryPushBatches = r.arteryPushBatches,
            arteryCompressedBytes = r.arteryCompressedBytes,
            pushedGroupsOffered = r.pushedGroupsOffered,
            batchesCommitted = r.batchesCommitted,
            groupsCommitted = r.groupsCommitted,
            coalescedJournalSaves = r.coalescedJournalSaves,
            lastBatchSeq = r.lastBatchSeq,
            lastCursorBound = r.lastCursorBound,
            lastCommitDurationMs = r.lastCommitDurationMs,
            lastCommitAtMs = r.lastCommitAtMs,
            retryAttempt = r.retryAttempt,
            maxTransientRetries = r.maxTransientRetries,
            lastDiagnostic = r.lastDiagnostic,
            childActors = r.childActors,
            lastTraceparent = r.lastTraceparent
          )
        }

        val response = TaskActorDetailResponseDto(
          observedAt = now,
          taskId = t.taskId,
          table = t.table,
          targetTable = t.targetTable,
          generation = t.generation,
          phase = t.phase,
          sharding = ActorShardingDetailDto(
            systemName = sysName,
            entityTypeKey = TablePushProtocol.TypeKey.name,
            shardId = shardId,
            numberOfShards = shards,
            residency = if (isHot) "HOT_IN_HEAP" else "COLD_PASSIVATED",
            workerNode = ownerWorkerOpt.map(_.nodeId),
            workerAddress = ownerWorkerOpt.map(_.address),
            actorPath = s"pekko://$sysName@$resolvedAddr/system/sharding/pekko-cdc-table/$shardId/${t.taskId}",
            captureId = t.captureId,
            captureShardId = capShardId,
            captureNode = activeCapOpt.map(_.nodeId),
            captureAddress = activeCapOpt.map(_.address),
            sourceEndpoint = srcEndpoint,
            sharedLogUri = sharedLogUri,
            targetEndpoint = targetLabel
          ),
          liveActor = liveActorDto,
          captureSubscription = subOpt,
          watermarks = TaskWatermarksDto(
            consumerAckSeq = ackFloor,
            captureHeadSeq = headSeq,
            seqLag = seqLag,
            journalRevision = t.journalRevision,
            hasInitEvidence = t.initializationEvidence.nonEmpty,
            retryCount = t.retryCount,
            failureCode = t.failureCode,
            failureDetail = t.failureDetail
          ),
          journal = journalMeta
        )

        response.toJson.asJsObject
      }
    }
  }
}
