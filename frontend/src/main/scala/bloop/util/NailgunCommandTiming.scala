package bloop.util

import java.io.PrintStream

import scala.concurrent.duration._
import scala.util.Try

/**
 * Times Nailgun commands on the server: how long a command waited between being received and
 * starting to run on the compute pool, and how long it ran. Commands above a threshold are
 * reported on the server output (`bloop.nailgun.slow-wait-threshold`, default 1s, and
 * `bloop.nailgun.slow-run-threshold`, default 10s). For long-running sessions (`bsp`), only the
 * wait is reported.
 */
object NailgunCommandTiming {

  private def durationProp(name: String, default: FiniteDuration): FiniteDuration =
    sys.props
      .get(name)
      .flatMap(s => Try(Duration(s.trim)).toOption)
      .collect { case d: FiniteDuration => d }
      .getOrElse(default)

  lazy val waitThreshold: FiniteDuration =
    durationProp("bloop.nailgun.slow-wait-threshold", 1.second)
  lazy val runThreshold: FiniteDuration =
    durationProp("bloop.nailgun.slow-run-threshold", 10.seconds)

  /** Where reports go. `System.err` is the server output, Nailgun doesn't redirect it. */
  @volatile private[bloop] var output: () => PrintStream = () => System.err

  private final case class Received(command: String, nanoTime: Long)

  // Set on the Nailgun session thread, which then runs the command synchronously
  private val received = new ThreadLocal[Received]

  def commandReceived(command: String, nanoTime: Long = System.nanoTime()): Unit =
    received.set(Received(command, nanoTime))

  /** The command received on this thread and when, if any. Can only be taken once. */
  def takeReceived(): Option[(String, Long)] = {
    val value = Option(received.get())
    received.remove()
    value.map(r => (r.command, r.nanoTime))
  }

  def isLongRunning(command: String): Boolean = command == "bsp"

  def message(
      command: String,
      waited: FiniteDuration,
      ran: FiniteDuration,
      longRunning: Boolean
  ): Option[String] = {
    val slowWait = waited >= waitThreshold
    val slowRun = !longRunning && ran >= runThreshold
    if (slowWait || slowRun)
      Some(
        s"Nailgun command '$command' waited ${waited.toMillis} ms before starting, " +
          s"ran ${ran.toMillis} ms" + (if (longRunning) " (long-running session)" else "")
      )
    else None
  }

  def report(command: String, receivedNanos: Long, startNanos: Long, endNanos: Long): Unit =
    message(
      command,
      (startNanos - receivedNanos).max(0L).nanos,
      (endNanos - startNanos).max(0L).nanos,
      isLongRunning(command)
    ).foreach(msg => output().println(msg))
}
