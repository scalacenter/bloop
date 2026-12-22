package bloop.engine.tasks

import java.io.BufferedOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

import scala.collection.JavaConverters._
import scala.util.control.NonFatal

import bloop.Compiler
import bloop.cli.Commands
import bloop.cli.ExitStatus
import bloop.data.Platform
import bloop.data.Project
import bloop.engine.State
import bloop.io.AbsolutePath
import bloop.logging.Logger
import bloop.task.Task

object PackageTask {

  def packageJar(
      state: State,
      project: Project,
      cmd: Commands.Package,
      target: AbsolutePath
  ): Task[State] = {
    val runtime = project.platform match {
      case jvm: Platform.Jvm if cmd.uber => jvm.classpath
      case _ => Nil
    }
    val projects =
      state.build.loadedProjects.iterator.map(_.project).map(p => p.genericClassesDir -> p).toMap
    val entries = (project.genericClassesDir :: runtime).distinct
    val inputs = entries.map { path =>
      projects.get(path) match {
        case None => Task.now(List(path))
        case Some(p) =>
          val result = state.results.lastSuccessfulResultOrEmpty(p)
          result.populatingProducts.map { _ =>
            // An empty project may still contribute resources, but never stale products.
            val classes = state.results.latestResult(p) match {
              case Compiler.Result.Empty => Nil
              case _: Compiler.Result.Success if result.classesDir.isDirectory =>
                List(result.classesDir)
              case _ => throw new IOException(s"Missing compiled output for '${p.name}'")
            }
            val extra = cmd.resourceDir.map(path => AbsolutePath(path)(p.baseDirectory))
            classes ++ (p.runtimeResources ++ extra).filter(_.exists)
          }
      }
    }
    Task
      .sequence(inputs)
      .flatMap { paths =>
        Task {
          val main = cmd.main.orElse(project.platform.userMainClass).orElse {
            Tasks.findMainClasses(state, project).distinct match {
              case List(name) => Some(name)
              case _ => None
            }
          }
          val roots = paths.flatten.distinct
          if (
            roots.exists(root => target.underlying.normalize.startsWith(root.underlying.normalize))
          )
            throw new IOException(s"Output '$target' is inside a package input")
          writeAtomically(roots, target, main, state.logger, cmd.uber)
          state.withInfo(s"Generated jar '${target.syntax}'")
        }
      }
      .onErrorHandleWith { t =>
        val msg = s"Failed to package project '${project.name}': ${t.getMessage}"
        Task.now(state.withError(msg, ExitStatus.LinkingError).withTrace(t))
      }
  }

  private def writeAtomically(
      roots: List[AbsolutePath],
      target: AbsolutePath,
      mainClass: Option[String],
      logger: Logger,
      uber: Boolean
  ): Unit = {
    val targetParent = target.getParent.createDirectories
    val tempJar = AbsolutePath(
      Files.createTempFile(
        targetParent.underlying,
        "bloop-package-",
        ".tmp"
      )
    )

    try {
      writeJar(roots, tempJar, mainClass, uber)
      moveIntoPlace(tempJar.underlying, target.underlying)
    } catch {
      case NonFatal(t) =>
        try Files.deleteIfExists(tempJar.underlying)
        catch {
          case NonFatal(cleanupError) =>
            logger.trace(cleanupError)
        }
        throw t
    }
  }

  private def writeJar(
      roots: List[AbsolutePath],
      target: AbsolutePath,
      mainClass: Option[String],
      uber: Boolean
  ): Unit = {
    val manifest = new Manifest()
    val attributes = manifest.getMainAttributes
    attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0")
    mainClass.foreach(attributes.put(Attributes.Name.MAIN_CLASS, _))

    val multi =
      if (uber) roots.filterNot(_.isDirectory).filter(UberJar.isMultiRelease).toSet
      else Set.empty[AbsolutePath]
    if (multi.nonEmpty) attributes.putValue("Multi-Release", "true")
    val output = new BufferedOutputStream(Files.newOutputStream(target.underlying))
    try {
      val jar = new JarOutputStream(output, manifest)
      try {
        val writer = new UberJar(jar, uber)
        roots.foreach { root =>
          if (uber && !root.isDirectory) writer.addArchive(root, multi(root))
          else
            listFilesRecursively(root).foreach { path =>
              writer.add(
                toEntryName(root.underlying, path),
                root,
                Files.getLastModifiedTime(path).toMillis,
                false
              )(Files.newInputStream(path))
            }
        }
        writer.finish()
      } finally jar.close()
    } finally output.close()
  }

  private def listFilesRecursively(root: AbsolutePath): List[Path] = {
    if (!root.isDirectory) throw new IOException(s"Expected resource directory: $root")
    val stream = Files.walk(root.underlying)
    try {
      stream
        .iterator()
        .asScala
        .filter(path => Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        .toList
        .sortBy { path =>
          toEntryName(root.underlying, path)
        }
    } finally {
      stream.close()
    }
  }

  private def toEntryName(root: Path, file: Path): String = {
    root.relativize(file).toString.replace('\\', '/')
  }

  private def moveIntoPlace(tempJar: Path, target: Path): Unit = {
    try {
      Files.move(
        tempJar,
        target,
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING
      )
      ()
    } catch {
      case _: AtomicMoveNotSupportedException =>
        Files.move(tempJar, target, StandardCopyOption.REPLACE_EXISTING)
        ()
    }
  }
}
