package bloop

import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Try
import scala.util.control.NoStackTrace

/**
 * State of an opt-in graceful exit (`exit --graceful [--timeout <duration>]`): the server refuses
 * new compile requests, waits for the running ones to finish, at most for the given time, then
 * exits. A plain `exit` doesn't go through this.
 */
object GracefulExit {

  /** Wait limit when `--graceful` is passed without `--timeout`. */
  val defaultTimeout: FiniteDuration = 30.seconds

  /** JSON-RPC error code of a BSP compile request refused while the server is shutting down. */
  val ShuttingDownErrorCode: Int = -32001

  val refusalMessage: String =
    "Bloop server is shutting down (graceful exit in progress); retry once it has exited"

  final class ServerShuttingDownException
      extends RuntimeException(refusalMessage)
      with NoStackTrace

  sealed abstract class Outcome(val exitCode: Int) extends Product with Serializable
  object Outcome {

    /** No compilation was running anymore when the server exited. */
    case object Clean extends Outcome(0)

    /** The wait limit passed while compilations were still running. */
    case object Forced extends Outcome(2)
  }

  /** Exit code of `exit --graceful` with invalid arguments (the server doesn't exit). */
  val InvalidArgumentsExitCode: Int = 1

  final case class Options(timeout: FiniteDuration, reason: Option[String])

  /**
   * Parses the arguments of `exit`, if they ask for a graceful exit. Returns `None` for a plain
   * exit (whatever other arguments are passed, as before).
   */
  def parseOptions(args: Seq[String]): Option[Either[String, Options]] =
    if (!args.contains("--graceful")) None
    else {
      @tailrec
      def loop(rest: List[String], acc: Options): Either[String, Options] =
        rest match {
          case Nil => Right(acc)
          case "--timeout" :: value :: tail =>
            parseDuration(value) match {
              case Some(d) => loop(tail, acc.copy(timeout = d))
              case None => Left(s"Invalid --timeout value: '$value' (expected e.g. 30s, 2m)")
            }
          case arg :: tail if arg.startsWith("--timeout=") =>
            loop(("--timeout" :: arg.stripPrefix("--timeout=") :: Nil) ++ tail, acc)
          case "--reason" :: value :: tail => loop(tail, acc.copy(reason = Some(value)))
          case arg :: tail if arg.startsWith("--reason=") =>
            loop(tail, acc.copy(reason = Some(arg.stripPrefix("--reason="))))
          case "--timeout" :: Nil => Left("Missing value for --timeout")
          case "--reason" :: Nil => Left("Missing value for --reason")
          case _ :: tail => loop(tail, acc) // --graceful, --soft, …
        }
      Some(loop(args.toList, Options(defaultTimeout, None)))
    }

  private def parseDuration(value: String): Option[FiniteDuration] = {
    val trimmed = value.trim
    val asSeconds =
      if (trimmed.nonEmpty && trimmed.forall(_.isDigit)) Try(trimmed.toLong.seconds).toOption
      else None
    asSeconds.orElse {
      Try(Duration(trimmed)).toOption.collect {
        case d: FiniteDuration if d >= Duration.Zero => d
      }
    }
  }

  private final case class InProgress(promise: Promise[Outcome], reason: Option[String])
  private val inProgress = new AtomicReference[InProgress](null)

  def isShuttingDown: Boolean = inProgress.get() != null

  /** Why the server is exiting, if a graceful exit is in progress and a reason was given. */
  def reason: Option[String] = Option(inProgress.get()).flatMap(_.reason)

  /** Fails if a graceful exit is in progress. Called after a compile request is counted. */
  def checkAcceptingCompilations(): Unit =
    if (isShuttingDown) throw new ServerShuttingDownException

  private val pollPeriod = 20.millis

  /**
   * Starts refusing compile requests, and waits until none is running, at most `timeout`. If a
   * graceful exit is already in progress, waits for its outcome instead. The boolean is true for
   * the call that started the exit.
   */
  def waitForCompilations(
      options: Options,
      runningCompilations: () => Int
  ): (Outcome, Boolean) = {
    val candidate = InProgress(Promise[Outcome](), options.reason)
    if (!inProgress.compareAndSet(null, candidate)) {
      val existing = inProgress.get()
      (Await.result(existing.promise.future, Duration.Inf), false)
    } else {
      val deadline = options.timeout.fromNow
      @tailrec
      def loop(): Outcome =
        if (runningCompilations() <= 0) Outcome.Clean
        else if (deadline.isOverdue()) Outcome.Forced
        else {
          Thread.sleep(math.min(pollPeriod.toMillis, math.max(1L, deadline.timeLeft.toMillis)))
          loop()
        }
      val outcome = loop()
      candidate.promise.success(outcome)
      (outcome, true)
    }
  }

  private[bloop] def resetForTests(): Unit = inProgress.set(null)
}
