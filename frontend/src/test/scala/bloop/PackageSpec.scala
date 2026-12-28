package bloop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

import scala.collection.JavaConverters._

import bloop.cli.ExitStatus
import bloop.cli.Commands
import bloop.config.Config
import bloop.engine.Run
import bloop.io.AbsolutePath
import bloop.logging.RecordingLogger
import bloop.testing.BaseSuite
import bloop.util.TestProject
import bloop.util.TestUtil

object PackageSpec extends BaseSuite {
  private def withJar[T](jar: AbsolutePath)(op: JarFile => T): T = {
    val jarFile = new JarFile(jar.toFile)
    try op(jarFile)
    finally jarFile.close()
  }

  private def entryNames(jar: AbsolutePath): Set[String] = {
    withJar(jar)(_.entries().asScala.map(_.getName).toSet)
  }

  private def manifestMainClass(jar: AbsolutePath): Option[String] = {
    withJar(jar) { jarFile =>
      Option(jarFile.getManifest)
        .flatMap(manifest =>
          Option(manifest.getMainAttributes.getValue(Attributes.Name.MAIN_CLASS))
        )
    }
  }

  test(
    "package creates thin jar with classes, resources and minimal manifest when no main exists"
  ) {
    TestUtil.withinWorkspace { workspace =>
      val logger = new RecordingLogger
      val project = TestProject(
        workspace,
        "app",
        sources = List(
          "foo/Library.scala" ->
            """package foo
              |final class Library(val value: String)
              |""".stripMargin
        ).map { case (path, contents) => s"/$path\n$contents" },
        resources = List(
          "/application.conf\nkey = value"
        )
      )

      val state = loadState(workspace, List(project), logger)
      val packagedState = state.packageProject(project)
      val jar = state.getProjectFor(project).out.resolve("app.jar")

      assertExitStatus(packagedState, ExitStatus.Ok)
      assertIsFile(jar)

      val names = entryNames(jar)
      assert(names.contains("META-INF/MANIFEST.MF"))
      assert(names.contains("application.conf"))
      assert(names.exists(_.startsWith("foo/Library")))
      assertEquals(manifestMainClass(jar), None)
    }
  }

  test("package writes resolved main class into manifest") {
    TestUtil.withinWorkspace { workspace =>
      val logger = new RecordingLogger
      val project = TestProject(
        workspace,
        "app",
        sources = List(
          "/foo/App.scala\npackage foo\nobject App { def main(args: Array[String]): Unit = () }"
        )
      )

      val state = loadState(workspace, List(project), logger)
      val packagedState = state.packageProject(project)
      val jar = state.getProjectFor(project).out.resolve("app.jar")

      assertExitStatus(packagedState, ExitStatus.Ok)
      assertEquals(manifestMainClass(jar), Some("foo.App"))
    }
  }

  test("package allows overriding main class and output path") {
    TestUtil.withinWorkspace { workspace =>
      val logger = new RecordingLogger
      val project = TestProject(
        workspace,
        "app",
        sources = List(
          "/foo/App.scala\npackage foo\nobject App { def main(args: Array[String]): Unit = () }",
          "/foo/Tool.scala\npackage foo\nobject Tool { def main(args: Array[String]): Unit = () }"
        )
      )

      val state = loadState(workspace, List(project), logger)
      val customJar: Path = workspace.resolve("dist").resolve("custom.jar").underlying
      val packagedState =
        state.packageProject(project, out = Some(customJar), main = Some("foo.Tool"))
      val jar = AbsolutePath(customJar)

      assertExitStatus(packagedState, ExitStatus.Ok)
      assertIsFile(jar)
      assertEquals(manifestMainClass(jar), Some("foo.Tool"))
    }
  }

  test("package omits Main-Class for ambiguous entry points") {
    TestUtil.withinWorkspace { workspace =>
      val logger = new RecordingLogger
      val project = TestProject(
        workspace,
        "app",
        sources = List(
          "/foo/App.scala\npackage foo\nobject App { def main(args: Array[String]): Unit = () }",
          "/foo/Tool.scala\npackage foo\nobject Tool { def main(args: Array[String]): Unit = () }"
        )
      )

      val state = loadState(workspace, List(project), logger)
      val packagedState = state.packageProject(project)
      val jar = state.getProjectFor(project).out.resolve("app.jar")

      assertExitStatus(packagedState, ExitStatus.Ok)
      assertEquals(manifestMainClass(jar), None)
    }
  }

