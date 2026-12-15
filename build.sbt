import com.typesafe.sbt.packager.docker.Cmd

// ===========================================================================
// 1. Dependency & Build Versions
// ===========================================================================

val scalaVersion213   = "2.13.12"
val projectVersion    = "0.1"
val projectName       = "pekko-reference"
val projectOrg        = "cn.xuyinyin"
val projectMaintainer = "jia_yangchen@163.com, aka Xuxiaotuan"

// Apache Pekko ecosystem
val pekkoVersion                = "1.1.3"
val pekkoHttpVersion            = "1.1.0"
val pekkoManagementVersion      = "1.1.1"
val pekkoPersistenceJdbcVersion = "1.1.1"

// Storage, CDC & Serialization
val debeziumVersion           = "3.6.1.Final"
val mysqlConnectorVersion     = "8.0.33"
val postgresJdbcVersion       = "42.7.4"
val hikariVersion             = "5.0.1"
val protobufVersion           = "4.33.4"
val h2Version                 = "2.3.232"
val jacksonVersion            = "2.21.2"
val jacksonAnnotationsVersion = "2.21"
val sprayJsonVersion          = "1.3.6"
val icebergVersion            = "1.6.1"
val hadoopVersion             = "3.3.6"

// Logging & Testing
val logbackVersion       = "1.4.12"
val scalaLoggingVersion  = "3.9.5"
val scalatestVersion     = "3.2.19"
val scalacheckVersion    = "1.17.0"
val scalatestPlusVersion = "3.2.17.0"

ThisBuild / scalaVersion := scalaVersion213
ThisBuild / version      := projectVersion
ThisBuild / organization := projectOrg
ThisBuild / licenses     := Seq("Apache-2.0" -> url("https://www.apache.org/licenses/LICENSE-2.0"))
ThisBuild / homepage     := Some(url("https://github.com/Xuxiaotuan/pekko-reference"))
ThisBuild / fork         := false

Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)

// ===========================================================================
// 2. Shared Compiler, Serialization & Test Settings
// ===========================================================================

lazy val commonSettings = Seq(
  Compile / scalacOptions ++= Seq(
    "-deprecation",
    "-feature",
    "-unchecked",
    "-Xlog-reflective-calls",
    "-Xlint",
    "-release:17"
  ),
  Compile / javacOptions ++= Seq(
    "-Xlint:unchecked",
    "-Xlint:deprecation",
    "-source",
    "17",
    "-target",
    "17"
  ),
  run / javaOptions ++= Seq(
    "-Xms128m",
    "-Xmx1024m"
  ),
  Test / fork              := false,
  Test / parallelExecution := false,
  Test / testOptions += Tests.Argument(
    TestFrameworks.ScalaTest,
    "-l",
    "cn.xuyinyin.magic.tags.ExternalIntegration cn.xuyinyin.magic.tags.Benchmark"
  ),
  dependencyOverrides ++= Seq(
    "com.google.protobuf"              % "protobuf-java"                  % protobufVersion,
    "com.fasterxml.jackson.core"       % "jackson-databind"               % jacksonVersion,
    "com.fasterxml.jackson.core"       % "jackson-core"                   % jacksonVersion,
    "com.fasterxml.jackson.core"       % "jackson-annotations"            % jacksonAnnotationsVersion,
    "com.fasterxml.jackson.datatype"   % "jackson-datatype-jsr310"        % jacksonVersion,
    "com.fasterxml.jackson.datatype"   % "jackson-datatype-jdk8"          % jacksonVersion,
    "com.fasterxml.jackson.dataformat" % "jackson-dataformat-cbor"        % jacksonVersion,
    "com.fasterxml.jackson.module"    %% "jackson-module-scala"           % jacksonVersion,
    "com.fasterxml.jackson.module"    %% "jackson-module-parameter-names" % jacksonVersion
  ),
  libraryDependencies ++= Seq(
    "com.typesafe.scala-logging" %% "scala-logging"   % scalaLoggingVersion,
    "ch.qos.logback"              % "logback-classic" % logbackVersion,
    "org.scalatest"              %% "scalatest"       % scalatestVersion % Test
  )
)

def cdcDockerAppSettings(moduleName: String, entryPoint: String, exposedPorts: Seq[Int]) = Seq(
  name                := moduleName,
  maintainer          := projectMaintainer,
  Compile / mainClass := Some(entryPoint),
  Universal / javaOptions ++= Seq("-J-Xms256m", "-J-Xmx512m"),
  Docker / packageName := moduleName,
  Docker / version     := projectVersion,
  Docker / daemonUser  := moduleName,
  dockerBaseImage      := "eclipse-temurin:17-jre",
  dockerExposedPorts   := exposedPorts,
  dockerUpdateLatest   := true,
  dockerCommands ++= Seq(
    Cmd("USER", "root"),
    Cmd("RUN", "ln -sf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime"),
    Cmd("RUN", "echo 'Asia/Shanghai' > /etc/timezone"),
    Cmd("USER", moduleName)
  )
)

