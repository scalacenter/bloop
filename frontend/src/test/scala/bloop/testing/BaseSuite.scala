package bloop.testing

import java.nio.file.Files

import scala.annotation.nowarn
import scala.collection.JavaConverters._
import scala.concurrent.Await
import scala.concurrent.duration.Duration
import scala.util.control.NonFatal

import bloop.Compiler
import bloop.cli.ExitStatus
import bloop.engine.ExecutionContext
import bloop.engine.caches.LastSuccessfulResult
import bloop.io.AbsolutePath
import bloop.io.Paths.AttributedPath
import bloop.logging.BspServerLogger
import bloop.logging.RecordingLogger
import bloop.reporter.Problem
import bloop.task.Task
import bloop.util.TestProject
import bloop.util.TestUtil

import utest._
import utest.framework.Formatter
import utest.framework.TestCallTree
import utest.framework.Tree
import utest.shaded.fansi.Attrs
import utest.shaded.fansi.Color
import utest.shaded.fansi.Str

abstract class BaseSuite extends TestSuite with BloopHelpers {
  val pprint = _root_.pprint.PPrinter.BlackWhite
  def isWindows: Boolean = bloop.util.CrossPlatform.isWindows
  def isMac: Boolean = bloop.util.CrossPlatform.isMac
  def isAppveyor: Boolean = "True" == System.getenv("APPVEYOR")
  def beforeAll(): Unit = ()
  def afterAll(): Unit = ()

  def assertNotEmpty(string: String): Unit = {
    if (string.isEmpty) {
      fail(
        s"expected non-empty string, obtained empty string."
      )
    }
  }

  def assertEmpty(string: String): Unit = {
    if (!string.isEmpty) {
      fail(
        s"expected empty string, obtained: $string"
      )
    }
  }

  def assertContains(string: String, substring: String): Unit = {
    Predef.assert(string.contains(substring))
  }

  def assertNotContains(string: String, substring: String): Unit = {
    Predef.assert(!string.contains(substring))
  }

  def assertNotEquals[T](obtained: T, expected: T, hint: String = ""): Unit = {
    if (obtained == expected) {
      val hintMsg = if (hint.isEmpty) "" else s" (hint: $hint)"
      assertNoDiff(obtained.toString, expected.toString, hint)
      fail(s"obtained=<$obtained> == expected=<$expected>$hintMsg")
    }
  }

  def assertEquals[T](obtained: T, expected: T, hint: String = ""): Unit = {
    if (obtained != expected) {
      val hintMsg = if (hint.isEmpty) "" else s" (hint: $hint)"
      assertNoDiff(obtained.toString, expected.toString, hint)
      fail(s"obtained=<$obtained> != expected=<$expected>$hintMsg")
    }
  }

  def assertNotFile(path: AbsolutePath): Unit = {
    if (path.isFile) {
      fail(s"file exists: $path", stackBump = 1)
    }
  }

  def assertIsFile(path: AbsolutePath): Unit = {
    if (!path.isFile) {
      fail(s"no such file: $path", stackBump = 1)
    }
  }

  def assertIsDirectory(path: AbsolutePath): Unit = {
    if (!path.isDirectory) {
      fail(s"directory doesn't exist: $path", stackBump = 1)
    }
  }

  def assertIsNotDirectory(path: AbsolutePath): Unit = {
    if (path.isDirectory) {
      fail(s"directory exists: $path", stackBump = 1)
    }
  }

  def assertExitStatus(obtainedState: TestState, expected: ExitStatus): Unit = {
    val obtained = obtainedState.status
    try assert(obtained == expected)
    catch {
      case NonFatal(t) =>
        obtainedState.state.logger match {
          case logger: RecordingLogger => logger.dump(); throw t
          case logger: BspServerLogger =>
            logger.underlying match {
              case logger: RecordingLogger => logger.dump(); throw t
              case _ => throw t
            }
          case _ => throw t
        }
    }
  }

  def assertSameResult(
      a: LastSuccessfulResult,
      b: LastSuccessfulResult
  ): Unit = {
    assert(a.previous == b.previous)
    assert(a.classesDir == b.classesDir)
  }

