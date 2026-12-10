package bloop.rifle.internal

import bloop.rifle.BloopRifle.{BloopAboutFailure, BloopNotRunning, BloopServerRuntimeInfo, ParsingFailed}
import bloop.rifle.BloopRifleConfig.{AtLeast, Strict}
import bloop.rifle.{BloopRifleConfig, BloopRifleLogger, BloopVersion}

import java.nio.file.Paths

import scala.concurrent.duration._

/**
 * Decides whether a running Bloop server can be used as is, or has to be (re)started. The
 * actual operations are passed as [[ServerLifecycle.Ops]], so that the decision can be tested
 * without real servers.
 */
private[rifle] object ServerLifecycle {

  trait Ops {
    def isRunning(): Boolean
    def about(): Either[BloopAboutFailure, BloopServerRuntimeInfo]
    def exit(reason: String): Unit
    def start(version: String, javaPath: String): Unit
    def pause(duration: FiniteDuration): Unit = Thread.sleep(duration.toMillis)
  }

  /**
   * How many times `about` is asked before giving up on parsing its reply. A server that
   * answers at all is running, so after that it's kept rather than restarted.
   */
  val aboutAttempts = 3
  val aboutRetryDelay: FiniteDuration = 200.millis

  final case class ResolvedBloopParameters(
      bloopVersion: BloopVersion,
      jvmRelease: Int,
      javaPath: String
  )

  def resolveBloopInfo(
      bloopInfo: BloopServerRuntimeInfo,
      config: BloopRifleConfig
  ): ResolvedBloopParameters = {
    val bloopV: BloopVersion = config.retainedBloopVersion match {
      case AtLeast(version) =>
        val ord = Ordering.fromLessThan[BloopVersion](_ isOlderThan _)
        Seq(bloopInfo.bloopVersion, version).max(ord)
      case Strict(version) => version
    }
    val jvmV = List(bloopInfo.jvmVersion, config.minimumBloopJvm).max
    val bloopInfoJava = Paths.get(bloopInfo.javaHome, "bin", "java").toString()
    val expectedJava = if (jvmV >= bloopInfo.jvmVersion) config.javaPath else bloopInfoJava
    ResolvedBloopParameters(bloopV, jvmV, expectedJava)
  }

  /** Runs `about`, asking again when its reply can't be parsed. */
  def aboutWithRetries(
      ops: Ops,
      logger: BloopRifleLogger
  ): Either[BloopAboutFailure, BloopServerRuntimeInfo] = {
    def loop(attempt: Int): Either[BloopAboutFailure, BloopServerRuntimeInfo] =
      ops.about() match {
        case Left(ParsingFailed(output)) if attempt < aboutAttempts =>
          logger.debug(
            s"Could not parse the reply of 'bloop about' (attempt $attempt/$aboutAttempts), " +
              s"asking again in $aboutRetryDelay:\n$output"
          )
          ops.pause(aboutRetryDelay)
          loop(attempt + 1)
        case other => other
      }
    loop(1)
  }

  /**
   * What is returned when the server is kept but its `about` reply couldn't be parsed: the values
   * the caller asked for, as nothing better is known.
   */
  private def assumedInfo(config: BloopRifleConfig): BloopServerRuntimeInfo =
    BloopServerRuntimeInfo(
      bloopVersion = config.retainedBloopVersion.version,
      jvmVersion = config.minimumBloopJvm,
      javaHome = "unknown"
    )

  private def keepUnparseable(
      config: BloopRifleConfig,
      output: String,
      logger: BloopRifleLogger
  ): BloopServerRuntimeInfo = {
    logger.info(
      s"Warning: could not parse the reply of 'bloop about' after $aboutAttempts attempts. " +
        "Keeping the running Bloop server, assuming it is Bloop " +
        s"${config.retainedBloopVersion.version.raw} on JVM ${config.minimumBloopJvm}. " +
        s"Reply was:\n$output"
    )
    assumedInfo(config)
  }

  def ensureRunning(
      config: BloopRifleConfig,
      ops: Ops,
      logger: BloopRifleLogger
  ): BloopServerRuntimeInfo =
    aboutWithRetries(ops, logger) match {
      case Left(ParsingFailed(output)) if ops.isRunning() =>
        keepUnparseable(config, output, logger)
      case bloopInfo =>
        decideAndRestart(config, bloopInfo, ops, logger)
    }

  private def decideAndRestart(
      config: BloopRifleConfig,
      bloopInfo: Either[BloopAboutFailure, BloopServerRuntimeInfo],
      ops: Ops,
      logger: BloopRifleLogger
  ): BloopServerRuntimeInfo = {
    val isRunning = ops.isRunning()
    val ResolvedBloopParameters(expectedBloopVersion, expectedBloopJvmRelease, javaPath) =
      bloopInfo match {
        case Left(error) =>
          error match {
            case BloopNotRunning =>
            case ParsingFailed(bloopAboutOutput) =>
              logger.info(s"Failed to parse output of 'bloop about':\n$bloopAboutOutput")
          }
          ResolvedBloopParameters(
            config.retainedBloopVersion.version,
            config.minimumBloopJvm,
            config.javaPath
          )
        case Right(value) => resolveBloopInfo(value, config)
      }
    val bloopVersionIsOk = bloopInfo.exists(_.bloopVersion == expectedBloopVersion)
    val bloopJvmIsOk = bloopInfo.exists(_.jvmVersion == expectedBloopJvmRelease)
    val isOk = bloopVersionIsOk && bloopJvmIsOk && bloopInfo.isRight

    bloopInfo match {
      case Right(info) if isOk => info
      case _ =>
        val status = bloopInfo.fold(_.message, _.message)
        logger.debug(s"Bloop daemon status: $status")
        if (isRunning) ops.exit(status)
        ops.start(expectedBloopVersion.raw, javaPath)

        aboutWithRetries(ops, logger) match {
          case Right(info) => info
          case Left(ParsingFailed(output)) => keepUnparseable(config, output, logger)
          case Left(e) =>
            throw new RuntimeException(s"Fatal error, could not spawn Bloop: ${e.message}")
        }
    }
  }
}
