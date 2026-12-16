package bloop

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._

import bloop.cli.CommonOptions
import bloop.cli.ExitStatus
import bloop.engine.NoPool
import bloop.logging.RecordingLogger
import bloop.util.BlockingBuild

object GracefulExitSpec extends bloop.testing.BaseSuite {
  import scala.concurrent.ExecutionContext.Implicits.global

  private def quietOptions(out: ByteArrayOutputStream = new ByteArrayOutputStream) =
    CommonOptions.default.copy(out = new PrintStream(out), err = new PrintStream(out))

  private def compileAsync(build: BlockingBuild, project: String): Future[ExitStatus] = {
    val action = Cli.parse(
      Array("compile", project, "--config-dir", build.configDir.syntax),
      quietOptions()
    )
    Future(Cli.run(action, NoPool))
  }

  /** Runs an `exit` command, recording what it does instead of exiting the JVM. */
  private final class ExitRun(args: String*) {
    val events = new ConcurrentLinkedQueue[String]
    val result: Future[Unit] = Future {
      BloopServer.exitCommand(
        args.toArray,
        sendExitCode = code => { events.add(s"exit-code $code"); () },
        shutdown = () => { events.add("shutdown"); () }
      )
    }
    def recorded: List[String] = {
      import scala.collection.JavaConverters._
      events.asScala.toList
    }
  }

  private def awaitShuttingDown(timeout: FiniteDuration = 30.seconds): Boolean = {
    val deadline = timeout.fromNow
    while (!GracefulExit.isShuttingDown && deadline.hasTimeLeft()) Thread.sleep(5)
    GracefulExit.isShuttingDown
  }

  private def withCleanState[T](f: => T): T =
    try f
    finally GracefulExit.resetForTests()

  test("graceful exit waits for a running compilation, then exits cleanly") {
    withCleanState {
      val logger = new RecordingLogger(ansiCodesSupported = false)
      BlockingBuild(logger) { build =>
        val compiled = compileAsync(build, "user")
        assert(build.awaitStarted())

        val exit = new ExitRun("--graceful", "--timeout", "30s")
        assert(awaitShuttingDown())
        // While waiting, the server refuses new compile requests (and doesn't block on them)
        val refusedOut = new ByteArrayOutputStream
        val refused = Cli.run(
          Cli.parse(
            Array("compile", "macros", "--config-dir", build.configDir.syntax),
            quietOptions(refusedOut)
          ),
          NoPool
        )
        assert(refused != ExitStatus.Ok)
        assert(new String(refusedOut.toByteArray).contains(GracefulExit.refusalMessage))
        assert(!compiled.isCompleted)
        assert(!exit.result.isCompleted)
        assertEquals(exit.recorded, Nil)

        build.release()
        assertEquals(Await.result(compiled, 60.seconds), ExitStatus.Ok)
        Await.result(exit.result, 60.seconds)
        assertEquals(exit.recorded, List("exit-code 0", "shutdown"))
      }
    }
  }

  test("graceful exit is forced when a compilation outlasts the wait limit") {
    withCleanState {
      val logger = new RecordingLogger(ansiCodesSupported = false)
      BlockingBuild(logger) { build =>
        val compiled = compileAsync(build, "user")
        assert(build.awaitStarted())

        val exit = new ExitRun("--graceful", "--timeout", "300ms")
        Await.result(exit.result, 30.seconds)
        assertEquals(exit.recorded, List("exit-code 2", "shutdown"))
        assert(!compiled.isCompleted)

        build.release()
        Await.result(compiled, 60.seconds)
      }
    }
  }

  test("graceful exit with no running compilation exits at once, cleanly") {
    withCleanState {
      val exit = new ExitRun("--graceful")
      Await.result(exit.result, 30.seconds)
      assertEquals(exit.recorded, List("exit-code 0", "shutdown"))
    }
  }

  test("plain exit and --soft shut down at once, without an exit code") {
    withCleanState {
      val plain = new ExitRun()
      Await.result(plain.result, 30.seconds)
      assertEquals(plain.recorded, List("shutdown"))
      assert(!GracefulExit.isShuttingDown)

      val soft = new ExitRun("--soft")
      Await.result(soft.result, 30.seconds)
      assertEquals(soft.recorded, List("shutdown"))
    }
  }

  test("an invalid --timeout is reported, and the server keeps running") {
    withCleanState {
      val exit = new ExitRun("--graceful", "--timeout", "soon")
      Await.result(exit.result, 30.seconds)
      assertEquals(exit.recorded, List("exit-code 1"))
      assert(!GracefulExit.isShuttingDown)
    }
  }
}
