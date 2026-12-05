package cn.xuyinyin.magic.cdc.worker

/** Application module for bounded table-graph execution. */
object WorkerMain {
  def main(args: Array[String]): Unit =
    CdcRuntime.main(args)
}