  import bloop.logging.NoopLogger
  def takeDirectorySnapshot(
      dir: AbsolutePath
  ): List[AttributedPath] = {
    import java.io.File
    val files = bloop.io.Paths
      .attributedPathFilesUnder(dir, "glob:**.*", NoopLogger)
      .map { ap =>
        val prefixPath = dir.syntax.stripSuffix("/")
        val osInsensitivePath = ap.path.syntax.replace(prefixPath, "").replace(File.separator, "/")
        val maskedRelativePath = AbsolutePath(osInsensitivePath)
        if (!maskedRelativePath.syntax.startsWith("/classes-")) {
          ap.withPath(maskedRelativePath)
        } else {
          // Remove '/classes-*' from path
          val newPath = maskedRelativePath.syntax.split(File.separatorChar).tail.tail.mkString("/")
          ap.withPath(AbsolutePath("/" + newPath))
        }
      }

    files.sortBy(_.toString)
  }

  def assertDifferentExternalClassesDirs(
      s1: TestState,
      s2: TestState,
      projects: List[TestProject]
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    projects.foreach { project =>
      assertDifferentExternalClassesDirs(s1, s2, project)
    }
  }

  def assertDifferentExternalClassesDirs(
      s1: TestState,
      s2: TestState,
      project: TestProject
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    try {
      assertSameExternalClassesDirs(s1, s2, project, printDiff = false)
      fail("External classes dirs of ${project.config.name} in both states is the same!")
    } catch {
      case _: DiffAssertions.TestFailedException => ()
    }
  }

  def assertSameExternalClassesDirs(
      s1: TestState,
      s2: TestState,
      project: TestProject,
      printDiff: Boolean = true
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    val projectName = project.config.name
    val a = s1.client
      .getUniqueClassesDirFor(s1.build.getProjectFor(projectName).get, forceGeneration = true)
    val b = s2.client
      .getUniqueClassesDirFor(s2.build.getProjectFor(projectName).get, forceGeneration = true)
    val filesA = takeDirectorySnapshot(a)
    val filesB = takeDirectorySnapshot(b)
    assertNoDiff(
      pprint.apply(filesA, height = Int.MaxValue).render,
      pprint.apply(filesB, height = Int.MaxValue).render,
      print = printDiff
    )
  }

  def assertSameExternalClassesDirs(
      s1: TestState,
      s2: TestState,
      projects: List[TestProject]
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    projects.foreach { project =>
      assertSameExternalClassesDirs(s1, s2, project)
    }
  }

  def assertSameFilesIn(
      a: AbsolutePath,
      b: AbsolutePath
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    val filesA = takeDirectorySnapshot(a)
    val filesB = takeDirectorySnapshot(b)
    assertNoDiff(
      pprint.apply(filesA, height = Int.MaxValue).render,
      pprint.apply(filesB, height = Int.MaxValue).render,
      a.syntax,
      b.syntax
    )
  }

  private def classFilePairs(
      readOnlyDir: AbsolutePath,
      clientDir: AbsolutePath
  ): List[(AbsolutePath, AbsolutePath)] = {
    val classFiles = bloop.io.Paths.pathFilesUnder(readOnlyDir, "glob:**.class")
    if (classFiles.isEmpty) fail(s"No class files found in $readOnlyDir")
    classFiles.map(classFile => classFile -> clientDir.resolve(classFile.toRelative(readOnlyDir)))
  }

  /**
   * Asserts that every class file in the read-only classes directory is the same file as
   * its counterpart in the client classes directory, which Bloop fills with hard links.
   */
  def assertLinked(readOnlyDir: AbsolutePath, clientDir: AbsolutePath): Unit = {
    classFilePairs(readOnlyDir, clientDir).foreach {
      case (classFile, clientClassFile) =>
        if (!Files.isSameFile(classFile.underlying, clientClassFile.underlying))
          fail(s"$clientClassFile is not a hard link of $classFile")
    }
  }

  /** Asserts that the client classes directory holds copies, not links, of the class files. */
  def assertCopied(readOnlyDir: AbsolutePath, clientDir: AbsolutePath): Unit = {
    classFilePairs(readOnlyDir, clientDir).foreach {
      case (classFile, clientClassFile) =>
        if (!clientClassFile.exists) fail(s"$clientClassFile is missing")
        if (Files.isSameFile(classFile.underlying, clientClassFile.underlying))
          fail(s"$clientClassFile is a hard link of $classFile")
    }
  }

  def assertCancelledCompilation(state: TestState, projects: List[TestProject]): Unit = {
    projects.foreach { project =>
      state.getLastResultFor(project) match {
        case _: Compiler.Result.Cancelled => ()
        case result => fail(s"Result ${result} is not cancelled!")
      }
    }
  }

