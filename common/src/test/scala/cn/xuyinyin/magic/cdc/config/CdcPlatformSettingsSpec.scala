package cn.xuyinyin.magic.cdc.config

import cn.xuyinyin.magic.testkit.STSpec
import com.typesafe.config.{ConfigFactory, ConfigValueFactory}
class CdcPlatformSettingsSpec extends STSpec {
  private def materialConfig(fields: String) = ConfigFactory.parseString(s"""
    pekko.cdc.mysql-cdc.state-jdbc {
      url="jdbc:mysql://127.0.0.1:14376/state", username="control", password="control-secret",
      offset-table="offsets", history-table="history", offset-flush-interval-ms=0
    }
    pekko.cdc.cdc-platform {
      enabled=true
      captures=[{id="capture",host="127.0.0.1",port=14375,database="source",username="source_sdk",
        password="source-secret",server-id=4810,source-lineage="11111111-1111-1111-1111-111111111111",
        state-lineage="22222222-2222-2222-2222-222222222222",sdk-state-username="sdk",
        sdk-state-password="sdk-secret",exclusive-sdk-accounts=true, $fields}]
    }
  """)
  "CDC platform settings" should {
    "select exactly one incremental write strategy and preserve legacy effective defaults" in {
      import IncrementalWriteStrategy._
      def read(fields: String) = CdcPlatformSettings.load(materialConfig(fields)).get.captures.head.bootstrapLimits.writeStrategy
      read("apply-parallelism=4") shouldBe SubSpan(4)
      read("sub-span-parallelism=1, apply-parallelism=4") shouldBe Bucketed(4)
      read("""write-strategy={mode="serial", parallelism=1}""") shouldBe Serial
      read("""write-strategy={mode="sub-span", parallelism=8}""").pipelineWindow shouldBe 4
      read("""write-strategy={mode="sub-span", parallelism=2, pipeline-window=4}""").pipelineWindow shouldBe 4
      read("""write-strategy={mode="sub-span", parallelism=4, pipeline-window=6}""").pipelineWindow shouldBe 6
      val bucketed = read("""write-strategy={mode="bucketed", parallelism=4}""")
      bucketed.lanes shouldBe 1
      bucketed.buckets shouldBe 4
      bucketed.pipelineWindow shouldBe 1
      effective(bucketed, "mysql", hasSecondaryUniqueKeys = false) shouldBe bucketed
      effective(bucketed, "mysql", hasSecondaryUniqueKeys = true) shouldBe Serial
      effective(bucketed, "postgres", hasSecondaryUniqueKeys = false) shouldBe Serial
    }

    "reject ambiguous, out-of-range and mixed write configurations" in {
      for (fields <- Vector(
        "sub-span-parallelism=4, apply-parallelism=4",
        """write-strategy={mode="serial", parallelism=1}, apply-parallelism=1""",
        """write-strategy={mode="serial", parallelism=2}""",
        """write-strategy={mode="serial", parallelism=1, pipeline-window=4}""",
        """write-strategy={mode="sub-span", parallelism=4, pipeline-window=9}""",
        """write-strategy={mode="bucketed", parallelism=4, pipeline-window=2}""",
        """write-strategy={mode="bucketed", parallelism=17}""")) {
        intercept[IllegalArgumentException](CdcPlatformSettings.load(materialConfig(fields)))
      }
      val overridden = materialConfig("").withValue("cdc.stream.pipeline-window", ConfigValueFactory.fromAnyRef(Int.box(8)))
      intercept[IllegalArgumentException](CdcPlatformSettings.load(overridden))
    }

    "stay disabled unless explicitly enabled" in {
      CdcPlatformSettings.load(ConfigFactory.empty()) shouldBe None
    }
    "accept the capture-only runtime role" in {
      val cfg =
        materialConfig("").withValue("pekko.cdc.cdc-platform.runtime-role", ConfigValueFactory.fromAnyRef("capture"))
      CdcPlatformSettings.load(cfg).get.runtimeRole shouldBe "capture"
    }
    "reject configuration that reuses the control account as the exclusive SDK account" in {
      val cfg = ConfigFactory.parseString("""
        pekko.cdc.mysql-cdc.state-jdbc {
          url="jdbc:mysql://127.0.0.1:14376/state"
          username="control"
          password="test-state-secret"
          offset-table="capture_offsets"
          history-table="capture_history"
          offset-flush-interval-ms=0
        }
        pekko.cdc.cdc-platform {
          enabled=true
          captures=[{
            id="capture"
            host="127.0.0.1"
            port=14375
            database="source"
            username="source_sdk"
            password="test-source-secret"
            server-id=4810
            source-lineage="11111111-1111-1111-1111-111111111111"
            state-lineage="22222222-2222-2222-2222-222222222222"
            sdk-state-username="control"
            sdk-state-password="test-state-secret"
            exclusive-sdk-accounts=true
          }]
        }
      """)
      intercept[CdcPlatformException](CdcPlatformSettings.load(cfg)).code shouldBe "INVALID_EXCLUSIVE_SDK_ACCOUNT"
    }
    "reject two capture domains that reuse an exclusive source or state account" in {
      val control =
        MySQLCdcStateConfig("jdbc:mysql://127.0.0.1:14376/state", "control", "control-secret", "offsets", "history", 0)
      val source = MySQLCdcSourceConfig(
        "first",
        "127.0.0.1",
        14375,
        "source",
        "pekko_capture_control",
        "source_sdk",
        "source-secret",
        4810,
        128,
        100)
      val first = CdcCaptureSettings(
        "first",
        source,
        control.copy(username = "sdk", password = "sdk-secret"),
        control,
        "11111111-1111-1111-1111-111111111111",
        "22222222-2222-2222-2222-222222222222")
      val sharedSource = first.copy(
        id = "second",
        source = source.copy(connectorId = "second"),
        sdkState = control.copy(username = "sdk_two", password = "sdk-secret"))
      intercept[CdcPlatformException](
        CdcPlatformSettings(
          Vector(first, sharedSource),
          CdcPlatformLimits())).code shouldBe "INVALID_EXCLUSIVE_SDK_ACCOUNT"
      val sharedState = first.copy(id = "second", source = source.copy(connectorId = "second", username = "source_two"))
      intercept[CdcPlatformException](
        CdcPlatformSettings(
          Vector(first, sharedState),
          CdcPlatformLimits())).code shouldBe "INVALID_EXCLUSIVE_SDK_ACCOUNT"
    }
    "reject an empty SDK password and a half-specified observer identity" in {
      val control =
        MySQLCdcStateConfig("jdbc:mysql://127.0.0.1:14376/state", "control", "control-secret", "offsets", "history", 0)
      val source = MySQLCdcSourceConfig(
        "first",
        "127.0.0.1",
        14375,
        "source",
        "pekko_capture_control",
        "source_sdk",
        "source-secret",
        4810,
        128,
        100)
      intercept[CdcPlatformException](
        CdcCaptureSettings(
          "first",
          source,
          control.copy(username = "sdk", password = ""),
          control,
          "source-id",
          "state-id")).code shouldBe "INVALID_EXCLUSIVE_SDK_ACCOUNT"
      intercept[CdcPlatformException](
        CdcCaptureSettings(
          "first",
          source,
          control.copy(username = "sdk", password = "sdk-secret"),
          control,
          "source-id",
          "state-id",
          sourceObserverUsername = Some("observer"))).code shouldBe "INVALID_OBSERVER_ACCOUNT"
    }
    "reject incomplete or reused material accounts instead of silently ignoring them" in {
      for (fields <- Vector(
          "material-state-username=\"spool\"",
          "material-state-password=\"pw\"",
          "material-state-username=\"spool\",material-state-password=\"pw\"",
          "material-state-username=\"control\",material-state-password=\"pw\",exclusive-material-account=true",
          "material-state-username=\"sdk\",material-state-password=\"pw\",exclusive-material-account=true"
        )) intercept[CdcPlatformException](CdcPlatformSettings.load(materialConfig(fields)))
    }
    "bind a configured material account to the existing state endpoint and redact it from settings" in {
      val settings = CdcPlatformSettings
        .load(materialConfig(
          "material-state-username=\"spool\",material-state-password=\"spool-secret\",exclusive-material-account=true"))
        .get
      val c = settings.captures.head
      c.materialState.map(_.jdbcUrl) shouldBe Some(c.controlState.jdbcUrl)
      c.materialState.map(_.username) shouldBe Some("spool")
      c.toString should not include "spool-secret"
      intercept[CdcPlatformException](
        settings.copy(captures = Vector(
          c,
          c.copy(
            id = "other",
            source = c.source.copy(connectorId = "other", username = "other_source"),
            sdkState = c.sdkState.copy(username = "other_sdk"))))).code shouldBe "INVALID_EXCLUSIVE_MATERIAL_ACCOUNT"
      intercept[CdcPlatformException](
        settings.copy(captures = Vector(
          c,
          c.copy(
            id = "other",
            source = c.source.copy(connectorId = "other", username = "other_source"),
            sdkState = c.sdkState.copy(username = "spool"),
            materialState = None)))).code shouldBe "INVALID_EXCLUSIVE_MATERIAL_ACCOUNT"
      for (other <- Vector(
          c.copy(source = c.source.copy(username = "spool"), sourceLineage = c.stateLineage),
          c.copy(source = c.source.copy(host = "127.0.0.1", port = 14376, username = "spool")),
          c.copy(
            sourceLineage = c.stateLineage,
            sourceObserverUsername = Some("spool"),
            sourceObserverPassword = Some("pw")),
          c.copy(
            sourceLineage = c.stateLineage,
            sourceControllerUsername = Some("spool"),
            sourceControllerPassword = Some("pw"))
        )) intercept[CdcPlatformException](CdcPlatformSettings(Vector(other), CdcPlatformLimits()))
      settings.requireMaterialInfrastructureIsolation(Vector(c.stateLineage -> "journal", "another-uuid" -> "spool"))
      intercept[CdcPlatformException](
        settings.requireMaterialInfrastructureIsolation(Vector(c.stateLineage -> "spool")))
    }

    "refuse a target that resolves to the state instance's host and port" in {
      // Measured reason: one instance served both domains with the default 128 MB buffer pool while holding ~1.1 GB
      // of live data. Page replacement became the steady state, the two access patterns evicted each other, and the
      // group ledger's random-digest primary key then cost a random B+tree page touch per insert (`12 ms` sequential
      // vs `205 ms` random on the same 277 rows). That cost was published as an intrinsic ledger property before
      // four isolated probes disproved it. A different database on the same host:port shares pool and restart, so it
      // must be refused just like the same database.
      val stateHost = "127.0.0.1"
      val statePort = 14376
      val cfg = materialConfig("")
        .withValue(
          "pekko.cdc.cdc-platform.targets",
          ConfigValueFactory.fromAnyRef(java.util.Arrays.asList(
            java.util.Map.of(
              "id", "business",
              "dialect", "mysql",
              "url", s"jdbc:mysql://$stateHost:$statePort/target",
              "username", "tgt",
              "password", "tgt-secret"))))
      intercept[CdcPlatformException](CdcPlatformSettings.load(cfg)).code shouldBe
        "STATE_AND_TARGET_SHARE_AN_INSTANCE"
    }

    "accept a target on a different port, and drop one whose url was never supplied" in {
      val base = materialConfig("")
      val otherPort = base
        .withValue(
          "pekko.cdc.cdc-platform.targets",
          ConfigValueFactory.fromAnyRef(java.util.Arrays.asList(
            java.util.Map.of(
              "id", "business",
              "dialect", "mysql",
              "url", "jdbc:mysql://127.0.0.1:14377/target",
              "username", "tgt",
              "password", "tgt-secret"))))
      val loaded = CdcPlatformSettings.load(otherPort).get
      loaded.targets.map(_.id) shouldBe Vector("business")
      loaded.resolveTarget(None).map(_.id) shouldBe Some("business")
      loaded.resolveTarget(Some("business")) shouldBe loaded.resolveTarget(None)
      intercept[CdcPlatformException](loaded.resolveTarget(Some("missing")))
      loaded.copy(targets = Vector.empty).resolveTarget(None) shouldBe None

      // The repository template carries `url = ""${?CDC_TARGET_URL}`; an unset variable yields an empty string. The
      // entry must be dropped rather than surfacing as a configured-but-unusable target.
      val unset = base.withValue(
        "pekko.cdc.cdc-platform.targets",
        ConfigValueFactory.fromAnyRef(java.util.Arrays.asList(
          java.util.Map.of("id", "business", "dialect", "mysql", "url", "", "username", "", "password", ""))))
      withClue("an empty url must not survive as a configured target: ") {
        CdcPlatformSettings.load(unset).get.targets shouldBe empty
      }
    }
  }
}
