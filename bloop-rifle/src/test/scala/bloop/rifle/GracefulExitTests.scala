package bloop.rifle

import com.eed3si9n.expecty.Expecty.expect

import java.io.{ByteArrayOutputStream, IOException}
import java.net.{InetAddress, ServerSocket}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.concurrent.duration._

class GracefulExitTests extends munit.FunSuite {

  /**
   * A fake Nailgun server that records what a client sends until the command chunk arrives (sent
   * last), then closes the connection without an exit code, like a server that exits at once.
   */
  private final class RecordingNailgunServer(command: String) extends AutoCloseable {
    private val serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    private val received = new ByteArrayOutputStream
    val done = new CountDownLatch(1)
    def port: Int = serverSocket.getLocalPort
    def receivedText: String = new String(received.toByteArray, StandardCharsets.UTF_8)

    private val thread = new Thread("recording-nailgun-server") {
      setDaemon(true)
      override def run(): Unit =
        try {
          val socket = serverSocket.accept()
          try {
            val in = socket.getInputStream
            val buf = new Array[Byte](4096)
            var n = in.read(buf)
            while (n >= 0 && !receivedText.contains(command)) {
              received.write(buf, 0, n)
              if (!receivedText.contains(command)) n = in.read(buf)
            }
          } finally socket.close()
        } catch { case _: IOException => }
        finally done.countDown()
    }
    thread.start()

    def close(): Unit = serverSocket.close()
  }

  private def config(port: Int) =
    BloopRifleConfig.default(
      BloopRifleConfig.Address.Tcp("127.0.0.1", port),
      _ => Right(Nil),
      Paths.get(".")
    )

  test("graceful exit is off by default") {
    expect(config(1).gracefulExitTimeout.isEmpty)
  }

  test("graceful exit arguments") {
    expect(BloopRifle.exitArgs(None, None).isEmpty)
    expect(
      BloopRifle.exitArgs(Some(30.seconds), Some("a client needs JVM 25")).toList ==
        List("--graceful", "--timeout", "30000ms", "--reason", "a client needs JVM 25")
    )
  }

  test("graceful exit sends its options to the server, and survives a server that just exits") {
    val server = new RecordingNailgunServer("ng-stop")
    val workingDir = Files.createTempDirectory("bloop-rifle-graceful-exit")
    try {
      BloopRifle.exit(
        config(server.port),
        workingDir,
        BloopRifleLogger.nop,
        Some(10.seconds),
        Some("restart")
      )
      expect(server.done.await(10, TimeUnit.SECONDS))
      val sent = server.receivedText
      expect(sent.contains("--graceful"))
      expect(sent.contains("10000ms"))
      expect(sent.contains("restart"))
    } finally {
      server.close()
      Files.deleteIfExists(workingDir): Unit
    }
  }

  test("the restart lock waits for a graceful exit too") {
    val base = config(1)
    expect(
      BloopServer.restartLockTimeout(base.copy(gracefulExitTimeout = Some(2.minutes))) ==
        BloopServer.restartLockTimeout(base) + 2.minutes
    )
  }
}
