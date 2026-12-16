package bloop.rifle

import com.eed3si9n.expecty.Expecty.expect

import java.io.IOException
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.file.{Files, Paths}
import java.util.concurrent.{ConcurrentLinkedQueue, Executors, TimeoutException}

import scala.concurrent.duration._

class BloopRifleConfigTests extends munit.FunSuite {

  /** Accepts any number of connections and never answers on them. */
  private final class MuteServer extends AutoCloseable {
    private val serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress)
    private val sockets = new ConcurrentLinkedQueue[Socket]
    def port: Int = serverSocket.getLocalPort
    private val thread = new Thread("mute-server") {
      setDaemon(true)
      override def run(): Unit =
        try while (true) sockets.add(serverSocket.accept())
        catch { case _: IOException => }
    }
    thread.start()
    def close(): Unit = {
      serverSocket.close()
      sockets.forEach(_.close())
    }
  }

  private def env(values: (String, String)*): String => Option[String] = values.toMap.get

  test("BLOOP_EXTRA_JAVA_OPTS adds to the default JVM options") {
    val opts = BloopRifleConfig.javaOptsFrom(env("BLOOP_EXTRA_JAVA_OPTS" -> "-Xmx2g  -Dfoo=bar"))
    expect(opts == BloopRifleConfig.hardCodedDefaultJavaOpts ++ Seq("-Xmx2g", "-Dfoo=bar"))
  }

  test("the bloop.extra-java-opts property adds to the default JVM options") {
    val opts = BloopRifleConfig.javaOptsFrom(env("bloop.extra-java-opts" -> "-Xmx2g"))
    expect(opts == BloopRifleConfig.hardCodedDefaultJavaOpts :+ "-Xmx2g")
  }

  test("BLOOP_JAVA_OPTS still replaces the defaults, and extra options are added to it") {
    val replaced = BloopRifleConfig.javaOptsFrom(env("BLOOP_JAVA_OPTS" -> "-Xss8m"))
    expect(replaced == Seq("-Xss8m"))
    val both = BloopRifleConfig.javaOptsFrom(
      env("BLOOP_JAVA_OPTS" -> "-Xss8m", "BLOOP_EXTRA_JAVA_OPTS" -> "-Xmx2g")
    )
    expect(both == Seq("-Xss8m", "-Xmx2g"))
  }

  test("extra timeout: BLOOP_RIFLE_EXTRA_TIMEOUT, else SCALA_CLI_EXTRA_TIMEOUT") {
    expect(BloopRifleConfig.extraTimeoutFrom(env()) == Duration.Zero)
    expect(
      BloopRifleConfig.extraTimeoutFrom(env("SCALA_CLI_EXTRA_TIMEOUT" -> "5s")) == 5.seconds
    )
    expect(
      BloopRifleConfig.extraTimeoutFrom(
        env("SCALA_CLI_EXTRA_TIMEOUT" -> "5s", "BLOOP_RIFLE_EXTRA_TIMEOUT" -> "10 seconds")
      ) == 10.seconds
    )
  }

  test("the about timeout comes from the config") {
    val config = BloopRifleConfig.default(
      BloopRifleConfig.Address.Tcp("127.0.0.1", 1),
      _ => Right(Nil),
      Paths.get(".")
    )
    expect(config.aboutTimeout == 30.seconds + BloopRifleConfig.extraTimeout)
    expect(config.startTimeoutMargin == 30.seconds)

    val server = new MuteServer
    val workingDir = Files.createTempDirectory("bloop-rifle-config-tests")
    val scheduler = Executors.newScheduledThreadPool(1)
    try {
      val shortConfig = config.copy(
        address = BloopRifleConfig.Address.Tcp("127.0.0.1", server.port),
        aboutTimeout = 500.millis
      )
      val start = System.nanoTime()
      intercept[TimeoutException] {
        BloopRifle.getCurrentBloopVersion(shortConfig, BloopRifleLogger.nop, workingDir, scheduler)
      }
      val elapsed = (System.nanoTime() - start).nanos
      // well below the 30 s default
      expect(elapsed < 15.seconds)
    } finally {
      server.close()
      scheduler.shutdownNow(): Unit
      Files.deleteIfExists(workingDir): Unit
    }
  }
}
