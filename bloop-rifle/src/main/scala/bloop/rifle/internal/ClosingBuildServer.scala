package bloop.rifle.internal

import bloop.rifle.{BloopServerConnectionClosedException, BuildServer}

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap}

/**
 * Wraps the JSON-RPC proxy of a [[BuildServer]], so that the requests still waiting for a
 * response when the connection is lost are failed with a [[BloopServerConnectionClosedException]]
 * rather than left pending forever, as are the requests sent afterwards.
 */
private[rifle] final class ClosingBuildServer(underlying: BuildServer) {

  private val pending = ConcurrentHashMap.newKeySet[CompletableFuture[AnyRef]]()
  @volatile private var closedWith: Option[BloopServerConnectionClosedException] = None

  def connectionClosed(ex: BloopServerConnectionClosedException): Unit =
    synchronized {
      if (closedWith.isEmpty) {
        closedWith = Some(ex)
        val it = pending.iterator()
        while (it.hasNext) it.next().completeExceptionally(ex)
        pending.clear()
      }
    }

  private def track(original: CompletableFuture[AnyRef]): CompletableFuture[AnyRef] = {
    val wrapper = new CompletableFuture[AnyRef]
    val registered = synchronized {
      closedWith match {
        case Some(ex) =>
          wrapper.completeExceptionally(ex)
          false
        case None =>
          pending.add(wrapper)
          true
      }
    }
    if (registered) {
      original.whenComplete { (res: AnyRef, err: Throwable) =>
        if (err == null) wrapper.complete(res)
        else wrapper.completeExceptionally(err)
        pending.remove(wrapper)
        ()
      }
      // Cancelling the request cancels it on the server too
      wrapper.whenComplete { (_: AnyRef, _: Throwable) =>
        pending.remove(wrapper)
        if (wrapper.isCancelled) original.cancel(true)
        ()
      }
    } else
      original.cancel(true)
    wrapper
  }

  val server: BuildServer = {
    val handler: InvocationHandler = (proxy: AnyRef, method: Method, args: Array[AnyRef]) =>
      if (method.getDeclaringClass == classOf[Object])
        method.getName match {
          case "equals" => java.lang.Boolean.valueOf(proxy eq args(0))
          case "hashCode" => Integer.valueOf(System.identityHashCode(proxy))
          case "toString" => s"ClosingBuildServer($underlying)"
          case _ => method.invoke(underlying, args: _*)
        }
      else {
        val res =
          try method.invoke(underlying, (if (args == null) Array.empty[AnyRef] else args): _*)
          catch { case e: InvocationTargetException => throw e.getCause }
        res match {
          case f: CompletableFuture[_] => track(f.asInstanceOf[CompletableFuture[AnyRef]])
          case other => other
        }
      }
    Proxy
      .newProxyInstance(
        classOf[BuildServer].getClassLoader,
        Array[Class[_]](classOf[BuildServer]),
        handler
      )
      .asInstanceOf[BuildServer]
  }
}
