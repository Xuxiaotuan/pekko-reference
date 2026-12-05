package cn.xuyinyin.magic.cdc.model

/**
 * Strongly-typed Algebraic Data Types (ADTs) for persistent task lifecycle states,
 * eliminating stringly-typed comparisons across control-plane, journal, and worker reconcilers.
 */
object CdcLifecycleTypes {

  sealed trait DesiredState {
    def wire: String
  }
  object DesiredState {
    case object Running  extends DesiredState { val wire = "RUNNING"  }
    case object Paused   extends DesiredState { val wire = "PAUSED"   }
    case object Canceled extends DesiredState { val wire = "CANCELED" }

    def fromWire(raw: String): Option[DesiredState] = Option(raw).map(_.trim.toUpperCase).collect {
      case "RUNNING"  => Running
      case "PAUSED"   => Paused
      case "CANCELED" => Canceled
    }
  }

  sealed trait TaskPhase {
    def wire: String
  }
  object TaskPhase {
    case object Queued    extends TaskPhase { val wire = "QUEUED"    }
    case object Scanning  extends TaskPhase { val wire = "SCANNING"  }
    case object Replaying extends TaskPhase { val wire = "REPLAYING" }
    case object Streaming extends TaskPhase { val wire = "STREAMING" }
    case object Paused    extends TaskPhase { val wire = "PAUSED"    }
    case object Canceled  extends TaskPhase { val wire = "CANCELED"  }

    def fromWire(raw: String): Option[TaskPhase] = Option(raw).map(_.trim.toUpperCase).collect {
      case "QUEUED"    => Queued
      case "SCANNING"  => Scanning
      case "REPLAYING" => Replaying
      case "STREAMING" => Streaming
      case "PAUSED"    => Paused
      case "CANCELED"  => Canceled
    }
  }

  sealed trait CaptureReadiness {
    def wire: String
  }
  object CaptureReadiness {
    case object Ready                    extends CaptureReadiness { val wire = "CAPTURE_READY"   }
    case object Stopped                  extends CaptureReadiness { val wire = "CAPTURE_STOPPED" }
    final case class Other(wire: String) extends CaptureReadiness

    def fromWire(raw: String): CaptureReadiness = Option(raw).map(_.trim.toUpperCase) match {
      case Some("CAPTURE_READY")   => Ready
      case Some("CAPTURE_STOPPED") => Stopped
      case Some(other)             => Other(other)
      case None                    => Other("UNKNOWN")
    }
  }

  sealed trait BatchLifecycleAction {
    def wire: String
  }
  object BatchLifecycleAction {
    case object Resume extends BatchLifecycleAction { val wire = "resume" }
    case object Pause  extends BatchLifecycleAction { val wire = "pause"  }
    case object Cancel extends BatchLifecycleAction { val wire = "cancel" }

    def parse(raw: String): Option[BatchLifecycleAction] = Option(raw).map(_.trim.toLowerCase).collect {
      case "resume" => Resume
      case "pause"  => Pause
      case "cancel" => Cancel
    }
  }
}