  def assertSuccessfulCompilation(
      state: TestState,
      projects: List[TestProject],
      isNoOp: Boolean
  ): Unit = {
    projects.foreach { project =>
      state.getLastResultFor(project) match {
        case s: Compiler.Result.Success => if (isNoOp) assert(s.isNoOp)
        case result => fail(s"Result ${result} is not cancelled!")
      }
    }
  }

  def assertDiagnosticsResult(
      result: Compiler.Result,
      errors: Int,
      warnings: Int = 0,
      expectFatalWarnings: Boolean = false
  ): Unit = {
    if (errors > 0) {
      result match {
        case Compiler.Result.Failed(problems, t, _, _, _) =>
          val count = Problem.count(problems)
          if (count.errors == 0 && errors != 0) {
            // If there's an exception count it as one error
            val errors = t match {
              case Some(_) => 1
              case None => 0
            }

            assert(count.errors == errors)
          } else {
            assert(count.errors == errors)
          }
          assert(count.warnings == warnings)
        case _ => fail(s"Result ${result} != Failed")
      }
    } else {
      result match {
        case Compiler.Result.Success(reporter, _, _, _, _, reportedFatalWarnings, _) =>
          val count = Problem.count(reporter.allProblemsPerPhase.toList)
          assert(count.errors == 0)
          assert(expectFatalWarnings == reportedFatalWarnings)
          assert(count.warnings == warnings)
        case _ => fail("Result ${result} != Success, but expected errors == 0")
      }
    }
  }

  def assertInvalidCompilationState(
      state: TestState,
      projects: List[TestProject],
      existsAnalysisFile: Boolean,
      hasPreviousSuccessful: Boolean,
      hasSameContentsInClassesDir: Boolean
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    val buildProjects = projects.flatMap(p => state.build.getProjectFor(p.config.name).toList)
    assert(projects.size == buildProjects.size)
    projects.zip(buildProjects).foreach {
      case (testProject, buildProject) =>
        if (!existsAnalysisFile) assertNotFile(buildProject.analysisOut)
        else assertIsFile(buildProject.analysisOut)
        val latestResult = state.getLastSuccessfulResultFor(testProject)
        if (hasPreviousSuccessful) {
          val result = latestResult.get
          val analysis = result.previous.analysis().get()
          val stamps = analysis.readStamps
          assert(stamps.getAllProductStamps.asScala.nonEmpty)
          assert(stamps.getAllSourceStamps.asScala.nonEmpty)

          if (hasSameContentsInClassesDir) {
            val projectClassesDir =
              state.client.getUniqueClassesDirFor(buildProject, forceGeneration = true)
            assert(takeDirectorySnapshot(result.classesDir).nonEmpty)
            assertSameFilesIn(projectClassesDir, result.classesDir)
          }
        } else {
          assert(latestResult.isEmpty)
          val lastResult = state.getLastResultFor(testProject)
          assert(lastResult != Compiler.Result.Empty)
          lastResult match {
            case Compiler.Result.NotOk(_) => ()
            case r => fail(s"Result $r is considered a success!")
          }
        }
    }
  }

  import bloop.io.RelativePath
  def assertCompileProduct(
      state: TestState,
      project: TestProject,
      classFile: RelativePath,
      existing: Boolean
  ): Unit = {
    val buildProject = state.build.getProjectFor(project.config.name).get
    val externalClassesDir =
      state.client.getUniqueClassesDirFor(buildProject, forceGeneration = true)
    if (existing) assert(externalClassesDir.resolve(classFile).exists)
    else assert(!externalClassesDir.resolve(classFile).exists)
  }

  def assertNonExistingCompileProduct(
      state: TestState,
      project: TestProject,
      classFile: RelativePath
  ): Unit = {
    assertCompileProduct(state, project, classFile, false)
  }

  def assertExistingCompileProduct(
      state: TestState,
      project: TestProject,
      classFile: RelativePath
  ): Unit = {
    assertCompileProduct(state, project, classFile, true)
  }

  def assertExistingInternalClassesDir(lastState: TestState)(
      stateToCheck: TestState,
      projects: List[TestProject]
  ): Unit = {
    assertExistenceOfInternalClassesDir(lastState, stateToCheck, projects, checkExists = true)
  }