  test(
    "package multiple explicit projects including empty, resource-only and generated resources"
  ) {
    TestUtil.withinWorkspace { workspace =>
      val empty = TestProject(workspace, "empty", Nil)
      val assets =
        TestProject(
          workspace.resolve("isolated"),
          "assets",
          Nil,
          resources = List("/assets/data.txt\nvalue")
        )
      val generated = assets.baseDir.resolve("generated").createDirectories
      Files.write(generated.resolve("extra.txt").underlying, Array[Byte](1))
      val app = TestProject(workspace, "app", List("/App.scala\nobject App"), List(assets))
      val state = loadState(workspace, List(empty, assets, app), new RecordingLogger)
      val dist = workspace.resolve("dist")
      val cmd = Commands.Package(
        List("empty", "assets", "app"),
        outDir = Some(dist.underlying),
        resourceDir = List(Paths.get("missing"), Paths.get("generated"))
      )
      val result = new TestState(TestUtil.blockingExecute(Run(cmd), state.state))
      assertExitStatus(result, ExitStatus.Ok)
      assertEquals(entryNames(dist.resolve("empty.jar")), Set("META-INF/MANIFEST.MF"))
      assertEquals(
        entryNames(dist.resolve("assets.jar")),
        Set("META-INF/MANIFEST.MF", "assets/", "assets/data.txt", "extra.txt")
      )
      val names = entryNames(dist.resolve("app.jar"))
      assert(names.contains("App.class"))
      assert(!names.contains("assets/data.txt"))
    }
  }

  test("package preserves existing output on compilation failure") {
    TestUtil.withinWorkspace { workspace =>
      val broken = TestProject(workspace, "broken", List("/Broken.scala\nobject Broken {"))
      val state = loadState(workspace, List(broken), new RecordingLogger)
      val output = workspace.resolve("old.jar").underlying
      Files.write(output, Array[Byte](1))
      val result = state.packageProject(broken, out = Some(output))
      assertExitStatus(result, ExitStatus.CompilationError)
      assertEquals(Files.size(output), 1L)
    }
  }

  test("package rejects ambiguous batch options before writing any output") {
    TestUtil.withinWorkspace { workspace =>
      val projects = List("foo", "bar").map(name => TestProject(workspace, name, Nil))
      val state = loadState(workspace, projects, new RecordingLogger)
      val out = workspace.resolve("output.jar")
      val batch = Commands.Package(List("foo", "bar"))
      val commands = List(
        batch.copy(out = Some(out.underlying)),
        batch.copy(main = Some("Main")),
        batch.copy(
          projects = List("foo"),
          out = Some(out.underlying),
          outDir = Some(workspace.underlying)
        )
      )
      commands.foreach { cmd =>
        val result = new TestState(TestUtil.blockingExecute(Run(cmd), state.state))
        assertExitStatus(result, ExitStatus.InvalidCommandLineOption)
      }
      assertNotFile(out)
    }
  }

  test("package rejects Scala.js projects") {
    TestUtil.withinWorkspace { workspace =>
      val logger = new RecordingLogger
      val base = TestProject(workspace, "test-projectJS", Nil)
      val platform = Config.Platform.Js(Config.JsConfig.empty, None)
      val project = base.copy(config = base.config.copy(platform = Some(platform)))
      val state = loadState(workspace, List(project), logger)
      val packagedState = state.packageProject(project)

      assertExitStatus(packagedState, ExitStatus.InvalidCommandLineOption)
      assertContains(
        logger.errors.mkString("\n"),
        "Cannot package non-JVM project 'test-projectJS'"
      )
    }
  }

