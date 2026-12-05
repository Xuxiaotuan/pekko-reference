package cn.xuyinyin.magic.cdc.model

/**
 * Dialect-neutral domain aliases for pluggable `cdc.spi` source and sink implementations.
 *
 * Non-MySQL connectors (e.g., `cdc.worker.sink.postgres`) can program against `CdcEnvelope`
 * and `CdcGroup` while maintaining 100% binary and wire compatibility with the existing protocol.
 */
object CdcDomainAliases {
  type CdcSourcePosition = MySQLCdcSourcePosition
  val CdcSourcePosition = MySQLCdcSourcePosition

  type CdcEnvelope = MySQLCdcEnvelope
  val CdcEnvelope = MySQLCdcEnvelope

  type CdcGroup = MySQLCdcGroup
  val CdcGroup = MySQLCdcGroup

  type CdcGroupProtocol = MySQLCdcGroupProtocol
  val CdcGroupProtocol = MySQLCdcGroupProtocol
}
