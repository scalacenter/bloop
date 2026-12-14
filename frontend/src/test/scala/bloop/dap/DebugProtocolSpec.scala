package bloop.dap

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import ch.epfl.scala.bsp

import bloop.config.Config
import bloop.logging.RecordingLogger
import bloop.util.TestProject
import bloop.util.TestUtil

import com.github.plokhotnyuk.jsoniter_scala.core._
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import jsonrpc4s.RawJson

object DebugProtocolSpec extends DebugBspBaseSuite {
  test("starts a debug session") {
    TestUtil.withinWorkspace { workspace =>
      val main =
        """|/main/scala/Main.scala
           |object Main {
           |  def main(args: Array[String]): Unit = {
           |    println("Hello, World!")
           |  }
           |}
           |""".stripMargin

      val logger = new RecordingLogger(ansiCodesSupported = false)
      val project = TestProject(workspace, "p", List(main))

      loadBspState(workspace, List(project), logger) { state =>
        val output = state.withDebugSession(project, mainClassParams("Main")) { client =>
          for {
            _ <- client.initialize()
            _ <- client.launch(noDebug = true)
            _ <- client.configurationDone()
            _ <- client.exited
            _ <- client.terminated
            output <- client.blockForAllOutput
          } yield output
        }

        assertNoDiff(output, "Hello, World!\n")
      }
    }
  }

  test("starts a debug session with environment variables") {
    TestUtil.withinWorkspace { workspace =>
      val main =
        """|/main/scala/Main.scala
           |object Main {
           |  def main(args: Array[String]): Unit = {
           |    println(args(0))
           |    print(sys.props("world"))
           |    print(sys.env("EXCL"))
           |  }
           |}
           |""".stripMargin

      val logger = new RecordingLogger(ansiCodesSupported = false)
      val project = TestProject(workspace, "p", List(main))

      loadBspState(workspace, List(project), logger) { state =>
        val params = mainClassParams(
          "Main",
          arguments = List("hello"),
          jvmOptions = List("-J-Dworld=world"),
          environmentVariables = Some(List("EXCL=!"))
        )
        val output = state.withDebugSession(project, params) { client =>
          for {
            _ <- client.initialize()
            _ <- client.launch(noDebug = true)
            _ <- client.configurationDone()
            _ <- client.exited
            _ <- client.terminated
            output <- client.blockForAllOutput
          } yield output
        }

        assertNoDiff(
          output.linesIterator
            .filterNot(_.contains("ERROR: JDWP Unable to get JNI 1.2 environment"))
            .filterNot(_.contains("JDWP exit error AGENT_ERROR_NO_JNI_ENV"))
            .mkString("\n"),
          "hello\nworld!"
        )
      }
    }
  }

  test("caller jvm options override config java options") {
    TestUtil.withinWorkspace { workspace =>
      val main =
        """|/main/scala/Main.scala
           |object Main {
           |  def main(args: Array[String]): Unit = {
           |    print(sys.props("world"))
           |  }
           |}
           |""".stripMargin

      val logger = new RecordingLogger(ansiCodesSupported = false)
      val jvmConfig = Config.JvmConfig(None, List("-Dworld=config"))
      val project = TestProject(workspace, "p", List(main), jvmConfig = Some(jvmConfig))

      loadBspState(workspace, List(project), logger) { state =>
        val params = mainClassParams("Main", jvmOptions = List("-J-Dworld=user"))
        val output = state.withDebugSession(project, params) { client =>
          for {
            _ <- client.initialize()
            _ <- client.launch(noDebug = true)
            _ <- client.configurationDone()
            _ <- client.exited
            _ <- client.terminated
            output <- client.blockForAllOutput
          } yield output
        }

        assertNoDiff(
          output.linesIterator
            .filterNot(_.contains("ERROR: JDWP Unable to get JNI 1.2 environment"))
            .filterNot(_.contains("JDWP exit error AGENT_ERROR_NO_JNI_ENV"))
            .mkString("\n"),
          "user"
        )
      }
    }
  }

  // when the session detaches from the JVM, the JDI once again writes to the standard output
  flakyTest("restarted session does not contain JDI output", 3) {
    TestUtil.withinWorkspace { workspace =>
      val main =
        """|/main/scala/Main.scala
           |object Main {
           |  def main(args: Array[String]): Unit = {
           |    Thread.sleep(10000)
           |  }
           |}
           |""".stripMargin

      val logger = new RecordingLogger(ansiCodesSupported = false)
      val project = TestProject(workspace, "p", List(main))

      loadBspState(workspace, List(project), logger) { state =>
        val output = state.withDebugSession(project, mainClassParams("Main")) { client =>
          for {
            _ <- client.initialize()
            _ <- client.launch(noDebug = true)
            _ <- client.configurationDone()

            previousSession <- client.restart()

            _ <- client.launch(noDebug = true)
            _ <- client.configurationDone()
            _ <- client.disconnect()

            previousSessionOutput <- previousSession.takeCurrentOutput
          } yield previousSessionOutput
        }

        assertNoDiff(output, "")
      }
    }
  }

