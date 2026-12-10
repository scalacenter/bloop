package bloop

import bloop.cli.CommonOptions
import bloop.cli.ExitStatus
import bloop.engine.Exit
import bloop.engine.Print
import bloop.internal.build.BuildInfo
import bloop.util.ServerStatus

object AboutJsonSpec extends bloop.testing.BaseSuite {

  test("about --json prints the server status as JSON") {
    val action = Cli.parse(Array("about", "--json"), CommonOptions.default)
    action match {
      case Print(msg, _, Exit(ExitStatus.Ok)) =>
        val status = ServerStatus.fromJson(msg)
        assertEquals(status.bloopVersion, BuildInfo.version)
        assertEquals(status.jvmVersion, bloop.util.JavaRuntime.version)
        assertEquals(status.javaHome, bloop.util.JavaRuntime.home.syntax)
        assertEquals(status.pid, ProcessHandle.current().pid())
        assert(status.uptimeMillis > 0L)
        assertEquals(status.connectedBspClients, 0)
        assertEquals(status.runningCompilations, 0)
      case other => fail(s"Unexpected action: $other")
    }
  }

  test("about without --json keeps its text output") {
    Cli.parse(Array("about"), CommonOptions.default) match {
      case Print(msg, _, _) =>
        assert(msg.contains(s"bloop v${BuildInfo.version}"))
        assert(msg.contains("Running on Java"))
      case other => fail(s"Unexpected action: $other")
    }
  }

  test("about --json counts a running compilation") {
    val logger = new bloop.logging.RecordingLogger(ansiCodesSupported = false)
    bloop.util.BlockingBuild(logger) { build =>
      val options =
        CommonOptions.default.copy(out = new java.io.PrintStream(new java.io.ByteArrayOutputStream))
      val action =
        Cli.parse(Array("compile", "user", "--config-dir", build.configDir.syntax), options)
      import scala.concurrent.ExecutionContext.Implicits.global
      val compiled = scala.concurrent.Future(Cli.run(action, bloop.engine.NoPool))
      assert(build.awaitStarted())
      assertEquals(ServerStatus.current().runningCompilations, 1)
      build.release()
      val status =
        scala.concurrent.Await.result(compiled, scala.concurrent.duration.Duration(60, "s"))
      assertEquals(status, ExitStatus.Ok)
      assertEquals(ServerStatus.current().runningCompilations, 0)
    }
  }
}
