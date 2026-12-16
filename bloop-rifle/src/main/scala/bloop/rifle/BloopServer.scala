package bloop.rifle

import ch.epfl.scala.bsp4j
import bloop.rifle.BuildServer
import bloop.rifle.bloop4j.BloopExtraBuildParams
import bloop.rifle.internal.{BuildInfo, ClosingBuildServer, RestartLock, ServerLifecycle}
import org.eclipse.lsp4j.jsonrpc

import java.io.IOException
import java.net.{ConnectException, Socket}
import java.nio.file.{Files, Path}
import java.util.concurrent.{
  ExecutionException,
  ExecutorService,
  Future => JFuture,
  ScheduledExecutorService,
  TimeoutException
}

import scala.annotation.tailrec
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

trait BloopServer {
  def server: BuildServer

  def shutdown(): Unit

  def bloopInfo: BloopRifle.BloopServerRuntimeInfo

  /**
   * Completed once the connection to the server is gone: the server closed it or exited, the
   * Nailgun `bsp` session ended, or [[shutdown]] was called. Requests still waiting for a response
   * at that point fail with a [[BloopServerConnectionClosedException]].
   */
  def closed: Future[Unit] = Future.never
}

object BloopServer {
  private final class BloopServerImpl(
      closingServer: ClosingBuildServer,
      listeningFuture: JFuture[Void],
      socket: Socket,
      conn: Option[BspConnection],
      val bloopInfo: BloopRifle.BloopServerRuntimeInfo
  ) extends BloopServer {
    private val closedPromise = Promise[Unit]()

    def server: BuildServer = closingServer.server
    override def closed: Future[Unit] = closedPromise.future

    def connectionClosed(reason: String, cause: Throwable): Unit =
      if (!closedPromise.isCompleted) {
        closingServer.connectionClosed(
          new BloopServerConnectionClosedException(
            s"Connection to the Bloop server was closed ($reason)",
            cause
          )
        )
        closedPromise.trySuccess(())
        ()
      }

    def shutdown(): Unit = {
      // Close the jsonrpc thread listening to input messages
      // First line makes jsonrpc discard the closed connection exception.
      listeningFuture.cancel(true)
      socket.close()
      conn.foreach(_.stop())
      connectionClosed("shut down by the client", null)
    }
  }

  /**
   * Sets up the JSON-RPC connection on an already opened socket, and watches it, so that
   * [[BloopServer.closed]] gets completed when it's gone. Doesn't send `build/initialize`.
   */
  private[rifle] def fromSocket(
      socket: Socket,
      conn: Option[BspConnection],
      buildClient: bsp4j.BuildClient,
      jsonrpcExecutor: ExecutorService,
      bloopInfo: BloopRifle.BloopServerRuntimeInfo
  ): BloopServer = {
    val launcher = new jsonrpc.Launcher.Builder[BuildServer]()
      .setExecutorService(jsonrpcExecutor)
      .setInput(socket.getInputStream)
      .setOutput(socket.getOutputStream)
      .setRemoteInterface(classOf[BuildServer])
      .setLocalService(buildClient)
      .create()
    val closingServer = new ClosingBuildServer(launcher.getRemoteProxy)

    val listening = launcher.startListening()
    val impl = new BloopServerImpl(closingServer, listening, socket, conn, bloopInfo)

    // The listener future ends when the input stream of the socket is closed
    val watcher = new Thread("bloop-rifle-bsp-connection-watcher") {
      setDaemon(true)
      override def run(): Unit = {
        val cause =
          try { listening.get(); null }
          catch {
            case e: ExecutionException => e.getCause
            case t: Throwable => t
          }
        impl.connectionClosed("BSP connection ended", cause)
      }
    }
    watcher.start()

    for (c <- conn)
      c.closed.onComplete { res =>
        impl.connectionClosed(s"Nailgun bsp session ended ($res)", null)
      }(ExecutionContext.parasitic)

    impl
  }

  /** Name of the lock file, in the daemon directory, held while deciding on a restart. */
  private[rifle] val restartLockFileName = "restart.lock"

  /** How long to wait for another client deciding on (and doing) a restart. */
  private[rifle] def restartLockTimeout(config: BloopRifleConfig): FiniteDuration =
    config.startCheckTimeout + config.startTimeoutMargin +
      config.gracefulExitTimeout.getOrElse(Duration.Zero)

