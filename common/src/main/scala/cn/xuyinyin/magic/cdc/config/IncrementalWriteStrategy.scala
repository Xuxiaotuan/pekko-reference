package cn.xuyinyin.magic.cdc.config

import com.typesafe.config.Config

/** Exactly one concurrency mechanism per table. Snapshot parallelism is independent. */
sealed trait IncrementalWriteStrategy {
  def mode: String
  def parallelism: Int
  final def lanes: Int   = if (mode == "sub-span") parallelism else 1
  final def buckets: Int = if (mode == "bucketed") parallelism else 1
  def pipelineWindow: Int = math.min(4, lanes)
}

object IncrementalWriteStrategy {
  case object Serial extends IncrementalWriteStrategy {
    val mode        = "serial"
    val parallelism = 1
  }
  final case class SubSpan(parallelism: Int, windowOverride: Option[Int] = None) extends IncrementalWriteStrategy {
    require(parallelism >= 2 && parallelism <= 16, "sub-span parallelism must be in [2, 16]")
    windowOverride.foreach(w => require(w >= 1 && w <= 8, "sub-span pipeline-window must be in [1, 8]"))
    val mode = "sub-span"
    override def pipelineWindow: Int = windowOverride.getOrElse(math.min(4, parallelism))
  }
  final case class Bucketed(parallelism: Int) extends IncrementalWriteStrategy {
    require(parallelism >= 2 && parallelism <= 16, "bucketed parallelism must be in [2, 16]")
    val mode = "bucketed"
  }

  def effective(requested: IncrementalWriteStrategy, dialect: String, hasSecondaryUniqueKeys: Boolean): IncrementalWriteStrategy =
    requested match {
      case _: Bucketed if dialect != "mysql" || hasSecondaryUniqueKeys => Serial
      case other => other
    }

  private[config] def load(c: Config): IncrementalWriteStrategy = {
    val hasLanes = c.hasPath("sub-span-parallelism")
    val hasBuckets = c.hasPath("apply-parallelism")
    if (c.hasPath("write-strategy")) {
      require(!hasLanes && !hasBuckets, "write-strategy cannot be combined with legacy parallelism keys")
      val strategy  = c.getConfig("write-strategy")
      val n         = strategy.getInt("parallelism")
      val windowOpt = if (strategy.hasPath("pipeline-window")) Some(strategy.getInt("pipeline-window")) else None
      strategy.getString("mode") match {
        case "serial" if n == 1 && windowOpt.forall(_ == 1) => Serial
        case "sub-span"                                     => SubSpan(n, windowOpt)
        case "bucketed" if windowOpt.forall(_ == 1)         => Bucketed(n)
        case _ =>
          throw new IllegalArgumentException(
            "invalid write-strategy: use serial/1, sub-span/2..16 (optional pipeline-window 1..8) or bucketed/2..16")
      }
    } else {
      val lanes = if (hasLanes) c.getInt("sub-span-parallelism") else 4
      val buckets = if (hasBuckets) c.getInt("apply-parallelism") else 1
      require(lanes >= 1 && lanes <= 16 && buckets >= 1 && buckets <= 16, "legacy parallelism must be in [1, 16]")
      require(!(hasLanes && lanes > 1 && buckets > 1), "conflicting legacy parallelism keys; select one write-strategy")
      val selected = if (lanes > 1) SubSpan(lanes) else if (buckets > 1) Bucketed(buckets) else Serial
      if (hasLanes || hasBuckets)
        org.slf4j.LoggerFactory.getLogger(getClass).warn(
          s"Deprecated write parallelism keys: effective mode=${selected.mode} parallelism=${selected.parallelism}; migrate to write-strategy")
      selected
    }
  }
}
