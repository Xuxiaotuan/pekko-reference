package cn.xuyinyin.magic.cdc.worker.kernel

/**
 * Runs graph construction under a bounded per-pod permit.
 *
 * Construction is the JDBC-heavy part of activation (`discoverSecondaryUniqueKeys`,
 * `CdcSchemaEvolutionExecutor.initialize`, journal/consumer registration). The guard releases the
 * permit on both success and failure so a rejected table cannot permanently shrink the budget.
 */
private[kernel] final class GraphActivationGuard(admission: InFlightAdmission) {

  def build[A](body: => A): A = {
    admission.acquire()
    try body
    finally admission.release()
  }

  private[kernel] def inFlight: Int = admission.inFlight
}
