package cn.xuyinyin.magic.cdc.journal

import com.fasterxml.jackson.databind.JsonNode
import org.apache.pekko.serialization.jackson.JacksonMigration

/**
 * Transparently migrates persisted EventSourced manifests written prior to the 3-module package split
 * (`cn.xuyinyin.magic.cdc.bootstrap.*` -> `cn.xuyinyin.magic.cdc.journal.*`).
 */
final class LegacyBootstrapJournalMigration extends JacksonMigration {
  override def currentVersion: Int = 1

  override def transformClassName(fromVersion: Int, className: String): String =
    className match {
      case "cn.xuyinyin.magic.cdc.bootstrap.BootstrapJournal$Advanced" =>
        classOf[BootstrapJournal.Advanced].getName
      case "cn.xuyinyin.magic.cdc.bootstrap.BootstrapProgress" =>
        classOf[BootstrapProgress].getName
      case other if other.startsWith("cn.xuyinyin.magic.cdc.bootstrap.Bootstrap") =>
        other.replace("cn.xuyinyin.magic.cdc.bootstrap.", "cn.xuyinyin.magic.cdc.journal.")
      case other =>
        other
    }

  override def transform(fromVersion: Int, json: JsonNode): JsonNode = json
}