  private def archive(path: AbsolutePath, entries: (String, String)*): Path = {
    val manifest = new Manifest()
    manifest.getMainAttributes.putValue("Manifest-Version", "1.0")
    manifest.getMainAttributes.putValue("Multi-Release", "true")
    val output = new JarOutputStream(Files.newOutputStream(path.underlying), manifest)
    try
      entries.foreach {
        case (name, value) =>
          output.putNextEntry(new JarEntry(name))
          output.write(value.getBytes("UTF-8"))
          output.closeEntry()
      }
    finally output.close()
    path.underlying
  }

  test("uber includes runtime projects and merges dependency resources in classpath order") {
    TestUtil.withinWorkspace { workspace =>
      val service = "META-INF/services/example.Api"
      val first = archive(
        workspace.resolve("one.jar"),
        service -> "first # comment\nsecond\n",
        "reference.conf" -> "one",
        "example/Shared.class" -> "same",
        "META-INF/versions/11/example/Shared.class" -> "new",
        "META-INF/versions/9/module-info.class" -> "module",
        "module-info.class" -> "module",
        "META-INF/ONE.SF" -> "signature",
        "META-INF/ONE.RSA" -> "signature",
        "META-INF/INDEX.LIST" -> "index"
      )
      val second = archive(
        workspace.resolve("two.jar"),
        service -> "second\nthird",
        "reference.conf" -> "two",
        "example/Shared.class" -> "same"
      )
      val dep = TestProject(
        workspace.resolve("lib"),
        "dep",
        List("/Dep.scala\nclass Dep"),
        runtimeResources = Some(List("/dep.txt\nresource"))
      )
      val app = TestProject(
        workspace,
        "app",
        List("/App.scala\nclass App extends Dep"),
        List(dep),
        runtimeClasspath = Some(List(dep.config.classesDir, first, second))
      )
      val state = loadState(workspace, List(dep, app), new RecordingLogger)
      val cmd = Commands.Package(List("app"), uber = true)
      val result = new TestState(TestUtil.blockingExecute(Run(cmd), state.state))
      assertExitStatus(result, ExitStatus.Ok)
      val target = state.getProjectFor(app).out.resolve("app-uber.jar")
      withJar(target) { file =>
        def contents(name: String): String = {
          val source =
            scala.io.Source.fromInputStream(file.getInputStream(file.getEntry(name)), "UTF-8")
          try source.mkString
          finally source.close()
        }
        assertEquals(contents(service), "first\nsecond\nthird\n")
        assertEquals(contents("reference.conf"), "one\ntwo\n")
        assertEquals(contents("example/Shared.class"), "same")
        assertEquals(contents("META-INF/versions/11/example/Shared.class"), "new")
        assertEquals(file.getManifest.getMainAttributes.getValue("Multi-Release"), "true")
      }
      val names = entryNames(target)
      assert(Set("App.class", "Dep.class", "dep.txt").subsetOf(names))
      assert(!names.exists(_.endsWith("module-info.class")))
      assert(!names.exists(_.startsWith("META-INF/ONE.")))
      assert(!names.contains("META-INF/INDEX.LIST"))
      assert(!names.contains("scala/Option.class"))
    }
  }

  test("uber rejects unsafe paths and conflicting classes without replacing existing output") {
    TestUtil.withinWorkspace { workspace =>
      val one = archive(workspace.resolve("one.jar"), "C.class" -> "one")
      val target = workspace.resolve("out.jar").underlying
      Files.write(target, Array[Byte](1))
      List("C.class" -> "Conflicting class", "../bad" -> "Unsafe JAR entry").zipWithIndex.foreach {
        case ((name, message), i) =>
          val two = archive(workspace.resolve(s"two$i.jar"), name -> "two")
          val app = TestProject(workspace, s"app$i", Nil, runtimeClasspath = Some(List(one, two)))
          val logger = new RecordingLogger
          val state = loadState(workspace, List(app), logger)
          val cmd = Commands.Package(List(app.config.name), uber = true, out = Some(target))
          val result = new TestState(TestUtil.blockingExecute(Run(cmd), state.state))
          assertExitStatus(result, ExitStatus.LinkingError)
          assertContains(logger.errors.mkString("\n"), message)
          assertEquals(Files.size(target), 1L)
      }
    }
  }
}