  def assertNonExistingInternalClassesDir(lastState: TestState)(
      stateToCheck: TestState,
      projects: List[TestProject]
  ): Unit = {
    assertExistenceOfInternalClassesDir(lastState, stateToCheck, projects, checkExists = false)
  }

  private def assertExistenceOfInternalClassesDir(
      lastState: TestState,
      stateToCheck: TestState,
      projects: List[TestProject],
      checkExists: Boolean
  ): Unit = {
    val buildProjects =
      projects.flatMap(p => stateToCheck.build.getProjectFor(p.config.name).toList)
    assert(projects.size == buildProjects.size)
    projects.zip(buildProjects).foreach {
      case (testProject, buildProject) =>
        // Force the execution of the next last successful to delete the directory
        lastState.results.lastSuccessfulResult(buildProject).foreach { s =>
          import scala.concurrent.duration.FiniteDuration
          val _ = TestUtil.await(FiniteDuration(5, "s"))(s.populatingProducts)
        }

        val last = stateToCheck.getLastSuccessfulResultFor(testProject).get
        val classesDir = last.classesDir
        // Sleep for 20 ms to give time to classes dir to be deleted (runs inside `doOnFinish`)
        Thread.sleep(20)
        if (checkExists) assert(classesDir.exists)
        else assert(!classesDir.exists)
    }
  }

  def assertEmptyCompilationState(
      state: TestState,
      projects: List[TestProject]
  ): Unit = {
    val buildProjects = projects.flatMap(p => state.build.getProjectFor(p.config.name).toList)
    assert(projects.size == buildProjects.size)
    projects.zip(buildProjects).foreach {
      case (testProject, buildProject) =>
        assertNotFile(buildProject.analysisOut)
        assert(state.getLastSuccessfulResultFor(testProject).isEmpty)
        assert(state.getLastResultFor(testProject) == Compiler.Result.Empty)
        val classesDir = state.client.getUniqueClassesDirFor(buildProject, forceGeneration = true)
        assert(takeDirectorySnapshot(classesDir).isEmpty)
    }
  }

  def assertValidCompilationState(
      state: TestState,
      projects: List[TestProject]
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    val buildProjects = projects.flatMap(p => state.build.getProjectFor(p.config.name).toList)
    assert(projects.size == buildProjects.size)
    projects.zip(buildProjects).foreach {
      case (testProject, buildProject) =>
        assertIsFile(buildProject.analysisOut)
        val latestResult = state
          .getLastSuccessfulResultFor(testProject)
          .getOrElse(
            sys.error(s"No latest result for ${testProject.config.name}, results: ${state.results}")
          )

        val analysis = latestResult.previous.analysis().get()
        val stamps = analysis.readStamps
        assert(stamps.getAllProductStamps.asScala.nonEmpty)
        assert(stamps.getAllSourceStamps.asScala.nonEmpty)

        assert(takeDirectorySnapshot(latestResult.classesDir).nonEmpty)
        val projectClassesDir =
          state.client.getUniqueClassesDirFor(buildProject, forceGeneration = true)
        assertSameFilesIn(projectClassesDir, latestResult.classesDir)
    }
  }

  def assertNoDiff(
      obtained: String,
      expected: String,
      obtainedTitle: String,
      expectedTitle: String
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    colored {
      DiffAssertions.assertNoDiffOrPrintObtained(
        obtained,
        expected,
        obtainedTitle,
        expectedTitle
      )
      ()
    }
  }

  def assertNoDiff(
      obtained: String,
      expected: String,
      title: String = "",
      print: Boolean = true
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    colored {
      if (print) DiffAssertions.assertNoDiffOrPrintObtained(obtained, expected, title, title)
      else DiffAssertions.assertNoDiff(obtained, expected, title, title)
      ()
    }
  }

  def assertEndsWith(
      obtained: String,
      expected: String,
      title: String = ""
  )(implicit filename: sourcecode.File, line: sourcecode.Line): Unit = {
    colored { DiffAssertions.assertEndsWithOrPrintObtained(obtained, expected, title, title) }
  }

  def colored[T](
      thunk: => T
  )(implicit filename: sourcecode.File, line: sourcecode.Line): T = {
    try {
      thunk
    } catch {
      case scala.util.control.NonFatal(e) =>
        val message = e.getMessage.linesIterator
          .map { line =>
            if (line.startsWith("+")) Color.Green(line)
            else if (line.startsWith("-")) Color.LightRed(line)
            else Color.Reset(line)
          }
          .mkString("\n")
        val location = s"failed assertion at ${filename.value}:${line.value}\n"
        throw new DiffAssertions.TestFailedException(location + message)
    }
  }

