package bloop

import java.io.ByteArrayOutputStream
import java.io.PrintStream

import scala.concurrent.duration._

import bloop.cli.CliOptions
import bloop.cli.ExitStatus
import bloop.engine.NoPool
import bloop.logging.RecordingLogger
import bloop.task.Task
import bloop.util.NailgunCommandTiming

object NailgunCommandTimingSpec extends bloop.testing.BaseSuite {

  test("quiet when a command neither waited nor ran long") {
    assertEquals(
      NailgunCommandTiming.message("about", 5.millis, 100.millis, longRunning = false),
      None
    )
  }

  test("reports a command that waited for the compute pool") {
    val msg = NailgunCommandTiming.message("about", 1500.millis, 20.millis, longRunning = false)
    assert(msg.exists(_.contains("'about'")))
    assert(msg.exists(_.contains("waited 1500 ms")))
    assert(msg.exists(_.contains("ran 20 ms")))
  }

  test("reports a command that ran long, unless it's a long-running session") {
    assert(
      NailgunCommandTiming.message("compile", 0.millis, 12.seconds, longRunning = false).isDefined
    )
    assertEquals(NailgunCommandTiming.message("bsp", 0.millis, 1.hour, longRunning = true), None)
    assert(NailgunCommandTiming.message("bsp", 2.seconds, 1.hour, longRunning = true).isDefined)
  }

  test("a Nailgun command's wait before it starts is written to the server output") {
    val serverOutput = new ByteArrayOutputStream
    val formerOutput = NailgunCommandTiming.output
    NailgunCommandTiming.output = () => new PrintStream(serverOutput, true)
    try {
      // As if the command had been received by Nailgun 2 seconds ago
      NailgunCommandTiming.commandReceived("about", System.nanoTime() - 2.seconds.toNanos)
      val logger = new RecordingLogger(ansiCodesSupported = false)
      val status =
        Cli.waitUntilEndOfWorld(CliOptions.default, NoPool, java.nio.file.Paths.get("."), logger)(
          Task.now(ExitStatus.Ok)
        )
      assertEquals(status, ExitStatus.Ok)
    } finally NailgunCommandTiming.output = formerOutput
    val written = new String(serverOutput.toByteArray)
    assert(written.contains("Nailgun command 'about' waited"))
    // The start time is consumed: a later command on the same thread isn't reported again
    assertEquals(NailgunCommandTiming.takeReceived(), None)
  }
}
