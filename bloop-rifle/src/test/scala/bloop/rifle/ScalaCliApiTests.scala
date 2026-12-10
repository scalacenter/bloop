package bloop.rifle

import bloop.rifle.internal.Operations
import ch.epfl.scala.bsp4j

import java.io.OutputStream
import java.nio.file.{Path, Paths}
import java.util.concurrent.{ExecutorService, ScheduledExecutorService}

import scala.concurrent.Future
import scala.concurrent.duration._

/**
 * Compile-time check that the bloop-rifle API used by Scala CLI keeps its shape, called the way
 * Scala CLI calls it. Nothing here is run.
 */
class ScalaCliApiTests extends munit.FunSuite {

  // Never called
  private def calls(
      config: BloopRifleConfig,
      logger: BloopRifleLogger,
      client: bsp4j.BuildClient,
      threads: BloopThreads,
      workspace: Path,
      scheduler: ScheduledExecutorService,
      jsonrpc: ExecutorService
  ): Unit = {
    val server: BloopServer =
      BloopServer.buildServer(
        config,
        "scala-cli",
        "1.0",
        workspace,
        workspace,
        client,
        threads,
        logger
      )
    val _: BuildServer = server.server
    server.shutdown()
    val _: BloopRifle.BloopServerRuntimeInfo = server.bloopInfo
    val _: (BspConnection, java.net.Socket, BloopRifle.BloopServerRuntimeInfo) =
      BloopServer.bsp(config, workspace, threads, logger, 100.millis, 10.seconds)
    val _: Boolean = BloopRifle.check(config, logger)
    val _: Int = BloopRifle.exit(config, workspace, logger)
    val _: Future[Unit] = BloopRifle.startServer(config, scheduler, logger, "2.0.0", "java")
    val _: Either[BloopRifle.BloopAboutFailure, BloopRifle.BloopServerRuntimeInfo] =
      BloopRifle.getCurrentBloopVersion(config, logger, workspace, scheduler)
    val _: BloopThreads = BloopThreads(jsonrpc, scheduler)
    val _: BloopThreads = BloopThreads.create()
    val _: Int = Operations.about(
      config.address,
      workspace,
      OutputStream.nullOutputStream(),
      OutputStream.nullOutputStream(),
      logger,
      scheduler
    )
    val _: Int = Operations.timeout(1.second, scheduler, logger)(0)
    val _: Boolean = Operations.check(config.address, logger)
    ()
  }

  test("BloopRifleConfig.default(...).copy(...) keeps working") {
    val config = BloopRifleConfig
      .default(BloopRifleConfig.Address.Tcp("127.0.0.1", 1), _ => Right(Nil), Paths.get("."))
      .copy(
        javaPath = "java",
        minimumBloopJvm = 17,
        retainedBloopVersion = BloopRifleConfig.AtLeast(BloopVersion("2.0.0")),
        period = 50.millis,
        timeout = 20.seconds
      )
    assert(config.gracefulExitTimeout.isEmpty)
    assert(calls _ != null)
  }
}