lazy val pekkoManagementDeps = Seq(
  "org.apache.pekko" %% "pekko-management-cluster-http"      % pekkoManagementVersion,
  "org.apache.pekko" %% "pekko-management-cluster-bootstrap" % pekkoManagementVersion,
  "org.apache.pekko" %% "pekko-discovery-kubernetes-api"     % pekkoManagementVersion
)

// ===========================================================================
// 3. Module 1: `common` — Core Domain Models, SPI, Cluster Wire & Journal (`J`)
// ===========================================================================

lazy val cdcCommon = Project(id = "pekko-cdc-common", base = file("common"))
  .settings(
    commonSettings,
    name := "pekko-cdc-common",
    libraryDependencies ++= Seq(
      "org.apache.pekko"             %% "pekko-actor-typed"            % pekkoVersion,
      "org.apache.pekko"             %% "pekko-cluster-typed"          % pekkoVersion,
      "org.apache.pekko"             %% "pekko-cluster-sharding-typed" % pekkoVersion,
      "org.apache.pekko"             %% "pekko-cluster-tools"          % pekkoVersion,
      "org.apache.pekko"             %% "pekko-discovery"              % pekkoVersion,
      "org.apache.pekko"             %% "pekko-serialization-jackson"  % pekkoVersion,
      "org.apache.pekko"             %% "pekko-stream"                 % pekkoVersion,
      "org.apache.pekko"             %% "pekko-persistence-typed"      % pekkoVersion,
      "org.apache.pekko"             %% "pekko-persistence-query"      % pekkoVersion,
      "org.apache.pekko"             %% "pekko-persistence-jdbc"       % pekkoPersistenceJdbcVersion,
      "com.mysql"                     % "mysql-connector-j"            % mysqlConnectorVersion,
      "org.postgresql"                % "postgresql"                   % postgresJdbcVersion,
      "com.zaxxer"                    % "HikariCP"                     % hikariVersion,
      "io.spray"                     %% "spray-json"                   % sprayJsonVersion,
      "com.fasterxml.jackson.core"    % "jackson-databind"             % jacksonVersion,
      "com.fasterxml.jackson.core"    % "jackson-core"                 % jacksonVersion,
      "com.fasterxml.jackson.core"    % "jackson-annotations"          % jacksonAnnotationsVersion,
      "com.fasterxml.jackson.module" %% "jackson-module-scala"         % jacksonVersion,
      "com.h2database"                % "h2"                           % h2Version            % Runtime,
      "com.h2database"                % "h2"                           % h2Version            % Test,
      "org.apache.pekko"             %% "pekko-stream-testkit"         % pekkoVersion         % Test,
      "org.apache.pekko"             %% "pekko-multi-node-testkit"     % pekkoVersion         % Test,
      "org.apache.pekko"             %% "pekko-actor-testkit-typed"    % pekkoVersion         % Test,
      "org.apache.pekko"             %% "pekko-persistence-testkit"    % pekkoVersion         % Test,
      "org.scalatestplus"            %% "scalacheck-1-17"              % scalatestPlusVersion % Test,
      "org.scalacheck"               %% "scalacheck"                   % scalacheckVersion    % Test
    )
  )

// ===========================================================================
// 3b. Module 2: `storage` — Shared Log (`L` / `pekko-wal`), Control Stores & Live Verify
// ===========================================================================

lazy val cdcStorage = Project(id = "pekko-cdc-storage", base = file("storage"))
  .dependsOn(cdcCommon % "compile->compile;test->test")
  .settings(
    commonSettings,
    name := "pekko-cdc-storage"
  )

// ===========================================================================
// 4. Module 3: `capture` — Master Coordinator, Control Plane UI & Shared Binlog (`D` & `L`)
// ===========================================================================

