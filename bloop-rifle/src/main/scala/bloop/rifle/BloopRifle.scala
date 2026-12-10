package bloop.rifle

import bloop.rifle.internal.{Operations, Util}

import java.io.{ByteArrayOutputStream, OutputStream}
import java.nio.file.Path
import java.util.concurrent.ScheduledExecutorService

import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

object BloopRifle {

  /**
   * Checks whether a bloop server is running at this host / port.
   *
   * @param host
   * @param port
   * @param logger
   * @return
   *   Whether a server is running or not.
   */
  def check(
      config: BloopRifleConfig,
      logger: BloopRifleLogger
  ): Boolean = {
    def check() =
      Operations.check(
        config.address,
        logger
      )
    check()
  }

  /**
   * Starts a new bloop server.
   *
   * @param config
   * @param scheduler
   * @param logger
   * @return
   *   A future, that gets completed when the server is done starting (and can thus be used).
   */
  def startServer(
      config: BloopRifleConfig,
      scheduler: ScheduledExecutorService,
      logger: BloopRifleLogger,
      version: String,
      bloopJava: String
  ): Future[Unit] =
    config.classPath(version) match {
      case Left(ex) => Future.failed(new Exception("Error getting Bloop class path", ex))
      case Right(cp) =>
        logger.info("Starting compilation server")
        logger.debug(
          s"Starting Bloop $version at ${config.address.render} using JVM $bloopJava"
        )
        object IntValue {
          def unapply(s: String): Option[Int] =
            // no String.toIntOption in Scala 2.12.x
            try Some(s.toInt)
            catch {
              case _: NumberFormatException => None
            }
        }
        val bloopServerSupportsFileTruncating =
          version.takeWhile(c => c.isDigit || c == '.').split('.') match {
            case Array(IntValue(maj), IntValue(min), IntValue(patch), _ @_*) =>
              import scala.math.Ordering.Implicits._
              Seq(maj, min, patch) >= Seq(1, 4, 20)
            case _ =>
              false
          }

        Operations.startServer(
          config.address,
          bloopJava,
          config.javaOpts,
          cp,
          config.workingDir,
          scheduler,
          config.startCheckPeriod,
          config.startCheckTimeout,
          logger,
          bloopServerSupportsFileTruncating = bloopServerSupportsFileTruncating
        )
    }

  /**
   * Opens a BSP connection to a running bloop server.
   *
   * Starts a thread to read output from the nailgun connection, and another one to pass input to
   * it.
   *
   * @param logger
   * @return
   *   A [[BspConnection]] object, that can be used to close the connection.
   */
  def bsp(
      config: BloopRifleConfig,
      workingDir: Path,
      logger: BloopRifleLogger
  ): BspConnection = {

    val bspSocketOrPort = config.bspSocketOrPort.map(_()).getOrElse {
      BspConnectionAddress.Tcp("127.0.0.1", Util.randomPort())
    }

    val inOpt = config.bspStdin

    val out = config.bspStdout.getOrElse(OutputStream.nullOutputStream())
    val err = config.bspStderr.getOrElse(OutputStream.nullOutputStream())

    Operations.bsp(
      config.address,
      bspSocketOrPort,
      workingDir,
      inOpt,
      out,
      err,
      logger
    )
  }

  def exit(
      config: BloopRifleConfig,
      workingDir: Path,
      logger: BloopRifleLogger
  ): Int = {

    val out = config.bspStdout.getOrElse(OutputStream.nullOutputStream())
    val err = config.bspStderr.getOrElse(OutputStream.nullOutputStream())

    Operations.exit(
      config.address,
      workingDir,
      out,
      err,
      logger
    )
  }

  /**
   * Stops the server. With `gracefulTimeout`, it's a graceful exit: the server refuses new
   * compile requests and waits for the running ones, at most that long, before exiting
   * (`exit --graceful`). The returned exit code is then 0 if no compilation was running anymore,
   * 2 if the exit was forced, and [[ExitCodeUnknown]] if the server closed the connection
   * without one (servers that predate graceful exits exit at once).
   */
  def exit(
      config: BloopRifleConfig,
      workingDir: Path,
      logger: BloopRifleLogger,
      gracefulTimeout: Option[FiniteDuration],
      reason: Option[String]
  ): Int =
    gracefulTimeout match {
      case None => exit(config, workingDir, logger)
      case Some(_) =>
        val out = config.bspStdout.getOrElse(OutputStream.nullOutputStream())
        val err = config.bspStderr.getOrElse(OutputStream.nullOutputStream())
        try
          Operations.exit(
            config.address,
            workingDir,
            out,
            err,
            logger,
            exitArgs(gracefulTimeout, reason)
          )
        catch {
          case NonFatal(e) =>
            logger.debug("Connection closed during graceful exit, assuming the server exited", e)
            ExitCodeUnknown
        }
    }

