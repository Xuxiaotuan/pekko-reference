package cn.xuyinyin.magic.cdc.sink.iceberg

import cn.xuyinyin.magic.cdc.model.CdcDomainAliases.{CdcEnvelope, CdcGroup, CdcGroupProtocol, CdcSourcePosition}
import cn.xuyinyin.magic.cdc.model.{
  AlreadyCommitted,
  CdcCaptureCursor,
  CdcCapturedBatch,
  CdcExecutionException,
  CdcOperation,
  Committed,
  ExecutionFailure
}
import org.apache.iceberg.HasTableOperations
import org.apache.iceberg.data.{IcebergGenerics, Record}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import spray.json._

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}
import scala.jdk.CollectionConverters._

final class StandardIcebergV2ApplyEngineSpec extends AnyWordSpec with Matchers {

  implicit private val ec: ExecutionContext = ExecutionContext.global
  private val proto = CdcGroupProtocol("std-ice-sub-1", "gen-1", "88888888-8888-8888-8888-888888888888")

  private val typedColumns: Vector[IcebergColumnDef] = Vector(
    IcebergColumnDef("id", IcebergColumnType.LongType, nullable = false),
    IcebergColumnDef("note", IcebergColumnType.StringType, nullable = true),
    IcebergColumnDef("amount", IcebergColumnType.DoubleType, nullable = true),
    IcebergColumnDef("active", IcebergColumnType.BooleanType, nullable = true)
  )

  private def rowObj(id: Long, note: Option[String], amount: Option[Double], active: Option[Boolean]): JsObject =
    JsObject(
      "id"     -> JsNumber(id),
      "note"   -> note.map(JsString(_)).getOrElse(JsNull),
      "amount" -> amount.map(JsNumber(_)).getOrElse(JsNull),
      "active" -> active.map(JsBoolean(_)).getOrElse(JsNull)
    )

  private def mkGroup(
      pos: Long,
      op: CdcOperation,
      id: Long,
      before: Option[JsObject],
      after: Option[JsObject]): String = {
    val env = CdcEnvelope(
      1,
      op,
      JsObject("id" -> JsNumber(id)),
      before,
      after,
      CdcSourcePosition("mysql-1", "lake", "orders_v2", snapshot = false, Some("bin.1"), Some(pos), Some(0), None)
    )
    CdcGroup(CdcGroup.id(proto, env), Vector(s"single.${op.code}" -> env)).canonicalJson
  }

  private def deleteRecursively(root: Path): Unit =
    if (Files.exists(root)) {
      val stream = Files.walk(root)
      try {
        stream
          .sorted(Comparator.reverseOrder())
          .iterator()
          .asScala
          .foreach(Files.deleteIfExists)
      } finally stream.close()
    }

  private def recordMap(records: Vector[Record]): Map[Long, (Option[String], Option[Double], Option[Boolean])] =
    records.map { rec =>
      val id     = rec.getField("id").asInstanceOf[java.lang.Long].longValue()
      val note   = Option(rec.getField("note")).map(_.asInstanceOf[String])
      val amount = Option(rec.getField("amount")).map(_.asInstanceOf[java.lang.Double].doubleValue())
      val active = Option(rec.getField("active")).map(_.asInstanceOf[java.lang.Boolean].booleanValue())
      id -> (note, amount, active)
    }.toMap

