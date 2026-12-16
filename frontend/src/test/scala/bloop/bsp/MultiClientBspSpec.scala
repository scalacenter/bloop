package bloop.bsp

import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._

import ch.epfl.scala.bsp

import bloop.BloopServer
import bloop.GracefulExit
import bloop.cli.BspProtocol
import bloop.engine.ExecutionContext
import bloop.logging.BspClientLogger
import bloop.logging.RecordingLogger
import bloop.util.BlockingBuild
import bloop.util.ServerStatus
import bloop.util.TestUtil

/**
 * Several BSP clients sharing one server, the way several Scala CLI processes do: each on its own
 * workspace, compiling at the same time, and a graceful exit while one of them compiles.
 */
object MultiClientBspSpec extends BspBaseSuite {
  override val protocol: BspProtocol = BspProtocol.Local

  private def eventually(timeout: FiniteDuration = 30.seconds)(cond: => Boolean): Boolean = {
    val deadline = timeout.fromNow
    while (!cond && deadline.hasTimeLeft()) Thread.sleep(10)
    cond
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

  private def connect(
      build: BlockingBuild,
      logger: RecordingLogger,
      io: monix.execution.Scheduler
  ): UnmanagedBspTestState = {
    val state = TestUtil.loadTestProject(build.configDir.underlying, logger)
    openBspConnection(
      state,
      () => createBspCommand(build.configDir),
      build.configDir,
      new BspClientLogger(logger),
      userIOScheduler = Some(io)
    )
  }

  test("BSP clients on different workspaces compile at the same time") {
    val loggers = List.fill(3)(new RecordingLogger(ansiCodesSupported = false))
    BlockingBuild(loggers(0)) { build1 =>
      BlockingBuild(loggers(1)) { build2 =>
        BlockingBuild(loggers(2)) { build3 =>
          val builds = List(build1, build2, build3)
          withIoScheduler { io =>
            val connections = builds.zip(loggers).map { case (b, l) => connect(b, l, io) }
            try {
              val states = connections.map(_.toUnsafeManagedState)
              val compiles = builds.zip(states).map {
                case (build, state) =>
                  state
                    .compileTask(build.userProject, None, true, None)
                    .runAsync(ExecutionContext.ioScheduler)
              }
              // All three are compiling at once: none can finish before it's released
              builds.foreach(b => assert(b.awaitStarted()))
              assertEquals(ServerStatus.current().runningCompilations, 3)
              assert(compiles.forall(!_.isCompleted))

              builds.foreach(_.release())
              val results = compiles.map(c => Await.result(c, 60.seconds))
              assert(results.forall(_.lastBspStatus == bsp.StatusCode.Ok))
              builds.zip(results).foreach {
                case (build, result) =>
                  assertValidCompilationState(result, List(build.macroProject, build.userProject))
              }
            } finally {
              builds.foreach(_.release())
              connections.foreach(_.simulateClientDroppingOut())
            }
          }
        }
      }
    }
  }

  test(
    "graceful exit while a BSP client compiles: the compile completes, then the client is told"
  ) {
    try {
      val logger = new RecordingLogger(ansiCodesSupported = false)
      BlockingBuild(logger) { build =>
        withIoScheduler { io =>
          val connection = connect(build, logger, io)
          try {
            val state = connection.toUnsafeManagedState
            val compile = state
              .compileTask(build.userProject, None, true, None)
              .runAsync(ExecutionContext.ioScheduler)
            assert(build.awaitStarted())

            val events = new ConcurrentLinkedQueue[String]
            import scala.concurrent.ExecutionContext.Implicits.global
            val exit = Future {
              BloopServer.exitCommand(
                Array("--graceful", "--timeout", "30s", "--reason", "restart requested"),
                sendExitCode = code => { events.add(s"exit-code $code"); () },
                shutdown = () => { events.add("shutdown"); () }
              )
            }
            assert(eventually()(GracefulExit.isShuttingDown))
            assert(!exit.isCompleted)

            build.release()
            val compiled = Await.result(compile, 60.seconds)
            assertEquals(compiled.lastBspStatus, bsp.StatusCode.Ok)
            Await.result(exit, 60.seconds)

            import scala.collection.JavaConverters._
            assertEquals(events.asScala.toList, List("exit-code 0", "shutdown"))
            assert(
              eventually()(
                logger.warnings.exists(_.contains("Bloop server is exiting: restart requested."))
              )
            )
            assert(eventually()(BspServer.connectedClientsCount == 0))
          } finally connection.simulateClientDroppingOut()
        }
      }
    } finally GracefulExit.resetForTests()
  }
}
