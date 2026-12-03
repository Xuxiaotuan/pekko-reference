package cn.xuyinyin.magic.cdc.model

/**
 * Marker trait to tell Apache Pekko to serialize messages into CBOR using Jackson for sending over the network
 * See application.conf where it is bound to a serializer.
 * For more details see the docs https://pekko.apache.org/support/docs/pekko/current/serialization-jackson.html
 *
 * @author : Xuxiaotuan
 * @since : 2024-09-21 22:18
 */
trait CborSerializable
