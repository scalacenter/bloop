package bloop.rifle

import ch.epfl.scala.bsp4j
import com.eed3si9n.expecty.Expecty.expect

import java.io.IOException
import java.net.{InetAddress, ServerSocket, Socket}
import java.util.concurrent.{CountDownLatch, ExecutionException, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.Await
import scala.concurrent.duration._

/**
 * When the server side of a BSP connection goes away, bloop-rifle has to tell its caller (the
 * `closed` signal) and fail the requests still waiting for a response.
 */
class BloopServerConnectionTests extends munit.FunSuite {

  /**
   * A fake BSP server that accepts a single connection, waits for the client to send something
   * (a request), then closes the connection without answering.
   */
  private final class ClosingBspServer extends AutoCloseable {
    private val serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    private val connection = new AtomicReference[Socket]
    val requestReceived = new CountDownLatch(1)
    val closeNow = new CountDownLatch(1)

    def port: Int = serverSocket.getLocalPort

    private val thread = new Thread("closing-bsp-server") {
      setDaemon(true)
      override def run(): Unit =
        try {
          val socket = serverSocket.accept()
          connection.set(socket)
          val in = socket.getInputStream
          if (in.read(new Array[Byte](1024)) >= 0)
            requestReceived.countDown()
          closeNow.await(30, TimeUnit.SECONDS)
          socket.close()
        } catch { case _: IOException | _: InterruptedException => }
    }
    thread.start()

    def close(): Unit =
      try Option(connection.get()).foreach(_.close())
      finally serverSocket.close()
  }

  private def nopClient: bsp4j.BuildClient = new bsp4j.BuildClient {
    def onBuildShowMessage(params: bsp4j.ShowMessageParams): Unit = ()
    def onBuildLogMessage(params: bsp4j.LogMessageParams): Unit = ()
    def onBuildTaskStart(params: bsp4j.TaskStartParams): Unit = ()
    def onBuildTaskProgress(params: bsp4j.TaskProgressParams): Unit = ()
    def onBuildTaskFinish(params: bsp4j.TaskFinishParams): Unit = ()
    def onBuildPublishDiagnostics(params: bsp4j.PublishDiagnosticsParams): Unit = ()
    def onBuildTargetDidChange(params: bsp4j.DidChangeBuildTarget): Unit = ()
  }

  private val info = BloopRifle.BloopServerRuntimeInfo(BloopVersion("2.0.0"), 17, "/java")

  test("closed completes and pending requests fail when the server closes the connection") {
    val fakeServer = new ClosingBspServer
    val jsonrpc = Executors.newFixedThreadPool(4)
    val socket = new Socket(InetAddress.getLoopbackAddress, fakeServer.port)
    val server = BloopServer.fromSocket(socket, None, nopClient, jsonrpc, info)
    try {
      val pending = server.server.workspaceBuildTargets()
      expect(fakeServer.requestReceived.await(10, TimeUnit.SECONDS))
      expect(!server.closed.isCompleted)
      expect(!pending.isDone)

      fakeServer.closeNow.countDown()

      Await.result(server.closed, 10.seconds)
      val ex = intercept[ExecutionException](pending.get(10, TimeUnit.SECONDS))
      expect(ex.getCause.isInstanceOf[BloopServerConnectionClosedException])

      // Requests sent after the connection is gone fail at once
      val late = server.server.workspaceBuildTargets()
      val lateEx = intercept[ExecutionException](late.get(10, TimeUnit.SECONDS))
      expect(lateEx.getCause.isInstanceOf[BloopServerConnectionClosedException])
    } finally {
      server.shutdown()
      fakeServer.close()
      jsonrpc.shutdownNow(): Unit
    }
  }

  test("closed completes when the Nailgun bsp session ends") {
    val fakeServer = new ClosingBspServer
    val jsonrpc = Executors.newFixedThreadPool(4)
    val socket = new Socket(InetAddress.getLoopbackAddress, fakeServer.port)
    val sessionEnded = scala.concurrent.Promise[Int]()
    val stopped = new CountDownLatch(1)
    val conn = new BspConnection {
      def address = "fake"
      def openSocket(period: FiniteDuration, timeout: FiniteDuration) = socket
      def closed = sessionEnded.future
      def stop() = stopped.countDown()
    }
    val server = BloopServer.fromSocket(socket, Some(conn), nopClient, jsonrpc, info)
    try {
      expect(!server.closed.isCompleted)
      sessionEnded.success(1)
      Await.result(server.closed, 10.seconds)
    } finally {
      server.shutdown()
      fakeServer.close()
      jsonrpc.shutdownNow(): Unit
    }
    // shutdown also stops the Nailgun session
    expect(stopped.await(10, TimeUnit.SECONDS))
  }
}
