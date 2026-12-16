package bloop.util

import java.nio.file.Files
import java.nio.file.Path

import scala.annotation.tailrec
import scala.concurrent.duration._

import bloop.io.AbsolutePath
import bloop.logging.RecordingLogger

/**
 * A build whose `user` project can't finish compiling until the test says so: compiling it runs
 * a macro that creates the `started` file, then waits (at most 60 seconds) for the `release`
 * file. Lets tests act while a compilation is running, without relying on timing.
 */
final case class BlockingBuild(
    workspace: AbsolutePath,
    configDir: AbsolutePath,
    macroProject: TestProject,
    userProject: TestProject,
    started: Path,
    releaseFile: Path
) {

  /** Waits, at most `timeout`, for the blocked compilation to start. */
  def awaitStarted(timeout: FiniteDuration = 30.seconds): Boolean = {
    val deadline = timeout.fromNow
    @tailrec def loop(): Boolean =
      if (Files.exists(started)) true
      else if (deadline.isOverdue()) false
      else { Thread.sleep(10); loop() }
    loop()
  }

  def release(): Unit = {
    if (!Files.exists(releaseFile)) Files.createFile(releaseFile)
    ()
  }
}

object BlockingBuild {
  def apply(logger: RecordingLogger)(testLogic: BlockingBuild => Unit): Unit = {
    TestUtil.withinWorkspace { workspace =>
      val started = workspace.resolve("compile-started").underlying
      val release = workspace.resolve("compile-release").underlying
      def literal(p: Path) = "\"" + p.toString.replace("\\", "\\\\") + "\""
      val macroProject = TestProject(
        workspace,
        "macros",
        List(
          s"""/main/scala/BlockMacro.scala
             |package macros
             |
             |import scala.reflect.macros.blackbox.Context
             |import scala.language.experimental.macros
             |
             |object BlockMacro {
             |  def block(): Unit = macro blockImpl
             |  def blockImpl(c: Context)(): c.Expr[Unit] = {
             |    import c.universe._
             |    val started = java.nio.file.Paths.get(${literal(started)})
             |    val release = java.nio.file.Paths.get(${literal(release)})
             |    java.nio.file.Files.write(started, Array.emptyByteArray)
             |    val deadline = System.currentTimeMillis() + 60000L
             |    while (!java.nio.file.Files.exists(release) && System.currentTimeMillis() < deadline)
             |      Thread.sleep(10L)
             |    reify { () }
             |  }
             |}
             |""".stripMargin
        )
      )
      val userProject = TestProject(
        workspace,
        "user",
        List(
          """/main/scala/User.scala
            |package user
            |
            |object User {
            |  macros.BlockMacro.block()
            |}
            |""".stripMargin
        ),
        List(macroProject)
      )
      val configDir = TestProject.populateWorkspace(workspace, List(macroProject, userProject))
      val build = BlockingBuild(workspace, configDir, macroProject, userProject, started, release)
      try testLogic(build)
      finally build.release()
    }
  }
}