  test("picks up source changes across sessions") {
    val correctMain =
      """
        |object Main {
        |  def main(args: Array[String]): Unit = {
        |    println("Non-blocking Hello!")
        |  }
        |}
     """.stripMargin

    TestUtil.withinWorkspace { workspace =>
      val main =
        """|/main/scala/Main.scala
           |object Main {
           |  def main(args: Array[String]): Unit = {
           |    println("Blocking Hello!")
           |    synchronized(wait())
           |  }
           |}
           |""".stripMargin

      val logger = new RecordingLogger(ansiCodesSupported = false)
      val project = TestProject(workspace, "p", List(main))

      loadBspState(workspace, List(project), logger) { state =>
        // start debug session and the immediately disconnect from it
        val blockingSessionOutput = state.withDebugSession(project, mainClassParams("Main")) {
          client =>
            for {
              _ <- client.initialize()
              _ <- client.launch(noDebug = true)
              _ <- client.initialized
              _ <- client.configurationDone()
              output <- client.takeCurrentOutput.restartUntil(!_.isEmpty)
              _ <- client.disconnect()
            } yield output
        }

        assertNoDiff(blockingSessionOutput, "Blocking Hello!")

        // fix the main class
        val sources = state.toTestState.getProjectFor(project).sources
        val mainFile = sources.head.resolve("Main.scala")
        Files.write(mainFile.underlying, correctMain.getBytes(StandardCharsets.UTF_8))

        // start the next debug session
        val output = state.withDebugSession(project, mainClassParams("Main")) { client =>
          for {
            _ <- client.initialize()
            _ <- client.launch(noDebug = true)
            _ <- client.configurationDone()
            _ <- client.exited
            _ <- client.terminated
            output <- client.blockForAllOutput
          } yield output
        }

        assertNoDiff(output, "Non-blocking Hello!")
      }
    }
  }

  flakyTest("starts test suites", 3) {
    TestUtil.withinWorkspace { workspace =>
      val logger = new RecordingLogger(ansiCodesSupported = false)
      // Scala.js 1.0 build uses Scala 2.13.1, which can't read classfiles of newer JDKs
      val suffixes = if (TestUtil.javaVersion <= 17) Seq("0", "x") else Seq("x")
      for (suffix <- suffixes) {
        loadBspBuildFromResources(s"cross-test-build-scalajs-1.$suffix", workspace, logger) {
          build =>
            val project = build.projectFor("test-project-test")
            val testFilters = List("hello.JUnitTest")

            val output = build.state.withDebugSession(project, testSuiteParams(testFilters)) {
              client =>
                for {
                  _ <- client.initialize()
                  _ <- client.launch(noDebug = true)
                  _ <- client.configurationDone()
                  _ <- client.terminated
                  output <- client.blockForAllOutput
                } yield output
            }

            testFilters.foreach { testSuite =>
              assert(output.contains(s"All tests in $testSuite passed"))
            }
        }
      }
    }
  }

  def mainClassParams(
      mainClass: String,
      arguments: List[String] = Nil,
      jvmOptions: List[String] = Nil,
      environmentVariables: Option[List[String]] = None
  ): bsp.BuildTargetIdentifier => bsp.DebugSessionParams = { target =>
    val data = bsp.ScalaMainClass(mainClass, arguments, jvmOptions, environmentVariables)
    val json = writeToArray[bsp.ScalaMainClass](data)
    bsp.DebugSessionParams(
      List(target),
      Some(bsp.DebugSessionParamsDataKind.ScalaMainClass),
      Some(RawJson(json))
    )
  }

  def testSuiteParams(
      filters: List[String]
  ): bsp.BuildTargetIdentifier => bsp.DebugSessionParams = { target =>
    val targets = List(target)
    implicit val codec = JsonCodecMaker.make[List[String]]
    val json = writeToArray[List[String]](filters)
    bsp.DebugSessionParams(
      targets,
      Some(bsp.TestParamsDataKind.ScalaTestSuites),
      Some(RawJson(json))
    )
  }
}
