package cn.xuyinyin.magic.cdc.worker.kernel

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connection wrapper that releases a state-pool permit exactly once when the caller closes it.
 *
 * `CdcJdbcConnections.state` bounds physical state connections with a permit pool so callers fail
 * fast with `AdmissionBusy` instead of blocking inside Hikari for 15 s. The permit must therefore
 * follow the connection, not the `open` call. A dynamic proxy keeps the wrapper compatible with
 * every `Connection` method without hand-writing the ~50-method interface.
 */
private[kernel] object LeasedConnection {

  def wrap(delegate: Connection, release: () => Unit): Connection = {
    require(delegate != null, "delegate connection must not be null")
    val loader = {
      val fromInterface = classOf[Connection].getClassLoader
      if (fromInterface != null) fromInterface else getClass.getClassLoader
    }
    val handler = new InvocationHandler {
      private val closed = new AtomicBoolean(false)

      override def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef =
        method.getName match {
          case "close" =>
            if (closed.compareAndSet(false, true)) {
              try delegate.close()
              finally release()
            }
            null

          case "isClosed" =>
            java.lang.Boolean.valueOf(closed.get() || delegate.isClosed)

          case "equals" =>
            java.lang.Boolean.valueOf(args != null && args.length == 1 && (proxy.asInstanceOf[AnyRef] eq args(0)))

          case "hashCode" =>
            Integer.valueOf(System.identityHashCode(proxy))

          case "toString" =>
            s"leased[$delegate]"

          case "unwrap" if args != null && args.length == 1 =>
            val requested = args(0).asInstanceOf[Class[_]]
            if (requested.isInstance(proxy)) proxy.asInstanceOf[AnyRef]
            else {
              try method.invoke(delegate, args: _*)
              catch { case error: InvocationTargetException => throw error.getCause }
            }

          case "isWrapperFor" if args != null && args.length == 1 =>
            val requested = args(0).asInstanceOf[Class[_]]
            java.lang.Boolean.valueOf(requested.isInstance(proxy) || delegate.isWrapperFor(requested))

          case _ =>
            val actualArgs = if (args == null) Array.empty[AnyRef] else args
            try method.invoke(delegate, actualArgs: _*)
            catch { case error: InvocationTargetException => throw error.getCause }
        }
    }
    Proxy
      .newProxyInstance(loader, Array[Class[_]](classOf[Connection]), handler)
      .asInstanceOf[Connection]
  }
}
