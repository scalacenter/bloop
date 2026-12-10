package bloop.rifle.internal

import bloop.rifle.BloopRifle.{
  BloopAboutFailure,
  BloopNotRunning,
  BloopServerRuntimeInfo,
  ParsingFailed
}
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

    /** Who uses the server, from the latest `about`, if known. */
    def lastUsage: Option[String] = None

    /** Runs the decision to restart the server, and the restart, under a lock. */
    def withRestartLock[T](body: => T): T = body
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

  /** What to do to get a usable server. */
  final case class RestartPlan(
      status: String,
      stopRunning: Boolean,
      version: BloopVersion,
      javaPath: String,
      reasons: Seq[String] = Nil
  ) {
    def reason: String =
      if (reasons.isEmpty) status else reasons.mkString(", ")
  }

  /**
   * Either the server can be used as is (`Right`, with its runtime info), or it has to be
   * (re)started (`Left`).
   */
  def decide(
      config: BloopRifleConfig,
      bloopInfo: Either[BloopAboutFailure, BloopServerRuntimeInfo],
      ops: Ops,
      logger: BloopRifleLogger
  ): Either[RestartPlan, BloopServerRuntimeInfo] =
    bloopInfo match {
      case Left(ParsingFailed(output)) if ops.isRunning() =>
        Right(keepUnparseable(config, output, logger))
      case _ =>
        val isRunning = ops.isRunning()
        val ResolvedBloopParameters(expectedBloopVersion, expectedBloopJvmRelease, javaPath) =
          bloopInfo match {
            case Left(_) =>
              ResolvedBloopParameters(
                config.retainedBloopVersion.version,
                config.minimumBloopJvm,
                config.javaPath
              )
            case Right(value) => resolveBloopInfo(value, config)
          }
        bloopInfo match {
          case Right(info)
              if info.bloopVersion == expectedBloopVersion &&
                info.jvmVersion == expectedBloopJvmRelease =>
            Right(info)
          case _ =>
            val reasons = bloopInfo match {
              case Right(info) =>
                val versionReason =
                  if (info.bloopVersion == expectedBloopVersion) Nil
                  else
                    Seq(
                      s"Bloop ${info.bloopVersion.raw} is running, ${expectedBloopVersion.raw} is required"
                    )
                val jvmReason =
                  if (info.jvmVersion == expectedBloopJvmRelease) Nil
                  else
                    Seq(
                      s"it runs on JVM ${info.jvmVersion}, JVM $expectedBloopJvmRelease is required"
                    )
                versionReason ++ jvmReason
              case Left(_) => Nil
            }
            Left(
              RestartPlan(
                bloopInfo.fold(_.message, _.message),
                isRunning,
                expectedBloopVersion,
                javaPath,
                reasons
              )
            )
        }
    }

  def ensureRunning(
      config: BloopRifleConfig,
      ops: Ops,
      logger: BloopRifleLogger
  ): BloopServerRuntimeInfo =
    decide(config, aboutWithRetries(ops, logger), ops, logger) match {
      case Right(info) => info
      case Left(_) =>
        ops.withRestartLock {
          // Another client may have restarted the server while we were waiting for the lock
          decide(config, aboutWithRetries(ops, logger), ops, logger) match {
            case Right(info) =>
              logger.debug("Bloop server was restarted by another client, using it")
              info
            case Left(plan) => restart(config, plan, ops, logger)
          }
        }
    }

  private def restart(
      config: BloopRifleConfig,
      plan: RestartPlan,
      ops: Ops,
      logger: BloopRifleLogger
  ): BloopServerRuntimeInfo = {
    logger.debug(s"Bloop daemon status: ${plan.status}")
    if (plan.stopRunning) {
      val usage = ops.lastUsage.fold("")(u => s" (it has $u)")
      logger.info(s"Restarting the running Bloop server: ${plan.reason}$usage")
      ops.exit(plan.reason)
    }
    ops.start(plan.version.raw, plan.javaPath)

    aboutWithRetries(ops, logger) match {
      case Right(info) => info
      case Left(ParsingFailed(output)) => keepUnparseable(config, output, logger)
      case Left(e) =>
        throw new RuntimeException(s"Fatal error, could not spawn Bloop: ${e.message}")
    }
  }
}