lazy val cdcCapture = Project(id = "pekko-cdc-capture", base = file("capture"))
  .enablePlugins(JavaServerAppPackaging, DockerPlugin, AshScriptPlugin)
  .dependsOn(
    cdcCommon  % "compile->compile;test->test",
    cdcStorage % "compile->compile;test->test"
  )
  .settings(
    commonSettings,
    cdcDockerAppSettings("pekko-cdc-capture", "cn.xuyinyin.magic.cdc.capture.CaptureMain", Seq(8080, 2551, 8558)),
    libraryDependencies ++= pekkoManagementDeps ++ Seq(
      "org.apache.pekko" %% "pekko-http"               % pekkoHttpVersion,
      "org.apache.pekko" %% "pekko-http-spray-json"    % pekkoHttpVersion,
      "io.debezium"       % "debezium-api"             % debeziumVersion,
      "io.debezium"       % "debezium-embedded"        % debeziumVersion,
      "io.debezium"       % "debezium-connector-mysql" % debeziumVersion,
      "io.debezium"       % "debezium-storage-jdbc"    % debeziumVersion,
      "org.apache.pekko" %% "pekko-http-testkit"       % pekkoHttpVersion % Test
    )
  )

// ===========================================================================
// 5. Module 3: `worker` — Headless Elastic TaskManager, Sharded Graph & Sink (`J` & `T`)
// ===========================================================================

lazy val cdcWorker = Project(id = "pekko-cdc-worker", base = file("worker"))
  .enablePlugins(JavaServerAppPackaging, DockerPlugin, AshScriptPlugin)
  .dependsOn(
    cdcCommon  % "compile->compile;test->test",
    cdcStorage % "compile->compile;test->test",
    cdcCapture % "test->compile;test->test"
  )
  .settings(
    commonSettings,
    cdcDockerAppSettings("pekko-cdc-worker", "cn.xuyinyin.magic.cdc.worker.WorkerMain", Seq(2551, 8558, 9090)),
    libraryDependencies ++= pekkoManagementDeps
  )

// ===========================================================================
// 5b. Module 4: `iceberg` — Optional Lakehouse `SinkApplyEngine` (`PAR1` + Iceberg v2)
// ===========================================================================

lazy val cdcSinkIceberg = Project(id = "pekko-cdc-sink-iceberg", base = file("iceberg"))
  .dependsOn(
    cdcCommon  % "compile->compile;test->test",
    cdcStorage % "compile->compile;test->test",
    cdcWorker  % "test->compile;test->test"
  )
  .settings(
    commonSettings,
    name := "pekko-cdc-sink-iceberg",
    libraryDependencies ++= Seq(
      "org.apache.iceberg" % "iceberg-core"    % icebergVersion,
      "org.apache.iceberg" % "iceberg-data"    % icebergVersion,
      "org.apache.iceberg" % "iceberg-parquet" % icebergVersion,
      ("org.apache.hadoop" % "hadoop-common"   % hadoopVersion)
        .exclude("org.slf4j", "slf4j-reload4j")
        .exclude("ch.qos.reload4j", "reload4j")
        .exclude("log4j", "log4j")
        .exclude("org.slf4j", "slf4j-log4j12")
        .exclude("com.fasterxml.jackson.core", "jackson-databind")
        .exclude("com.fasterxml.jackson.core", "jackson-core")
        .exclude("com.fasterxml.jackson.core", "jackson-annotations")
        .exclude("org.apache.avro", "avro"),
      ("org.apache.hadoop" % "hadoop-mapreduce-client-core" % hadoopVersion)
        .exclude("org.slf4j", "slf4j-reload4j")
        .exclude("ch.qos.reload4j", "reload4j")
        .exclude("log4j", "log4j")
        .exclude("org.slf4j", "slf4j-log4j12")
        .exclude("com.fasterxml.jackson.core", "jackson-databind")
        .exclude("com.fasterxml.jackson.core", "jackson-core")
        .exclude("com.fasterxml.jackson.core", "jackson-annotations")
        .exclude("org.apache.avro", "avro")
    )
  )

// ===========================================================================
// 6. Root Aggregator & Developer Command Aliases
// ===========================================================================

lazy val root = (project in file("."))
  .settings(
    commonSettings,
    name         := projectName,
    publish      := {},
    publishLocal := {}
  )
  .aggregate(
    cdcCommon,
    cdcStorage,
    cdcCapture,
    cdcWorker,
    cdcSinkIceberg
  )

addCommandAlias("runCdcCapture", "pekko-cdc-capture/run")
addCommandAlias("runCdcWorker", "pekko-cdc-worker/run")
addCommandAlias("testAll", "test")
addCommandAlias("dockerBuild", "pekko-cdc-capture/Docker/publishLocal; pekko-cdc-worker/Docker/publishLocal")
addCommandAlias("dockerPublish", "pekko-cdc-capture/Docker/publish; pekko-cdc-worker/Docker/publish")
addCommandAlias(
  "checkDeps",
  "pekko-cdc-common/dependencyTree; pekko-cdc-storage/dependencyTree; pekko-cdc-capture/dependencyTree; pekko-cdc-worker/dependencyTree")
addCommandAlias("cleanAll", "clean")
