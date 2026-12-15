package cn.xuyinyin.magic.cdc.sharedlog.wal

import cn.xuyinyin.magic.cdc.cluster.WalWireProtocol.{WalWireAck, WalWireFrames}
import cn.xuyinyin.magic.cdc.journal.MonotonicRevisionFence
import cn.xuyinyin.magic.cdc.model.CborSerializable
import cn.xuyinyin.magic.cdc.spi.{ConsumerFloorAck, SharedLogFrame}

import org.apache.pekko.actor.typed.{ActorRef, Behavior}
import org.apache.pekko.actor.typed.receptionist.ServiceKey
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.SourceRef
import org.apache.pekko.stream.scaladsl.{Sink, Source, StreamRefs}
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.Future
import scala.util.{Failure, Success}

/**
 * Pekko-native 3-replica Epoch Quorum (`2/3`) WAL Replication Actor (RFC-001 Track C2).
 *
 * Protocol guarantees:
 *   1. **Epoch Fencing**: Only the active Leader at monotonic `epoch = E` accepts `LeaderAppend`;
 *      followers reject any frame batch carrying `wire.epoch < localEpoch`.
 *   2. **Majority Quorum (`quorumSize = floor(N/2) + 1`, default 2 of 3)**: A batch commits and
 *      advances `commitSeq` as soon as the Leader + `quorumSize - 1` followers durably append it,
 *      tolerating 1 downed Capture pod with zero data loss and zero write stall.
 *   3. **Raft Log Matching Dirty-Tail Truncation**: If a returning former Leader holds an uncommitted
 *      frame at `seq` with an older epoch, it executes `store.truncateFrom(prevSeq + 1)` cleanly.
 *   4. **Backpressured `StreamRefs` Catch-Up**: A lagging follower requests a `SourceRef[ByteString]`
 *      from the Leader to stream missing WAL frames with native Artery TCP backpressure.
 */
object PekkoWalReplicationActor {

  sealed trait Command extends CborSerializable

  final case class BecomeLeader(
      epoch: Long,
      followers: Vector[ActorRef[Command]],
      effectiveQuorumSize: Int = 0)
      extends Command
  final case class BecomeFollower(epoch: Long, leader: ActorRef[Command]) extends Command

  def serviceKey(captureId: String): ServiceKey[Command] =
    ServiceKey[Command](s"pekko-cdc-wal-replica-$captureId")

  final case class LeaderAppend(
      frames: Vector[SharedLogFrame],
      replyTo: ActorRef[QuorumCommitResult])
      extends Command

  final case class ReplicateBatch(
      wire: WalWireFrames,
      replyTo: ActorRef[WalWireAck])
      extends Command

  final case class CommitAdvance(
      epoch: Long,
      leaderCommitSeq: Long)
      extends Command

  final case class RequestCatchUpStream(
      followerId: String,
      afterSeq: Long,
      replyTo: ActorRef[CatchUpStreamOffer])
      extends Command

  final case class CatchUpStreamOffer(
      epoch: Long,
      fromSeq: Long,
      sourceRef: SourceRef[ByteString],
      leaderCommitSeq: Long = 0L,
      prevEpoch: Long = 0L)
      extends CborSerializable

  final case class AdvanceConsumerFloor(
      consumerId: String,
      subscriptionId: String,
      floorSeq: Long,
      journalRevision: Long,
      replyTo: ActorRef[ConsumerFloorAck])
      extends Command

  final case class GetReplicaStatus(replyTo: ActorRef[ReplicaStatus]) extends Command

  final case class QuorumCommitResult(
      committed: Boolean,
      epoch: Long,
      commitSeq: Long,
      acksReceived: Int,
      error: Option[String] = None)
      extends CborSerializable

  final case class ReplicaStatus(
      replicaId: String,
      role: String,
      epoch: Long,
      lastSeq: Long,
      commitSeq: Long)
      extends CborSerializable

  private final case class FollowerAckWrapped(targetSeq: Long, ack: WalWireAck) extends Command
  private final case class CatchUpCompleted(
      result: Either[String, Long],
      offerEpoch: Long,
      leaderCommitSeq: Long,
      replyTo: ActorRef[ReplicaStatus])
      extends Command

