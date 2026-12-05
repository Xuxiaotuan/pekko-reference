package cn.xuyinyin.magic.cdc.worker.stream

import cn.xuyinyin.magic.cdc.model.CborSerializable

/** Explicit lifecycle phase of one sharded table entity. */
sealed trait TablePhase extends CborSerializable

object TablePhase {
  case object Idle         extends TablePhase
  case object Initializing extends TablePhase
  case object CatchingUp   extends TablePhase
  case object Streaming    extends TablePhase
  case object Paused       extends TablePhase
  case object Stopping     extends TablePhase
}
