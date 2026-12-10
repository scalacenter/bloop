package bloop.rifle

import java.io.IOException
import java.net.{InetAddress, ServerSocket, Socket}
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * A fake Nailgun server that accepts a single connection and only reads from it (arguments,
 * environment, command, heartbeats…), never answering. `clientClosed` is counted down once the
 * client closes the connection.
 */
final class SilentNailgunServer extends AutoCloseable {
  private val serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
  private val connection = new AtomicReference[Socket]
  val clientConnected = new CountDownLatch(1)
  val clientClosed = new CountDownLatch(1)

  def port: Int = serverSocket.getLocalPort

  private val thread = new Thread("silent-nailgun-server") {
    setDaemon(true)
    override def run(): Unit =
      try {
        val socket = serverSocket.accept()
        connection.set(socket)
        clientConnected.countDown()
        val in = socket.getInputStream
        val buf = new Array[Byte](1024)
        try while (in.read(buf) >= 0) {}
        catch { case _: IOException => }
        clientClosed.countDown()
      } catch { case _: IOException => }
      finally close()
  }
  thread.start()

  def close(): Unit =
    try Option(connection.get()).foreach(_.close())
    finally serverSocket.close()
}
