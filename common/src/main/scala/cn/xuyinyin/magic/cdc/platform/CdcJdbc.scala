package cn.xuyinyin.magic.cdc.platform

import cn.xuyinyin.magic.cdc.jdbc.JdbcUrlNormalizer

/** Platform connection URL guard delegating to `cdc.jdbc.JdbcUrlNormalizer`. */
private[cdc] object CdcJdbc {
  def withTimeouts(url: String): String =
    JdbcUrlNormalizer.withMySqlTimeouts(url).getOrElse(throw new CdcPlatformException("INVALID_STATE_JDBC"))
}
