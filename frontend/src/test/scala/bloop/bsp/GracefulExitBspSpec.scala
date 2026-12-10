package bloop.bsp

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._

import ch.epfl.scala.bsp
import ch.epfl.scala.bsp.endpoints

import bloop.BloopServer
import bloop.Cli
import bloop.GracefulExit
import bloop.cli.BspProtocol
import bloop.cli.CommonOptions
import bloop.cli.ExitStatus
import bloop.engine.NoPool
import bloop.logging.BspClientLogger
import bloop.logging.RecordingLogger
import bloop.util.BlockingBuild
import bloop.util.TestUtil

import jsonrpc4s.RpcFailure
import jsonrpc4s.RpcSuccess

object GracefulExitBspSpec extends BspBaseSuite {
  override val protocol: BspProtocol = BspProtocol.Local
  import scala.concurrent.ExecutionContext.Implicits.global

  private def eventually(timeout: FiniteDuration = 30.seconds)(cond: => Boolean): Boolean = {
    val deadline = timeout.fromNow
    while (!cond && deadline.hasTimeLeft()) Thread.sleep(10)
    cond
  }

  private def exitAsync(args: String*): (Future[Unit], ConcurrentLinkedQueue[String]) = {
    val events = new ConcurrentLinkedQueue[String]
    val done = Future {
      BloopServer.exitCommand(
        args.toArray,
        sendExitCode = code => { events.add(s"exit-code $code"); () },
        shutdown = () => { events.add("shutdown"); () }
      )
    }
    (done, events)
  }

  /**
   * Each connection gets its own IO scheduler: a connection keeps two of its threads blocked
   * reading (client and server sides), so several connections would starve the shared one.
   */
  private def withIoScheduler[T](f: monix.execution.Scheduler => T): T = {
    val pool = java.util.concurrent.Executors.newCachedThreadPool { (r: Runnable) =>
      val t = new Thread(r, "bsp-test-io")
      t.setDaemon(true)
      t
    }
    // Not shut down at the end: the server side still schedules clean-ups on it. Idle threads
    // of a cached pool end by themselves.
    f(monix.execution.Scheduler(pool, monix.execution.ExecutionModel.AlwaysAsyncExecution))
  }

  private def withCleanState[T](f: => T): T =
    try f
    finally GracefulExit.resetForTests()

  test("connected BSP clients are told why the server exits, then disconnected") {
    withCleanState {
      val logger = new RecordingLogger(ansiCodesSupported = false)
      BlockingBuild(logger) { build =>
        build.release() // nothing to block here
        val state = TestUtil.loadTestProject(build.configDir.underlying, logger)
        withIoScheduler { io =>
          val connection = openBspConnection(
            state,
            () => createBspCommand(build.configDir),
            build.configDir,
            new BspClientLogger(logger),
            userIOScheduler = Some(io)
          )
          try {
            assert(eventually()(BspServer.connectedClientsCount == 1))
            val (exit, events) = exitAsync("--graceful", "--reason", "a client needs JVM 25")
            Await.result(exit, 30.seconds)

            val expected =
              "Bloop server is exiting: a client needs JVM 25. Reconnect to start a new server."
            assert(eventually()(logger.warnings.exists(_.contains(expected))))
            assert(eventually()(BspServer.connectedClientsCount == 0))
            import scala.collection.JavaConverters._
            assertEquals(events.asScala.toList, List("exit-code 0", "shutdown"))
          } finally connection.simulateClientDroppingOut()
        }
      }
    }
  }

  test("a BSP compile request during a graceful exit gets a clear error") {
    withCleanState {
      val logger = new RecordingLogger(ansiCodesSupported = false)
      BlockingBuild(logger) { build =>
        val out = new PrintStream(new ByteArrayOutputStream)
        val cliCompile = Future {
          val action = Cli.parse(
            Array("compile", "user", "--config-dir", build.configDir.syntax),
            CommonOptions.default.copy(out = out, err = out)
          )
          Cli.run(action, NoPool)
        }
        assert(build.awaitStarted())

        val state = TestUtil.loadTestProject(build.configDir.underlying, logger)
        withIoScheduler { io =>
          val connection = openBspConnection(
            state,
            () => createBspCommand(build.configDir),
            build.configDir,
            new BspClientLogger(logger),
            userIOScheduler = Some(io)
          )
          try {
            val managed = connection.toUnsafeManagedState
            val (exit, _) = exitAsync("--graceful", "--timeout", "30s")
            assert(eventually()(GracefulExit.isShuttingDown))

            val target = managed.findBuildTarget(build.macroProject)
            val request = managed.client0.request(
              endpoints.BuildTarget.compile,
              Some(bsp.CompileParams(List(target.id), None, None)),
              Map.empty
            )
            TestUtil.await(30.seconds)(request) match {
              case RpcFailure(_, error) =>
                assertEquals(error.error.code.value, GracefulExit.ShuttingDownErrorCode)
                assertEquals(error.error.message, GracefulExit.refusalMessage)
              case RpcSuccess(value, _) => fail(s"Compile request wasn't refused: $value")
            }

            build.release()
            assertEquals(Await.result(cliCompile, 60.seconds), ExitStatus.Ok)
            Await.result(exit, 60.seconds)
          } finally connection.simulateClientDroppingOut()
        }
      }
    }
  }
}