  private def ensureBloopRunning(
      config: BloopRifleConfig,
      startServerChecksPool: ScheduledExecutorService,
      logger: BloopRifleLogger
  ): BloopRifle.BloopServerRuntimeInfo = {
    val workdir = Path.of(".").toAbsolutePath.normalize()
    val ops = new ServerLifecycle.Ops {
      def isRunning(): Boolean = BloopRifle.check(config, logger)
      @volatile private var usage = Option.empty[String]
      override def lastUsage: Option[String] = usage
      def about() = {
        val status =
          BloopRifle.getCurrentBloopStatus(config, logger, workdir, startServerChecksPool)
        usage = status.toOption.flatMap(_.usage)
        status.map(_.runtimeInfo)
      }
      def exit(reason: String): Unit =
        config.gracefulExitTimeout match {
          case None =>
            BloopRifle.exit(config, workdir, logger)
            ()
          case Some(timeout) =>
            logger.info(s"Waiting at most $timeout for running compilations before restarting")
            val code = BloopRifle.exit(config, workdir, logger, Some(timeout), Some(reason))
            if (code == 2)
              logger.info(
                s"Compilations were still running after $timeout, the Bloop server exit was forced"
              )
            // The server exits right after answering, don't start the new one before
            val deadline = (config.startTimeoutMargin max 10.seconds).fromNow
            while (BloopRifle.check(config, logger) && deadline.hasTimeLeft())
              Thread.sleep(config.startCheckPeriod.toMillis)
        }
      def start(version: String, javaPath: String): Unit = {
        val fut = BloopRifle.startServer(
          config,
          startServerChecksPool,
          logger,
          version,
          javaPath
        )
        Await.result(fut, config.startCheckTimeout + config.startTimeoutMargin)
      }
      override def withRestartLock[T](body: => T): T =
        config.address match {
          case addr: BloopRifleConfig.Address.DomainSocket =>
            RestartLock.withLock(
              addr.path.resolve(restartLockFileName),
              restartLockTimeout(config),
              logger
            )(body)
          case _: BloopRifleConfig.Address.Tcp =>
            // No daemon directory to put a lock in, keep the former behaviour
            body
        }
    }
    ServerLifecycle.ensureRunning(config, ops, logger)
  }

  private def connect(
      conn: BspConnection,
      period: FiniteDuration,
      timeout: FiniteDuration
  ): Socket = {

    @tailrec
    def create(stopAt: Long): Socket = {
      val maybeSocket =
        try Right(conn.openSocket(period, timeout))
        catch {
          case e: ConnectException => Left(e)
        }
      maybeSocket match {
        case Right(socket) => socket
        case Left(e) =>
          if (System.currentTimeMillis() >= stopAt)
            throw new IOException(s"Can't connect to ${conn.address}", e)
          else {
            Thread.sleep(period.toMillis)
            create(stopAt)
          }
      }
    }

    create(System.currentTimeMillis() + timeout.toMillis)
  }

  def bsp(
      config: BloopRifleConfig,
      workspace: Path,
      threads: BloopThreads,
      logger: BloopRifleLogger,
      period: FiniteDuration,
      timeout: FiniteDuration
  ): (BspConnection, Socket, BloopRifle.BloopServerRuntimeInfo) = {

    val bloopInfo = ensureBloopRunning(config, threads.startServerChecks, logger)

    logger.debug("Opening BSP connection with bloop")
    Files.createDirectories(workspace.resolve(".bloop"))
    val conn = BloopRifle.bsp(
      config,
      workspace,
      logger
    )
    logger.debug(s"Bloop BSP connection waiting at ${conn.address}")

    val socket = connect(conn, period, timeout)

    logger.debug(s"Connected to Bloop via BSP at ${conn.address}")

    (conn, socket, bloopInfo)
  }

  def buildServer(
      config: BloopRifleConfig,
      clientName: String,
      clientVersion: String,
      workspace: Path,
      classesDir: Path,
      buildClient: bsp4j.BuildClient,
      threads: BloopThreads,
      logger: BloopRifleLogger
  ): BloopServer = {

    val (conn, socket, bloopInfo) =
      bsp(config, workspace, threads, logger, config.period, config.timeout)

    logger.debug(s"Connected to Bloop via BSP at ${conn.address}")

    // A lost connection is detected when the JSON-RPC input stream ends (end of stream on the
    // socket) or when the Nailgun bsp session ends, see fromSocket.
    val bloopServer = fromSocket(socket, Some(conn), buildClient, threads.jsonrpc, bloopInfo)
    val server = bloopServer.server

    val initParams = new bsp4j.InitializeBuildParams(
      clientName,
      clientVersion,
      BuildInfo.bspVersion,
      workspace.toUri.toASCIIString,
      new bsp4j.BuildClientCapabilities(List("scala", "java").asJava)
    )
    val bloopExtraParams = new BloopExtraBuildParams
    bloopExtraParams.setClientClassesRootDir(classesDir.toUri.toASCIIString)
    bloopExtraParams.setOwnsBuildFiles(true)
    initParams.setData(bloopExtraParams)
    logger.debug("Sending buildInitialize BSP command to Bloop")
    try server.buildInitialize(initParams).get(config.initTimeout.length, config.initTimeout.unit)
    catch {
      case ex: TimeoutException =>
        throw new Exception("Timeout while waiting for buildInitialize response", ex)
    }

    server.onBuildInitialized()
    bloopServer
  }

  def withBuildServer[T](
      config: BloopRifleConfig,
      clientName: String,
      clientVersion: String,
      workspace: Path,
      classesDir: Path,
      buildClient: bsp4j.BuildClient,
      threads: BloopThreads,
      logger: BloopRifleLogger
  )(f: BloopServer => T): T = {
    var server: BloopServer = null
    try {
      server = buildServer(
        config,
        clientName,
        clientVersion,
        workspace,
        classesDir,
        buildClient,
        threads,
        logger
      )
      f(server)
    }
    // format: off
    finally {
      if (server != null)
        server.shutdown()
    }
    // format: on
  }
}
