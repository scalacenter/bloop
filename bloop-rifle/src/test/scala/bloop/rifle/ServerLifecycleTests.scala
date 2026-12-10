package bloop.rifle

import bloop.rifle.BloopRifle.{BloopNotRunning, BloopServerRuntimeInfo, ParsingFailed}
import bloop.rifle.internal.ServerLifecycle
import com.eed3si9n.expecty.Expecty.expect

import java.nio.file.Paths
import java.util.concurrent.ConcurrentLinkedQueue

import scala.collection.mutable
import scala.concurrent.duration._

class ServerLifecycleTests extends munit.FunSuite {

  private val goodInfo = BloopServerRuntimeInfo(BloopVersion("2.0.0"), 17, "/jvm/17")
  private val garbled = ParsingFailed("bl0op v?? garbled")

  private val config = BloopRifleConfig
    .default(
      BloopRifleConfig.Address.Tcp("127.0.0.1", 1),
      _ => Right(Nil),
      Paths.get(".")
    )
    .copy(retainedBloopVersion = BloopRifleConfig.AtLeast(BloopVersion("2.0.0")))

  final class RecordingLogger extends BloopRifleLogger {
    val infos = new ConcurrentLinkedQueue[String]
    def info(msg: => String): Unit = infos.add(msg): Unit
    def debug(msg: => String, ex: Throwable): Unit = ()
    def debug(msg: => String): Unit = ()
    def error(msg: => String, ex: Throwable): Unit = ()
    def error(msg: => String): Unit = ()
    def bloopBspStdout = None
    def bloopBspStderr = None
    def bloopCliInheritStdout = false
    def bloopCliInheritStderr = false
  }

  /** Answers `about` from a script, records what the lifecycle did. */
  class FakeOps(
      aboutReplies: Seq[Either[BloopRifle.BloopAboutFailure, BloopServerRuntimeInfo]],
      var running: Boolean = true
  ) extends ServerLifecycle.Ops {
    private val replies = mutable.Queue(aboutReplies: _*)
    var aboutCalls = 0
    var exits = 0
    val starts = mutable.ListBuffer.empty[(String, String)]
    def isRunning(): Boolean = running
    def about() = {
      aboutCalls += 1
      if (!running) Left(BloopNotRunning)
      else if (replies.size > 1) replies.dequeue()
      else replies.head
    }
    def exit(reason: String): Unit = { exits += 1; running = false }
    def start(version: String, javaPath: String): Unit = {
      starts += (version -> javaPath); running = true
    }
    override def pause(duration: FiniteDuration): Unit = ()
  }

  test("a reply garbled once is asked again, and the server is kept") {
    val ops = new FakeOps(Seq(Left(garbled), Right(goodInfo)))
    val info = ServerLifecycle.ensureRunning(config, ops, new RecordingLogger)
    expect(info == goodInfo)
    expect(ops.exits == 0)
    expect(ops.starts.isEmpty)
    expect(ops.aboutCalls == 2)
  }

  test("a reply that is always garbled keeps the server and logs a warning") {
    val ops = new FakeOps(Seq(Left(garbled)))
    val logger = new RecordingLogger
    val info = ServerLifecycle.ensureRunning(config, ops, logger)
    expect(ops.exits == 0)
    expect(ops.starts.isEmpty)
    expect(ops.aboutCalls == ServerLifecycle.aboutAttempts)
    expect(info.bloopVersion == config.retainedBloopVersion.version)
    import scala.jdk.CollectionConverters._
    expect(logger.infos.asScala.exists(_.contains("Keeping the running Bloop server")))
  }

  test("a server that is too old is stopped and started again") {
    val old = BloopServerRuntimeInfo(BloopVersion("1.5.0"), 17, "/jvm/17")
    // read once, then again under the restart lock
    val ops = new FakeOps(Seq(Right(old), Right(old), Right(goodInfo)))
    val info = ServerLifecycle.ensureRunning(config, ops, new RecordingLogger)
    expect(ops.exits == 1)
    expect(ops.starts.map(_._1).toList == List("2.0.0"))
    expect(info == goodInfo)
  }

  test("no server running: one is started, none is stopped") {
    val ops = new FakeOps(Seq(Right(goodInfo)), running = false)
    val info = ServerLifecycle.ensureRunning(config, ops, new RecordingLogger)
    expect(ops.exits == 0)
    expect(ops.starts.size == 1)
    expect(info == goodInfo)
  }

  test("the reason for a restart is logged at info level, with the values") {
    val old = BloopServerRuntimeInfo(BloopVersion("1.5.0"), 11, "/jvm/11")
    val ops = new FakeOps(Seq(Right(old), Right(old), Right(goodInfo)))
    val logger = new RecordingLogger
    ServerLifecycle.ensureRunning(config.copy(minimumBloopJvm = 17), ops, logger)
    import scala.jdk.CollectionConverters._
    val restartLines =
      logger.infos.asScala.filter(_.startsWith("Restarting the running Bloop server"))
    expect(restartLines.size == 1)
    expect(restartLines.head.contains("Bloop 1.5.0 is running, 2.0.0 is required"))
    expect(restartLines.head.contains("it runs on JVM 11, JVM 17 is required"))
  }

  test("the restart message says how many clients use the server, when known") {
    val old = BloopServerRuntimeInfo(BloopVersion("1.5.0"), 17, "/jvm/17")
    val ops = new FakeOps(Seq(Right(old), Right(old), Right(goodInfo))) {
      override def lastUsage: Option[String] =
        Some("3 connected BSP clients, 1 running compilation")
    }
    val logger = new RecordingLogger
    ServerLifecycle.ensureRunning(config, ops, logger)
    import scala.jdk.CollectionConverters._
    expect(
      logger.infos.asScala.exists(line =>
        line.startsWith("Restarting the running Bloop server") &&
          line.contains("(it has 3 connected BSP clients, 1 running compilation)")
      )
    )
  }
}
