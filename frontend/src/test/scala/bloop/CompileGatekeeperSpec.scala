package bloop

import java.util.concurrent.ConcurrentLinkedQueue

import bloop.cli.ExitStatus
import bloop.engine.tasks.compilation.CompileGatekeeper
import bloop.logging.RecordingLogger
import bloop.util.TestProject
import bloop.util.TestUtil

object CompileGatekeeperSpec extends bloop.testing.BaseSuite {

  private def insideMapCompute(stack: Array[StackTraceElement]): Boolean =
    stack.exists { frame =>
      frame.getClassName == "java.util.concurrent.ConcurrentHashMap" &&
      frame.getMethodName.startsWith("compute")
    }

  test("no file system access while a map of running compilations is locked") {
    TestUtil.withinWorkspace { workspace =>
      val sources = List(
        """/main/scala/Foo.scala
          |class Foo
          """.stripMargin
      )
      val logger = new RecordingLogger(ansiCodesSupported = false)
      val `A` = TestProject(workspace, "a", sources)
      val state = loadState(workspace, List(`A`), logger)

      val checks = new ConcurrentLinkedQueue[Boolean]
      val former = CompileGatekeeper.classesDirCheckHook
      CompileGatekeeper.classesDirCheckHook =
        () => checks.add(insideMapCompute(Thread.currentThread().getStackTrace)): Unit
      try {
        val compiled = state.compile(`A`)
        assertExitStatus(compiled, ExitStatus.Ok)
        val secondCompiled = compiled.compile(`A`)
        assertExitStatus(secondCompiled, ExitStatus.Ok)
      } finally CompileGatekeeper.classesDirCheckHook = former

      import scala.collection.JavaConverters._
      val all = checks.asScala.toList
      assert(all.nonEmpty)
      assert(all.forall(inside => !inside))
    }
  }
}
