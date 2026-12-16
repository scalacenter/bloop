package bloop.util

import java.lang.management.ManagementFactory

import bloop.bsp.BspServer
import bloop.engine.tasks.CompileTask

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.core.WriterConfig
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import com.github.plokhotnyuk.jsoniter_scala.core.writeToString
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker

/**
 * The state of the server, printed by `bloop about --json`, for programs (bloop-rifle) that
 * would otherwise parse the human-readable `about` text. Fields may be added; programs should
 * ignore the ones they don't know.
 */
final case class ServerStatus(
    bloopVersion: String,
    jvmVersion: String,
    javaHome: String,
    pid: Long,
    uptimeMillis: Long,
    connectedBspClients: Int,
    runningCompilations: Int
)

object ServerStatus {
  implicit val codec: JsonValueCodec[ServerStatus] = JsonCodecMaker.make

  def current(): ServerStatus =
    ServerStatus(
      bloopVersion = bloop.internal.build.BuildInfo.version,
      jvmVersion = JavaRuntime.version,
      javaHome = JavaRuntime.home.syntax,
      pid = ProcessHandle.current().pid(),
      uptimeMillis = ManagementFactory.getRuntimeMXBean.getUptime,
      connectedBspClients = BspServer.connectedClientsCount,
      runningCompilations = CompileTask.runningCompilations
    )

  def toJson(status: ServerStatus): String =
    writeToString(status, WriterConfig.withIndentionStep(2))

  def fromJson(json: String): ServerStatus =
    readFromString[ServerStatus](json)
}
