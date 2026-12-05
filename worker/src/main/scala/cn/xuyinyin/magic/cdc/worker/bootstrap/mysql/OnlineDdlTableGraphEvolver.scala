package cn.xuyinyin.magic.cdc.worker.bootstrap.mysql

import cn.xuyinyin.magic.cdc.model.CdcCapturedBatch
import cn.xuyinyin.magic.cdc.schema.{
  CdcSchemaEvolution,
  CdcSchemaEvolutionExecutor,
  CdcTableSchema,
  SchemaEvolutionAudit,
  SchemaEvolutionPolicy,
  SchemaEvolutionResult
}
import cn.xuyinyin.magic.cdc.spi.TargetSchemaEvolver

import org.apache.pekko.Done
import spray.json._

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{ExecutionContext, Future}

final class CdcSchemaEvolutionException(val reasons: Vector[String])
    extends IllegalStateException("online DDL schema evolution rejected: " + reasons.mkString("; "))

/**
 * Streaming schema-evolution seam invoked by TableCdcGraph before each sink commit.
 * Default NoOp preserves existing strict-schema behavior when online DDL is not opted in.
 */
trait TableGraphSchemaEvolver extends TargetSchemaEvolver

object TableGraphSchemaEvolver {
  val NoOp: TableGraphSchemaEvolver = new TableGraphSchemaEvolver {
    override def ensureSchema(
        subscriptionId: String,
        batch: CdcCapturedBatch
      )(implicit ec: ExecutionContext): Future[Done] =
      Future.successful(Done)
  }
}

/**
 * Fail-closed online DDL evolver for materialized TableCdcGraph streams.
 *
 * Detects schema transitions between the graph's active sealed schema and the latest
 * captured schema, plans lossless online ALTER TABLE DDL, executes it idempotently on
 * the target, and fails closed (pausing the table graph) on any incompatible change.
 */
final class OnlineDdlTableGraphEvolver(
    captureId: String,
    targetTable: String,
    initialSchema: CdcTableSchema,
    resolveLatestSchema: () => Option[CdcTableSchema],
    executor: CdcSchemaEvolutionExecutor,
    policy: SchemaEvolutionPolicy = SchemaEvolutionPolicy(),
    mysqlDialect: Boolean = true,
    onEvolved: (CdcTableSchema, CdcTableSchema, SchemaEvolutionAudit) => Unit = (_, _, _) => (),
    resolveSchemaById: String => Option[CdcTableSchema] = _ => None)
    extends TableGraphSchemaEvolver {

  private val activeSchema = new AtomicReference[CdcTableSchema](initialSchema)

  def currentSchema: CdcTableSchema = activeSchema.get()

  override def ensureSchema(
      subscriptionId: String,
      batch: CdcCapturedBatch
    )(implicit ec: ExecutionContext): Future[Done] = Future {
    val batchSchemaOpt = scala.util
      .Try(
        batch.cursor.upperBound.parseJson.asJsObject.fields
          .get("schemaFingerprint")
          .collect { case JsString(id) => id })
      .toOption
      .flatten
      .flatMap(resolveSchemaById)
      .orElse(resolveLatestSchema())

    batchSchemaOpt match {
      case None => Done
      case Some(latest) =>
        val current = activeSchema.get()
        if (latest.schemaId == current.schemaId) Done
        else {
          CdcSchemaEvolution.plan(targetTable, current, latest, policy, mysqlDialect) match {
            case SchemaEvolutionResult.NoChange(_) =>
              activeSchema.set(latest)
              Done
            case SchemaEvolutionResult.EvolutionPlanned(plan) =>
              val audit = executor.applyPlan(captureId, plan)
              activeSchema.set(latest)
              onEvolved(current, latest, audit)
              Done
            case SchemaEvolutionResult.EvolutionRejected(reasons) =>
              throw new CdcSchemaEvolutionException(reasons)
          }
        }
    }
  }
}