  "StandardIcebergV2ApplyEngine (Official Apache Iceberg v2)" should {

    "handle INSERT (with SQL NULL and empty string), UPDATE, DELETE, and PK-migration with real Iceberg v2 metadata and Avro manifests" in {
      val root = Files.createTempDirectory("pekko-cdc-std-iceberg-v2-crud-")
      try {
        val cfg = StandardIcebergV2Config(
          tableRootDir = root,
          tableName = "orders_v2",
          columns = typedColumns,
          primaryKeyColumns = Vector("id")
        )
        val engine = new StandardIcebergV2ApplyEngine(cfg, Some(proto))

        // Batch 0: INSERT 3 rows including real SQL NULL and empty string ""
        val r1Initial = rowObj(1L, None, Some(10.5), Some(true))
        val r2Initial = rowObj(2L, Some(""), Some(20.25), Some(false))
        val r3Initial = rowObj(3L, Some("migrate-me"), Some(30.0), Some(true))

        val b0 = CdcCapturedBatch(
          "source-1",
          "orders_v2",
          0L,
          "std-b0",
          CdcCaptureCursor("L", """{"sequence":3}""", """{"sequence":3}"""),
          Vector(
            mkGroup(1L, CdcOperation.Create, 1L, None, Some(r1Initial)),
            mkGroup(2L, CdcOperation.Create, 2L, None, Some(r2Initial)),
            mkGroup(3L, CdcOperation.Create, 3L, None, Some(r3Initial))
          )
        )

        Await.result(engine.commit("std-ice-sub-1", "exec-1", b0), 10.seconds) shouldBe a[Committed]

        val afterB0 = recordMap(engine.readLiveRecords())
        afterB0 shouldBe Map(
          1L -> (None, Some(10.5), Some(true)),
          2L -> (Some(""), Some(20.25), Some(false)),
          3L -> (Some("migrate-me"), Some(30.0), Some(true))
        )

        // Batch 1: UPDATE row 1, DELETE row 2, PK-migration (DELETE 3 + CREATE 30), and CREATE row 4 with ""
        val r1Updated  = rowObj(1L, Some("updated"), Some(15.75), Some(false))
        val r30Created = rowObj(30L, None, None, Some(true))
        val r4Created  = rowObj(4L, Some(""), Some(40.5), Some(false))

        val b1 = CdcCapturedBatch(
          "source-1",
          "orders_v2",
          1L,
          "std-b1",
          CdcCaptureCursor("L", """{"sequence":8}""", """{"sequence":8}"""),
          Vector(
            mkGroup(4L, CdcOperation.Update, 1L, Some(r1Initial), Some(r1Updated)),
            mkGroup(5L, CdcOperation.Delete, 2L, Some(r2Initial), None),
            mkGroup(6L, CdcOperation.Delete, 3L, Some(r3Initial), None),
            mkGroup(7L, CdcOperation.Create, 30L, None, Some(r30Created)),
            mkGroup(8L, CdcOperation.Create, 4L, None, Some(r4Created))
          )
        )

        Await.result(engine.commit("std-ice-sub-1", "exec-1", b1), 10.seconds) shouldBe a[Committed]

        // Verify via official IcebergGenerics.read(table)
        val table = engine.currentTable()
        table.asInstanceOf[HasTableOperations].operations().current().formatVersion() shouldBe 2
        table.schema().identifierFieldIds().asScala.map(_.intValue()) shouldBe Set(1)
        table.schema().findField("id").fieldId() shouldBe 1
        table.schema().findField("id").isRequired shouldBe true
        table.schema().findField("note").fieldId() shouldBe 2
        table.schema().findField("note").isOptional shouldBe true
        table.schema().findField("amount").fieldId() shouldBe 3
        table.schema().findField("active").fieldId() shouldBe 4

        val directIter = IcebergGenerics.read(table).build()
        val directRows =
          try directIter.asScala.toVector
          finally directIter.close()

        recordMap(directRows) shouldBe Map(
          1L  -> (Some("updated"), Some(15.75), Some(false)),
          4L  -> (Some(""), Some(40.5), Some(false)),
          30L -> (None, None, Some(true))
        )

        // Verify real Iceberg v2 metadata artifacts exist on disk
        val metadataFiles = Files.list(root.resolve("metadata")).iterator().asScala.map(_.getFileName.toString).toVector
        metadataFiles.exists(f => f.startsWith("v") && f.endsWith(".metadata.json")) shouldBe true
        metadataFiles.exists(f => f.startsWith("snap-") && f.endsWith(".avro")) shouldBe true
        metadataFiles.exists(f => f.endsWith("-m0.avro")) shouldBe true

        val latestMetaName = metadataFiles.filter(_.endsWith(".metadata.json")).max
        val latestMetaJson = Files.readString(root.resolve("metadata").resolve(latestMetaName), StandardCharsets.UTF_8)
        latestMetaJson.parseJson.asJsObject.fields("format-version") shouldBe JsNumber(2)

        // Verify snapshot summaries carry pekko.cdc.group_ids
        val snaps = engine.snapshots()
        snaps.size shouldBe 2
        snaps.foreach { snap =>
          snap.summary().containsKey(StandardIcebergV2ApplyEngine.SummaryGroupIds) shouldBe true
          snap.summary().containsKey(StandardIcebergV2ApplyEngine.SummaryGroupIdsSha256) shouldBe true
        }
      } finally deleteRecursively(root)
    }

    "deduplicate CommitUnknown replays with zero new snapshots, zero new files, and detect payload conflicts" in {
      val root = Files.createTempDirectory("pekko-cdc-std-iceberg-v2-replay-")
      try {
        val cfg = StandardIcebergV2Config(
          tableRootDir = root,
          tableName = "orders_v2",
          columns = typedColumns,
          primaryKeyColumns = Vector("id")
        )
        val engine = new StandardIcebergV2ApplyEngine(cfg, Some(proto))

        val r1 = rowObj(101L, Some("alpha"), Some(99.5), Some(true))
        val r2 = rowObj(102L, None, Some(50.0), Some(false))
        val batch0 = CdcCapturedBatch(
          "source-1",
          "orders_v2",
          0L,
          "replay-b0",
          CdcCaptureCursor("L", """{"sequence":2}""", """{"sequence":2}"""),
          Vector(
            mkGroup(1L, CdcOperation.Create, 101L, None, Some(r1)),
            mkGroup(2L, CdcOperation.Create, 102L, None, Some(r2))
          )
        )

        Await.result(engine.commit("std-ice-sub-1", "exec-1", batch0), 10.seconds) shouldBe a[Committed]

        val snapsBefore    = engine.snapshots().map(_.snapshotId())
        val dataFilesBefore = Files.list(root.resolve("data")).iterator().asScala.map(_.getFileName.toString).toSet

        // Same-instance CommitUnknown replay
        Await.result(engine.commit("std-ice-sub-1", "exec-1", batch0), 10.seconds) shouldBe an[AlreadyCommitted]
        engine.snapshots().map(_.snapshotId()) shouldBe snapsBefore
        Files.list(root.resolve("data")).iterator().asScala.map(_.getFileName.toString).toSet shouldBe dataFilesBefore

        // Restarted-instance CommitUnknown replay (reloads existing Iceberg HadoopTables from disk)
        val restarted = new StandardIcebergV2ApplyEngine(cfg, Some(proto))
        Await.result(restarted.commit("std-ice-sub-1", "exec-1", batch0), 10.seconds) shouldBe an[AlreadyCommitted]
        restarted.snapshots().map(_.snapshotId()) shouldBe snapsBefore
        Files.list(root.resolve("data")).iterator().asScala.map(_.getFileName.toString).toSet shouldBe dataFilesBefore
        recordMap(restarted.readLiveRecords()) shouldBe Map(
          101L -> (Some("alpha"), Some(99.5), Some(true)),
          102L -> (None, Some(50.0), Some(false))
        )

        // Tampered batch cursor with same groupId must fail with ProtocolConflict
        val conflictingBatch = batch0.copy(cursor = CdcCaptureCursor("L", """{"sequence":999}""", """{"sequence":999}"""))
        val ex = intercept[CdcExecutionException] {
          Await.result(restarted.commit("std-ice-sub-1", "exec-1", conflictingBatch), 10.seconds)
        }
        ex.failure.code shouldBe ExecutionFailure.ProtocolConflict
      } finally deleteRecursively(root)
    }

    "be directly readable by external DuckDB iceberg_scan and PyArrow with real SQL NULLs, native types, and field_ids" in {
      val probe = new ProcessBuilder(
        "python3",
        "-c",
        "import duckdb, pyarrow.parquet; con = duckdb.connect(); con.execute('LOAD iceberg')"
      ).redirectErrorStream(true).start()
      val probeExit = probe.waitFor()
      if (probeExit != 0) {
        cancel("python3 with duckdb (iceberg extension) and pyarrow not available in this environment")
      }

      val root = Files.createTempDirectory("pekko-cdc-std-iceberg-v2-interop-")
      try {
        val cfg = StandardIcebergV2Config(
          tableRootDir = root,
          tableName = "orders_interop",
          columns = typedColumns,
          primaryKeyColumns = Vector("id")
        )
        val engine = new StandardIcebergV2ApplyEngine(cfg, Some(proto))

        val r1Init = rowObj(1L, None, Some(10.5), Some(true))
        val r2Init = rowObj(2L, Some(""), Some(20.25), Some(false))
        val r3Init = rowObj(3L, Some("to-delete"), Some(30.0), Some(true))

        val b0 = CdcCapturedBatch(
          "source-1",
          "orders_interop",
          0L,
          "interop-b0",
          CdcCaptureCursor("L", """{"sequence":3}""", """{"sequence":3}"""),
          Vector(
            mkGroup(1L, CdcOperation.Create, 1L, None, Some(r1Init)),
            mkGroup(2L, CdcOperation.Create, 2L, None, Some(r2Init)),
            mkGroup(3L, CdcOperation.Create, 3L, None, Some(r3Init))
          )
        )
        Await.result(engine.commit("std-ice-sub-1", "exec-1", b0), 10.seconds) shouldBe a[Committed]

        // Step A: Verify DuckDB iceberg_scan directly reads Snapshot 1 (pure INSERT data file)
        val tableDirJson = JsString(root.toAbsolutePath.normalize().toString).compactPrint
        val snap1Script =
          s"""import json, duckdb
             |table_dir = $tableDirJson
             |con = duckdb.connect()
             |con.execute("LOAD iceberg;")
             |rows = con.execute(
             |    "SELECT id, note, amount, active FROM iceberg_scan(?, allow_moved_paths=true) ORDER BY id",
             |    [table_dir]
             |).fetchall()
             |expected = [(1, None, 10.5, True), (2, "", 20.25, False), (3, "to-delete", 30.0, True)]
             |assert rows == expected, f"Snapshot 1 mismatch: {rows} != {expected}"
             |print("SNAP1_OK", json.dumps(rows))
             |""".stripMargin
        val snap1Proc   = new ProcessBuilder("python3", "-c", snap1Script).redirectErrorStream(true).start()
        val snap1Output = new String(snap1Proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
        withClue(s"DuckDB Snapshot 1 check failed:\n$snap1Output\n") {
          snap1Proc.waitFor() shouldBe 0
          snap1Output should include("SNAP1_OK")
        }

        // Step B: Commit UPDATE + DELETE + INSERT (emits real Iceberg v2 Equality-Delete file + Data file)
        val r1Upd = rowObj(1L, Some("updated-v2"), Some(15.75), Some(false))
        val r4New = rowObj(4L, None, Some(44.5), Some(true))
        val b1 = CdcCapturedBatch(
          "source-1",
          "orders_interop",
          1L,
          "interop-b1",
          CdcCaptureCursor("L", """{"sequence":6}""", """{"sequence":6}"""),
          Vector(
            mkGroup(4L, CdcOperation.Update, 1L, Some(r1Init), Some(r1Upd)),
            mkGroup(5L, CdcOperation.Delete, 3L, Some(r3Init), None),
            mkGroup(6L, CdcOperation.Create, 4L, None, Some(r4New))
          )
        )
        Await.result(engine.commit("std-ice-sub-1", "exec-1", b1), 10.seconds) shouldBe a[Committed]

        // Official Apache Iceberg Java reader applies Equality Deletes directly
        recordMap(engine.readLiveRecords()) shouldBe Map(
          1L -> (Some("updated-v2"), Some(15.75), Some(false)),
          2L -> (Some(""), Some(20.25), Some(false)),
          4L -> (None, Some(44.5), Some(true))
        )

        // Verify PyArrow on Data + Equality-Delete Parquet files AND DuckDB iceberg_snapshots + iceberg_metadata
        val snap2Script =
          s"""import glob, json, duckdb, pyarrow.parquet as pq
             |table_dir = $tableDirJson
             |con = duckdb.connect()
             |con.execute("LOAD iceberg;")
             |snaps = con.execute("SELECT sequence_number, snapshot_id FROM iceberg_snapshots(?)", [table_dir]).fetchall()
             |assert len(snaps) == 2, f"Expected 2 snapshots, got {snaps}"
             |meta = con.execute("SELECT content, file_path, record_count FROM iceberg_metadata(?)", [table_dir]).fetchall()
             |contents = sorted([row[0] for row in meta])
             |assert ("DATA" in contents or "EXISTING" in contents) and "EQUALITY_DELETES" in contents, f"Expected DATA/EXISTING + EQUALITY_DELETES, got {meta}"
             |
             |data_files = sorted(glob.glob(f"{table_dir}/data/data-*.parquet"))
             |eq_files = sorted(glob.glob(f"{table_dir}/data/eq-del-*.parquet"))
             |assert len(data_files) == 2, f"Expected 2 data files, got {data_files}"
             |assert len(eq_files) == 1, f"Expected 1 equality delete file, got {eq_files}"
             |sentinel = "\\x00__PEKKO_CDC_NULL__\\x00"
             |null_found = False
             |empty_found = False
             |for df in data_files:
             |    pf = pq.ParquetFile(df)
             |    schema = pf.schema_arrow
             |    field_ids = [f.metadata[b"PARQUET:field_id"].decode() for f in schema]
             |    assert field_ids == ["1", "2", "3", "4"], f"Unexpected Data Parquet field_ids: {field_ids}"
             |    types = [str(f.type) for f in schema]
             |    assert types == ["int64", "string", "double", "bool"], f"Unexpected Arrow types: {types}"
             |    tbl = pq.read_table(df)
             |    note_col = tbl.column("note")
             |    for val in note_col.to_pylist():
             |        assert val != sentinel, "Found forbidden legacy null sentinel!"
             |        if val is None:
             |            null_found = True
             |        elif val == "":
             |            empty_found = True
             |assert null_found, "Expected real SQL NULL in Parquet data files"
             |assert empty_found, "Expected real empty string '' in Parquet data files"
             |
             |eq_pf = pq.ParquetFile(eq_files[0])
             |eq_schema = eq_pf.schema_arrow
             |assert [f.metadata[b"PARQUET:field_id"].decode() for f in eq_schema] == ["1"]
             |assert [str(f.type) for f in eq_schema] == ["int64"]
             |eq_ids = sorted(pq.read_table(eq_files[0]).column("id").to_pylist())
             |assert eq_ids == [1, 3], f"Expected equality delete ids [1, 3], got {eq_ids}"
             |
             |eq_scan_supported = True
             |try:
             |    rows = con.execute(
             |        "SELECT id, note, amount, active FROM iceberg_scan(?, allow_moved_paths=true) ORDER BY id",
             |        [table_dir]
             |    ).fetchall()
             |    expected_rows = [(1, "updated-v2", 15.75, False), (2, "", 20.25, False), (4, None, 44.5, True)]
             |    assert rows == expected_rows, f"DuckDB eq-delete scan mismatch: {rows} != {expected_rows}"
             |except duckdb.BinderException as e:
             |    # DuckDB 1.2.1 iceberg extension does not yet support Equality-Delete merge-on-read (only Position Deletes)
             |    assert "file_path" in str(e), f"Unexpected DuckDB BinderException: {e}"
             |    eq_scan_supported = False
             |print("SNAP2_OK", json.dumps({"eq_scan_supported": eq_scan_supported, "eq_ids": eq_ids}))
             |""".stripMargin

        val snap2Proc   = new ProcessBuilder("python3", "-c", snap2Script).redirectErrorStream(true).start()
        val snap2Output = new String(snap2Proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
        withClue(s"External DuckDB/PyArrow Snapshot 2 verification failed:\n$snap2Output\n") {
          snap2Proc.waitFor() shouldBe 0
          snap2Output should include("SNAP2_OK")
        }

        // Step C: Compact Equality Deletes via official table.newRewrite() and verify DuckDB iceberg_scan reads exact net rows
        engine.compact()
        Await.result(engine.commit("std-ice-sub-1", "exec-1", b0), 10.seconds) shouldBe an[AlreadyCommitted]
        Await.result(engine.commit("std-ice-sub-1", "exec-1", b1), 10.seconds) shouldBe an[AlreadyCommitted]

        val compactedScript =
          s"""import json, duckdb
             |table_dir = $tableDirJson
             |con = duckdb.connect()
             |con.execute("LOAD iceberg;")
             |rows = con.execute(
             |    "SELECT id, note, amount, active FROM iceberg_scan(?, allow_moved_paths=true) ORDER BY id",
             |    [table_dir]
             |).fetchall()
             |expected_rows = [(1, "updated-v2", 15.75, False), (2, "", 20.25, False), (4, None, 44.5, True)]
             |assert rows == expected_rows, f"Compacted DuckDB scan mismatch: {rows} != {expected_rows}"
             |print("COMPACT_SCAN_OK", json.dumps(rows))
             |""".stripMargin

        val compactProc   = new ProcessBuilder("python3", "-c", compactedScript).redirectErrorStream(true).start()
        val compactOutput = new String(compactProc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
        withClue(s"DuckDB compacted iceberg_scan failed:\n$compactOutput\n") {
          compactProc.waitFor() shouldBe 0
          compactOutput should include("COMPACT_SCAN_OK")
        }
      } finally deleteRecursively(root)
    }

    "annihilate intra-batch Create->Delete cycles and support Create overwrite when overwriteOnCreate is enabled" in {
      val root = Files.createTempDirectory("pekko-cdc-std-iceberg-v2-zset-")
      try {
        val cfg = StandardIcebergV2Config(
          tableRootDir = root,
          tableName = "orders_zset",
          columns = typedColumns,
          primaryKeyColumns = Vector("id")
        )
        val engine = new StandardIcebergV2ApplyEngine(cfg, Some(proto))

        // Intra-batch Create(999) -> Delete(999) annihilates to 0_Z: zero Parquet files written, yet receipt persisted
        val transient = rowObj(999L, Some("ephemeral"), Some(5.0), Some(true))
        val zBatch = CdcCapturedBatch(
          "source-1",
          "orders_zset",
          0L,
          "zset-b0",
          CdcCaptureCursor("L", """{"sequence":2}""", """{"sequence":2}"""),
          Vector(
            mkGroup(1L, CdcOperation.Create, 999L, None, Some(transient)),
            mkGroup(2L, CdcOperation.Delete, 999L, Some(transient), None)
          )
        )
        Await.result(engine.commit("std-ice-sub-1", "exec-1", zBatch), 10.seconds) shouldBe a[Committed]
        engine.readLiveRecords() shouldBe empty
        val dataDir = root.resolve("data")
        val parquetCount =
          if (Files.exists(dataDir)) Files.list(dataDir).iterator().asScala.size
          else 0
        parquetCount shouldBe 0
        Await.result(engine.commit("std-ice-sub-1", "exec-1", zBatch), 10.seconds) shouldBe an[AlreadyCommitted]

        // Now verify overwriteOnCreate = true replaces a pre-existing key on a subsequent Create
        val owEngine = new StandardIcebergV2ApplyEngine(cfg.copy(overwriteOnCreate = true), Some(proto))
        val v1 = rowObj(7L, Some("v1"), Some(1.0), Some(true))
        val v2 = rowObj(7L, Some("v2"), Some(2.0), Some(false))
        val c1 = CdcCapturedBatch(
          "source-1",
          "orders_zset",
          1L,
          "ow-b1",
          CdcCaptureCursor("L", """{"sequence":3}""", """{"sequence":3}"""),
          Vector(mkGroup(3L, CdcOperation.Create, 7L, None, Some(v1)))
        )
        val c2 = CdcCapturedBatch(
          "source-1",
          "orders_zset",
          2L,
          "ow-b2",
          CdcCaptureCursor("L", """{"sequence":4}""", """{"sequence":4}"""),
          Vector(mkGroup(4L, CdcOperation.Create, 7L, None, Some(v2)))
        )
        Await.result(owEngine.commit("std-ice-sub-1", "exec-1", c1), 10.seconds) shouldBe a[Committed]
        Await.result(owEngine.commit("std-ice-sub-1", "exec-1", c2), 10.seconds) shouldBe a[Committed]
        recordMap(owEngine.readLiveRecords()) shouldBe Map(
          7L -> (Some("v2"), Some(2.0), Some(false))
        )
      } finally deleteRecursively(root)
    }
  }
}