  final case class ApplyCatchUpStream(
      offer: CatchUpStreamOffer,
      replyTo: ActorRef[ReplicaStatus])
      extends Command

  def apply(
      replicaId: String,
      store: PekkoWalSegmentStore,
      quorumSize: Int = 2,
      initialEpoch: Long = 1L,
      fence: MonotonicRevisionFence = new MonotonicRevisionFence): Behavior[Command] =
    Behaviors.setup { ctx =>
      require(quorumSize >= 1, "quorumSize must be >= 1")
      implicit val sys = ctx.system

      var role: String                         = "FOLLOWER"
      var currentEpoch: Long                   = math.max(initialEpoch, store.lastEpoch)
      var commitSeq: Long                      = store.persistedCommitSeq
      var matchedEpoch: Long                   = 0L
      var matchedSeq: Long                     = 0L
      var followers: Vector[ActorRef[Command]] = Vector.empty
      var activeQuorumSize: Int                = quorumSize

      def stepDownToEpoch(newEpoch: Long): Unit = {
        currentEpoch = newEpoch
        role = "FOLLOWER"
        followers = Vector.empty
        matchedEpoch = 0L
        matchedSeq = 0L
      }

      final class PendingQuorum(
          val epoch: Long,
          val targetSeq: Long,
          val replyTo: ActorRef[QuorumCommitResult],
          var acks: Int = 1, // Leader itself counts as 1 durable copy
          var completed: Boolean = false)

      val pendingQuorums = mutable.LinkedHashMap.empty[Long, PendingQuorum]

      val ackAdapter = ctx.messageAdapter[WalWireAck] { ack =>
        FollowerAckWrapped(ack.matchedSeq, ack)
      }

      def completeQuorum(pq: PendingQuorum): Unit =
        if (!pq.completed) {
          pq.completed = true
          if (pq.targetSeq > commitSeq) {
            commitSeq = pq.targetSeq
            store.persistCommitSeq(commitSeq)
            followers.foreach(_ ! CommitAdvance(currentEpoch, commitSeq))
          }
          pq.replyTo ! QuorumCommitResult(committed = true, pq.epoch, commitSeq, pq.acks)
        }

      Behaviors.receiveMessage {
        case BecomeLeader(epoch, newFollowers, overrideQuorum) =>
          require(epoch >= currentEpoch, s"cannot regress epoch: $epoch < $currentEpoch")
          role = "LEADER"
          currentEpoch = epoch
          followers = newFollowers
          activeQuorumSize = if (overrideQuorum > 0) overrideQuorum else quorumSize
          matchedEpoch = epoch
          matchedSeq = store.lastSeq
          Behaviors.same

        case BecomeFollower(epoch, _) =>
          if (epoch >= currentEpoch) {
            stepDownToEpoch(epoch)
          }
          Behaviors.same

        case GetReplicaStatus(replyTo) =>
          replyTo ! ReplicaStatus(replicaId, role, currentEpoch, store.lastSeq, commitSeq)
          Behaviors.same

        case AdvanceConsumerFloor(consumerId, _, floorSeq, journalRevision, replyTo) =>
          replyTo ! fence.advance(consumerId, floorSeq, journalRevision)
          Behaviors.same

        case LeaderAppend(frames, replyTo) =>
          if (role != "LEADER") {
            replyTo ! QuorumCommitResult(
              committed = false,
              currentEpoch,
              commitSeq,
              acksReceived = 0,
              error = Some(s"replica $replicaId is $role, not LEADER")
            )
            Behaviors.same
          } else if (frames.isEmpty) {
            replyTo ! QuorumCommitResult(committed = true, currentEpoch, commitSeq, acksReceived = activeQuorumSize)
            Behaviors.same
          } else if (activeQuorumSize > followers.size + 1) {
            replyTo ! QuorumCommitResult(
              committed = false,
              currentEpoch,
              commitSeq,
              acksReceived = 0,
              error = Some(
                s"insufficient WAL replicas for strict quorum: available=${followers.size + 1} < required=$activeQuorumSize"
              )
            )
            Behaviors.same
          } else {
            val prevSeq   = store.lastSeq
            val prevEpoch = if (prevSeq == 0L) 0L else store.epochAt(prevSeq).getOrElse(currentEpoch)
            val stamped   = frames.map(_.copy(epoch = currentEpoch))
            val encoded   = store.appendBatch(stamped)
            val totalLen  = encoded.iterator.map(_.length).sum
            val rawBatch  = new Array[Byte](totalLen)
            var pos       = 0
            encoded.foreach { arr =>
              System.arraycopy(arr, 0, rawBatch, pos, arr.length)
              pos += arr.length
            }

            val wire = WalWireFrames(
              epoch = currentEpoch,
              prevSeq = prevSeq,
              prevEpoch = prevEpoch,
              firstSeq = stamped.head.seq,
              lastSeq = stamped.last.seq,
              frameCount = stamped.size,
              rawBytes = rawBatch,
              leaderCommitSeq = commitSeq
            )

            val pq = new PendingQuorum(currentEpoch, wire.lastSeq, replyTo)
            if (activeQuorumSize <= 1) {
              completeQuorum(pq)
            } else {
              pendingQuorums.put(wire.lastSeq, pq)
              followers.foreach(_ ! ReplicateBatch(wire, ackAdapter))
            }
            Behaviors.same
          }

        case FollowerAckWrapped(targetSeq, ack) =>
          if (ack.success && ack.epoch == currentEpoch) {
            pendingQuorums.get(targetSeq).foreach { pq =>
              pq.acks += 1
              if (pq.acks >= activeQuorumSize) {
                completeQuorum(pq)
                pendingQuorums.remove(targetSeq)
              }
            }
          }
          Behaviors.same

        case CommitAdvance(epoch, leaderCommitSeq) =>
          if (epoch > currentEpoch) {
            stepDownToEpoch(epoch)
          }
          // Raft Figure 2 invariant: committedSeq <= min(leaderCommitSeq, matchedSeq),
          // where matchedSeq is verified against the active Leader of `currentEpoch`.
          // A lagging or partitioned former Leader with an uncommitted dirty tail has
          // matchedEpoch != currentEpoch and MUST NOT commit unverified local frames.
          if (epoch == currentEpoch && matchedEpoch == currentEpoch) {
            val boundedCommit = math.min(leaderCommitSeq, math.min(matchedSeq, store.lastSeq))
            if (boundedCommit > commitSeq) {
              commitSeq = boundedCommit
              store.persistCommitSeq(commitSeq)
            }
          }
          Behaviors.same

        case ReplicateBatch(wire, replyTo) =>
          if (wire.epoch < currentEpoch) {
            replyTo ! WalWireAck(
              replicaId = replicaId,
              epoch = currentEpoch,
              matchedSeq = store.lastSeq,
              success = false,
              conflictEpoch = currentEpoch,
              conflictSeq = store.lastSeq
            )
            Behaviors.same
          } else {
            if (wire.epoch > currentEpoch) {
              stepDownToEpoch(wire.epoch)
            }

            val localLast = store.lastSeq
            if (wire.prevSeq > localLast) {
              // Lagging follower: ask Leader to initiate a StreamRefs catch-up stream
              replyTo ! WalWireAck(
                replicaId = replicaId,
                epoch = currentEpoch,
                matchedSeq = localLast,
                success = false,
                conflictEpoch = store.lastEpoch,
                conflictSeq = localLast
              )
              Behaviors.same
            } else {
              // Raft Log Matching check: if follower has uncommitted dirty tail beyond prevSeq OR
              // epoch mismatch at prevSeq, truncate cleanly before applying Leader's authoritative frames!
              val prevMatches =
                wire.prevSeq == 0L || store.epochAt(wire.prevSeq).contains(wire.prevEpoch)

              if (!prevMatches) {
                // Truncate at prevSeq itself and report new floor so Leader streams exact suffix
                store.truncateFrom(wire.prevSeq)
                commitSeq = math.min(commitSeq, store.persistedCommitSeq)
                matchedSeq = math.min(matchedSeq, store.lastSeq)
                replyTo ! WalWireAck(
                  replicaId = replicaId,
                  epoch = currentEpoch,
                  matchedSeq = store.lastSeq,
                  success = false,
                  conflictEpoch = store.lastEpoch,
                  conflictSeq = store.lastSeq
                )
                Behaviors.same
              } else {
                if (localLast > wire.prevSeq) {
                  store.truncateFrom(wire.prevSeq + 1L)
                  commitSeq = math.min(commitSeq, store.persistedCommitSeq)
                }
                val decoded = PekkoWalFrameCodec.decodeBatchBytes(wire.rawBytes)
                store.appendBatch(decoded)
                matchedEpoch = currentEpoch
                matchedSeq = store.lastSeq
                // Strictly separate replicatedSeq (store.lastSeq) from committedSeq:
                // a follower only advances commitSeq up to min(leaderCommitSeq, matchedSeq).
                val boundedCommit = math.min(wire.leaderCommitSeq, matchedSeq)
                if (boundedCommit > commitSeq) {
                  commitSeq = boundedCommit
                  store.persistCommitSeq(commitSeq)
                }
                replyTo ! WalWireAck(
                  replicaId = replicaId,
                  epoch = currentEpoch,
                  matchedSeq = store.lastSeq,
                  success = true
                )
                Behaviors.same
              }
            }
          }

        case RequestCatchUpStream(_, afterSeq, replyTo) =>
          val missing   = store.readRawFramesAfter(afterSeq, maxFrames = 100000)
          val chunks    = missing.grouped(128).map(batch => ByteString.fromArrayUnsafe(PekkoWalFrameCodec.encodeBatchBytes(batch))).toVector
          val sourceRef = Source(chunks).runWith(StreamRefs.sourceRef())
          val prevEpoch = if (afterSeq == 0L) 0L else store.epochAt(afterSeq).getOrElse(currentEpoch)
          replyTo ! CatchUpStreamOffer(
            currentEpoch,
            fromSeq = afterSeq + 1L,
            sourceRef,
            leaderCommitSeq = commitSeq,
            prevEpoch = prevEpoch)
          Behaviors.same

        case ApplyCatchUpStream(offer, replyTo) =>
          if (offer.epoch < currentEpoch) {
            replyTo ! ReplicaStatus(replicaId, role, currentEpoch, store.lastSeq, commitSeq)
            Behaviors.same
          } else {
            if (offer.epoch > currentEpoch) {
              stepDownToEpoch(offer.epoch)
            }
            val prefixOk =
              offer.fromSeq <= 1L ||
                offer.prevEpoch == 0L ||
                store.epochAt(offer.fromSeq - 1L).contains(offer.prevEpoch)
            if (!prefixOk) {
              replyTo ! ReplicaStatus(replicaId, role, currentEpoch, store.lastSeq, commitSeq)
              Behaviors.same
            } else {
              val doneFut: Future[Long] = offer.sourceRef.source.runWith(
                Sink.fold(store.lastSeq) { (_, chunk) =>
                  val frames = PekkoWalFrameCodec.decodeBatchBytes(chunk.toArrayUnsafe())
                  if (frames.nonEmpty) {
                    val first = frames.head.seq
                    if (store.lastSeq >= first) {
                      store.truncateFrom(first)
                    }
                    store.appendBatch(frames)
                  }
                  store.lastSeq
                }
              )
              ctx.pipeToSelf(doneFut) {
                case Success(seq) => CatchUpCompleted(Right(seq), offer.epoch, offer.leaderCommitSeq, replyTo)
                case Failure(err) => CatchUpCompleted(Left(err.getMessage), offer.epoch, offer.leaderCommitSeq, replyTo)
              }
              Behaviors.same
            }
          }

        case CatchUpCompleted(Right(replicatedSeq), offerEpoch, leaderCommitSeq, replyTo) =>
          commitSeq = math.min(commitSeq, store.persistedCommitSeq)
          if (offerEpoch == currentEpoch) {
            matchedEpoch = currentEpoch
            matchedSeq = math.min(replicatedSeq, store.lastSeq)
            val boundedCommit = math.min(leaderCommitSeq, matchedSeq)
            if (boundedCommit > commitSeq) {
              commitSeq = boundedCommit
              store.persistCommitSeq(commitSeq)
            }
          }
          replyTo ! ReplicaStatus(replicaId, role, currentEpoch, store.lastSeq, commitSeq)
          Behaviors.same

        case CatchUpCompleted(Left(_), _, _, replyTo) =>
          replyTo ! ReplicaStatus(replicaId, role, currentEpoch, store.lastSeq, commitSeq)
          Behaviors.same
      }
    }
}
