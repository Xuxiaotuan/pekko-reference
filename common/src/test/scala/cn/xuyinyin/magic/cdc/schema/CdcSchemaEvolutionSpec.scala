package cn.xuyinyin.magic.cdc.schema

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.sql.{DriverManager, Types}
import java.util.UUID

class CdcSchemaEvolutionSpec extends AnyFlatSpec with Matchers {
  Class.forName("org.h2.Driver")

  private def schemaJson(columns: Vector[String], pk: Vector[String] = Vector("id")): String =
    s"""{"primaryKeyColumnNames":[${pk.map(k => s""""$k"""").mkString(",")}],"columns":[${columns.mkString(",")}]}"""

  private val idCol     = s"""{"name":"id","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
  private val amountCol = s"""{"name":"amount","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
  private val noteCol32 =
    s"""{"name":"note","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":32,"charsetName":"utf8mb4"}"""
  private val noteCol128 =
    s"""{"name":"note","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":128,"charsetName":"utf8mb4"}"""
  private val extraCol =
    s"""{"name":"tag","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":64,"charsetName":"utf8mb4"}"""

  "CdcSchemaEvolution" should "plan safe additive and widening online MySQL DDL" in {
    val v1        = schemaJson(Vector(idCol, amountCol, noteCol32))
    val amountBig = s"""{"name":"amount","jdbcType":${Types.BIGINT},"typeName":"BIGINT","optional":false}"""
    val v2        = schemaJson(Vector(idCol, amountBig, noteCol128, extraCol))

    val result = BootstrapSchemaCompatibility.planEvolution("orders_06", v1, v2, mysqlDialect = true)
    result match {
      case SchemaEvolutionResult.EvolutionPlanned(plan) =>
        plan.changes.size shouldBe 3
        plan.ddlStatements should contain(
          "ALTER TABLE `orders_06` MODIFY COLUMN `amount` BIGINT NOT NULL, ALGORITHM=INPLACE, LOCK=NONE")
        plan.ddlStatements should contain(
          "ALTER TABLE `orders_06` MODIFY COLUMN `note` VARCHAR(128) NULL, ALGORITHM=INPLACE, LOCK=NONE")
        plan.ddlStatements should contain(
          "ALTER TABLE `orders_06` ADD COLUMN `tag` VARCHAR(64) NULL, ALGORITHM=INPLACE, LOCK=NONE")
      case other =>
        fail(s"expected EvolutionPlanned, got $other")
    }
  }

  it should "fail closed on unsafe schema changes (PK change, narrowing, NOT NULL without default, DROP by default)" in {
    val v1 = schemaJson(Vector(idCol, amountCol, noteCol128))

    // 1. Primary key change
    val pkChanged = schemaJson(Vector(idCol, amountCol, noteCol128), pk = Vector("id", "amount"))
    BootstrapSchemaCompatibility.planEvolution("orders_06", v1, pkChanged) match {
      case SchemaEvolutionResult.EvolutionRejected(reasons) =>
        reasons.exists(_.startsWith("PRIMARY_KEY_CHANGED")) shouldBe true
      case other => fail(s"expected rejection, got $other")
    }

    // 2. VARCHAR shrinking
    val shrunk = schemaJson(Vector(idCol, amountCol, noteCol32))
    BootstrapSchemaCompatibility.planEvolution("orders_06", v1, shrunk) match {
      case SchemaEvolutionResult.EvolutionRejected(reasons) => reasons should contain("INCOMPATIBLE_TYPE_CHANGE:note")
      case other                                            => fail(s"expected rejection, got $other")
    }

    // 3. ADD NOT NULL without default
    val badAdd     = s"""{"name":"strict_col","jdbcType":${Types.INTEGER},"typeName":"INT","optional":false}"""
    val withBadAdd = schemaJson(Vector(idCol, amountCol, noteCol128, badAdd))
    BootstrapSchemaCompatibility.planEvolution("orders_06", v1, withBadAdd) match {
      case SchemaEvolutionResult.EvolutionRejected(reasons) =>
        reasons should contain("ADD_NOT_NULL_WITHOUT_DEFAULT:strict_col")
      case other => fail(s"expected rejection, got $other")
    }

    // 4. DROP COLUMN rejected by default, allowed when opted in
    val dropped = schemaJson(Vector(idCol, amountCol))
    BootstrapSchemaCompatibility.planEvolution("orders_06", v1, dropped) match {
      case SchemaEvolutionResult.EvolutionRejected(reasons) => reasons should contain("DROP_COLUMN_DISABLED:note")
      case other                                            => fail(s"expected rejection, got $other")
    }
    BootstrapSchemaCompatibility.planEvolution(
      "orders_06",
      v1,
      dropped,
      SchemaEvolutionPolicy(allowDropColumn = true)) match {
      case SchemaEvolutionResult.EvolutionPlanned(plan) => plan.ddlStatements.head should include("DROP COLUMN `note`")
      case other                                        => fail(s"expected planned drop, got $other")
    }
  }

  "CdcSchemaEvolutionExecutor" should "apply DDL idempotently on H2 and persist an audit record" in {
    val url  = s"jdbc:h2:mem:cdc_ddl_${UUID.randomUUID().toString.replace("-", "_")};DB_CLOSE_DELAY=-1"
    val open = () => DriverManager.getConnection(url, "sa", "")

    val c = open()
    try {
      val s = c.createStatement()
      try {
        s.execute("CREATE TABLE orders_06(id INT PRIMARY KEY, amount INT NOT NULL, note VARCHAR(32) NULL)")
        s.execute("INSERT INTO orders_06 VALUES(1, 100, 'init')")
      } finally s.close()
    } finally c.close()

    val v1        = schemaJson(Vector(idCol, amountCol, noteCol32))
    val amountBig = s"""{"name":"amount","jdbcType":${Types.BIGINT},"typeName":"BIGINT","optional":false}"""
    val v2        = schemaJson(Vector(idCol, amountBig, noteCol128, extraCol))
    val plan = BootstrapSchemaCompatibility.planEvolution("orders_06", v1, v2, mysqlDialect = false) match {
      case SchemaEvolutionResult.EvolutionPlanned(p) => p
      case other                                     => fail(s"expected EvolutionPlanned, got $other")
    }

    val executor = new CdcSchemaEvolutionExecutor(open)
    executor.initialize()

    val first  = executor.applyPlan("cap-1", plan, now = 1000L)
    val second = executor.applyPlan("cap-1", plan, now = 2000L)
    first.status shouldBe "APPLIED"
    second.evolutionId shouldBe first.evolutionId

    // Verify evolved target table accepts wide values and the newly added column
    val verify = open()
    try {
      val s = verify.createStatement()
      try {
        s.execute(
          "INSERT INTO orders_06(id, amount, note, tag) VALUES(2, 9999999999, 'widened-note-value-past-32-characters', 'v2')")
        val rs = s.executeQuery("SELECT amount, tag FROM orders_06 WHERE id=2")
        try {
          rs.next() shouldBe true
          rs.getLong(1) shouldBe 9999999999L
          rs.getString(2) shouldBe "v2"
        } finally rs.close()
      } finally s.close()
    } finally verify.close()
  }

  it should "plan and idempotently execute explicit column renames with simultaneous type widening" in {
    val url  = s"jdbc:h2:mem:cdc_rename_${UUID.randomUUID().toString.replace("-", "_")};DB_CLOSE_DELAY=-1"
    val open = () => DriverManager.getConnection(url, "sa", "")

    val init = open()
    try {
      val s = init.createStatement()
      try {
        s.execute("CREATE TABLE orders_ren(id INT PRIMARY KEY, note VARCHAR(32) NULL)")
        s.execute("INSERT INTO orders_ren VALUES(1, 'hello')")
      } finally s.close()
    } finally init.close()

    val v1 = schemaJson(Vector(idCol, noteCol32))
    val memo128 =
      s"""{"name":"memo","jdbcType":${Types.VARCHAR},"typeName":"VARCHAR","optional":true,"length":128,"charsetName":"utf8mb4"}"""
    val v2 = schemaJson(Vector(idCol, memo128))

    val policy = SchemaEvolutionPolicy(explicitRenames = Map("note" -> "memo"))
    val plan = BootstrapSchemaCompatibility.planEvolution("orders_ren", v1, v2, policy, mysqlDialect = false) match {
      case SchemaEvolutionResult.EvolutionPlanned(p) => p
      case other                                     => fail(s"expected EvolutionPlanned, got $other")
    }
    plan.ddlStatements.head shouldBe "ALTER TABLE orders_ren RENAME COLUMN note TO memo"

    val executor = new CdcSchemaEvolutionExecutor(open)
    executor.initialize()
    executor.applyPlan("cap-1", plan, now = 1000L).status shouldBe "APPLIED"
    executor.applyPlan("cap-1", plan, now = 2000L).status shouldBe "APPLIED"

    val verify = open()
    try {
      val rs = verify.createStatement().executeQuery("SELECT memo FROM orders_ren WHERE id = 1")
      try {
        rs.next() shouldBe true
        rs.getString(1) shouldBe "hello"
      } finally rs.close()
    } finally verify.close()
  }

  "CdcColumnProjection" should "rewrite renamed, dropped, and default columns while protecting primary keys and groupId" in {
    import cn.xuyinyin.magic.cdc.model._
    import spray.json._

    intercept[IllegalArgumentException] {
      CdcColumnProjection(dropColumns = Set("id"), protectedPrimaryKeys = Set("id"))
    }

    val projection = CdcColumnProjection(
      renameColumns = Map("note" -> "memo"),
      dropColumns = Set("secret_pii"),
      computedDefaults = Map("tenant" -> JsString("default")),
      protectedPrimaryKeys = Set("id")
    )

    val proto = MySQLCdcGroupProtocol("sub-proj", "gen-1", "uuid-1")
    val env = MySQLCdcEnvelope(
      1,
      CdcOperation.Update,
      JsObject("id" -> JsNumber(7)),
      Some(JsObject("id" -> JsNumber(7), "note" -> JsString("old"), "secret_pii" -> JsString("ssn-1"))),
      Some(JsObject("id" -> JsNumber(7), "note" -> JsString("new"), "secret_pii" -> JsString("ssn-1"))),
      MySQLCdcSourcePosition("c1", "db", "orders", snapshot = false, Some("bin.1"), Some(200L), Some(0), Some(1L))
    )
    val origGroup = MySQLCdcGroup(MySQLCdcGroup.id(proto, env), Vector("single.u" -> env))
    val rewritten = projection.rewriteGroup(origGroup)

    rewritten.groupId shouldBe origGroup.groupId
    val afterFields = rewritten.members.head._2.after.get.fields
    afterFields.contains("secret_pii") shouldBe false
    afterFields("memo") shouldBe JsString("new")
    afterFields("tenant") shouldBe JsString("default")
  }
}