  /** Exit code of a graceful exit whose server closed the connection without one. */
  val ExitCodeUnknown: Int = -1

  private[rifle] def exitArgs(
      gracefulTimeout: Option[FiniteDuration],
      reason: Option[String]
  ): Array[String] =
    gracefulTimeout match {
      case None => Array.empty
      case Some(timeout) =>
        Array("--graceful", "--timeout", s"${timeout.toMillis}ms") ++
          reason.toSeq.flatMap(r => Seq("--reason", r))
    }

  def getCurrentBloopVersion(
      config: BloopRifleConfig,
      logger: BloopRifleLogger,
      workdir: Path,
      scheduler: ScheduledExecutorService
  ): Either[BloopAboutFailure, BloopServerRuntimeInfo] =
    getCurrentBloopStatus(config, logger, workdir, scheduler).map(_.runtimeInfo)

  /**
   * Asks a running server for its status: with `bloop about --json` if the server supports it,
   * else from the text of `bloop about`, in which case only the runtime info is known.
   */
  def getCurrentBloopStatus(
      config: BloopRifleConfig,
      logger: BloopRifleLogger,
      workdir: Path,
      scheduler: ScheduledExecutorService
  ): Either[BloopAboutFailure, BloopServerStatus] = {
    val isRunning = BloopRifle.check(config, logger)

    if (isRunning) {
      def about(args: Array[String]): (Int, String) = {
        val bufferedOStream = new ByteArrayOutputStream
        val exitCode = Operations.about(
          config.address,
          workdir,
          bufferedOStream,
          OutputStream.nullOutputStream(),
          logger,
          scheduler,
          config.aboutTimeout,
          args
        )
        (exitCode, new String(bufferedOStream.toByteArray))
      }
      statusFrom(() => about(Array("--json")), () => about(Array.empty))
    } else
      Left(BloopNotRunning)
  }

  /** The status from `about --json`, falling back to the text of `about`. */
  private[rifle] def statusFrom(
      aboutJson: () => (Int, String),
      aboutText: () => (Int, String)
  ): Either[BloopAboutFailure, BloopServerStatus] = {
    val (jsonExitCode, jsonOutput) = aboutJson()
    val fromJson =
      if (jsonExitCode == 0) VersionUtil.parseBloopAboutJson(jsonOutput)
      else None
    fromJson match {
      case Some(status) => Right(status)
      case None =>
        val (_, textOutput) = aboutText()
        VersionUtil
          .parseBloopAbout(textOutput)
          .map(info => BloopServerStatus(info, None, None, None, None))
          .toRight(ParsingFailed(textOutput))
    }
  }

  sealed abstract class BloopAboutFailure extends Product with Serializable {
    def message: String
  }
  case object BloopNotRunning extends BloopAboutFailure {
    def message = "not running"
  }
  final case class ParsingFailed(bloopAboutOutput: String) extends BloopAboutFailure {
    def message = s"failed to parse output: '$bloopAboutOutput'"
  }

  final case class BloopServerRuntimeInfo(
      bloopVersion: BloopVersion,
      jvmVersion: Int,
      javaHome: String
  ) {
    def message: String =
      s"version $bloopVersion, JVM $jvmVersion under $javaHome"
  }

  /**
   * What a server says about itself. Only `runtimeInfo` is known for servers that don't support
   * `bloop about --json`.
   */
  final case class BloopServerStatus(
      runtimeInfo: BloopServerRuntimeInfo,
      pid: Option[Long],
      uptimeMillis: Option[Long],
      connectedBspClients: Option[Int],
      runningCompilations: Option[Int]
  ) {

    /** For example "3 connected BSP clients, 1 running compilation", if known. */
    def usage: Option[String] =
      for {
        clients <- connectedBspClients
        compilations <- runningCompilations
      } yield {
        def plural(n: Int, word: String) = if (n == 1) s"$n $word" else s"$n ${word}s"
        s"${plural(clients, "connected BSP client")}, ${plural(compilations, "running compilation")}"
      }
  }
}