  import monix.execution.CancelableFuture
  import java.util.concurrent.TimeUnit
  import scala.concurrent.duration.FiniteDuration
  def waitForDuration[T](future: CancelableFuture[T], duration: FiniteDuration)(
      ifError: => Unit
  ): T = {
    import java.util.concurrent.TimeoutException
    try Await.result(future, duration)
    catch {
      case t: TimeoutException => ifError; throw t
    }
  }

  def waitInSeconds[T](future: CancelableFuture[T], seconds: Int)(ifError: => Unit): T = {
    waitForDuration(future, FiniteDuration(seconds.toLong, TimeUnit.SECONDS))(ifError)
  }

  def waitInMillis[T](future: CancelableFuture[T], ms: Int)(ifError: => Unit): T = {
    waitForDuration(future, FiniteDuration(ms.toLong, TimeUnit.MILLISECONDS))(ifError)
  }

  def unsafeGetResource(resourceId: String): AbsolutePath = {
    val resource = this.getClass.getClassLoader().getResource(resourceId)
    if (resource == null) sys.error(s"Missing resource $resourceId")
    else AbsolutePath(resource.toURI())
  }

  override def utestAfterAll(): Unit = afterAll()
  override def utestFormatter: Formatter = new Formatter {
    override def exceptionMsgColor: Attrs = Attrs.Empty
    override def exceptionStackFrameHighlighter(
        s: StackTraceElement
    ): Boolean = {
      s.getClassName.startsWith("bloop.") &&
      !(s.getClassName.startsWith("bloop.util") ||
        s.getClassName.startsWith("bloop.testing"))
    }

    override def formatWrapWidth: Int = 3000
    override def formatException(x: Throwable, leftIndent: String): Str =
      super.formatException(x, "")
  }

  case class FlatTest(name: String, thunk: () => Unit)
  private val myTests = IndexedSeq.newBuilder[FlatTest]

  @nowarn("msg=parameter value fun in method ignore is never used")
  def ignore(name: String, label: String = "IGNORED")(fun: => Any): Unit = {
    myTests += FlatTest(
      utest.shaded.fansi.Color.LightRed(s"$label - $name").toString(),
      () => ()
    )
  }

  def testOnlyOnJava8(name: String)(fun: => Any): Unit = {
    if (TestUtil.isJdk8) test(name)(fun)
    else ignore(name, label = s"IGNORED ON JAVA v${TestUtil.jdkVersion}")(fun)
  }

  def testOnlyUpToJava17(name: String)(fun: => Any): Unit = {
    if (TestUtil.javaVersion <= 17) test(name)(fun)
    else ignore(name, label = s"IGNORED ON JAVA v${TestUtil.jdkVersion}")(fun)
  }

  def flakyTest(name: String, attempts: Int)(fun: => Any): Unit = {
    assert(attempts >= 0)
    def retry(fun: => Any, attempts: Int): Unit = {
      try {
        fun; ()
      } catch {
        case NonFatal(t) =>
          if (attempts == 0) throw t
          else {
            System.err.println(
              s"Caught exception on flaky test run (remaining $attempts), restarting..."
            )
            t.printStackTrace(System.err)
            Thread.sleep(10000)
            retry(fun, attempts - 1)
          }
      }
    }

    myTests += FlatTest(name, () => { retry(fun, attempts); () })
  }

  def test(name: String)(fun: => Any): Unit = {
    myTests += FlatTest(name, () => { fun; () })
  }

  def testTask(name: String, maxDuration: Duration = Duration("20s"))(fun: => Task[Unit]): Unit = {
    myTests += FlatTest(
      name,
      () => { TestUtil.await(maxDuration, ExecutionContext.ioScheduler)(fun) }
    )
  }

  def fail(msg: String, stackBump: Int = 0): Nothing = {
    val ex = new DiffAssertions.TestFailedException(msg)
    ex.setStackTrace(ex.getStackTrace.slice(1 + stackBump, 5 + stackBump))
    throw ex
  }

  override def tests: Tests = {
    val ts = myTests.result()
    val names = Tree("", ts.map(x => Tree(x.name)): _*)
    val thunks = new TestCallTree({
      this.beforeAll()
      Right(ts.map(x => new TestCallTree(Left(x.thunk()))))
    })
    Tests(names, thunks)
  }
}
