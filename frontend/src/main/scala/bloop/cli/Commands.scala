package bloop.cli

import java.net.InetAddress
import java.nio.file.Path

import bloop.cli.CliParsers._
import bloop.io.AbsolutePath

import caseapp.CommandName
import caseapp.CommandParser
import caseapp.CommandsHelp
import caseapp.ExtraName
import caseapp.HelpMessage
import caseapp.Parser
import caseapp.Recurse
import caseapp.{Help => CaseAppHelp}

object Commands {

  /** Represents the most generic command that exists. */
  trait Command {
    def cliOptions: CliOptions
  }

  /** Represents a command that has gone through an initial layer of validation. */
  sealed trait ValidatedCommand extends Command

  sealed trait ValidatedBsp extends ValidatedCommand
  case class UnixLocalBsp(socket: AbsolutePath, cliOptions: CliOptions) extends ValidatedBsp
  case class TcpBsp(host: InetAddress, port: Int, cliOptions: CliOptions) extends ValidatedBsp

  /** Represents a command that is used by the cli and has no user input validation. */
  sealed trait RawCommand extends Command

  object RawCommand {
    implicit val help: CommandsHelp[RawCommand] = CommandsHelp.derive
    implicit val parser: CommandParser[RawCommand] = CommandParser.derive
  }

  sealed trait CompilingCommand extends RawCommand {
    def projects: List[String]
    def reporter: ReporterKind
    def reverseOrder: Option[Boolean]
    def incremental: Boolean
    def pipeline: Boolean
  }

  sealed trait LinkingCommand extends CompilingCommand {
    def main: Option[String]
    def optimize: Option[OptimizerConfig]
  }

  case class Help(
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends RawCommand

  object Help {
    implicit lazy val parser: Parser[Help] = Parser.derive
    implicit lazy val help: CaseAppHelp[Help] = CaseAppHelp.derive
  }

  case class Autocomplete(
      @Recurse cliOptions: CliOptions = CliOptions.default,
      mode: completion.Mode,
      format: completion.Format,
      command: Option[String],
      project: Option[String]
  ) extends RawCommand

  object Autocomplete {
    implicit lazy val parser: Parser[Autocomplete] = Parser.derive
    implicit lazy val help: CaseAppHelp[Autocomplete] = CaseAppHelp.derive
  }

  case class About(
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends RawCommand

  object About {
    implicit lazy val parser: Parser[About] = Parser.derive
    implicit lazy val help: CaseAppHelp[About] = CaseAppHelp.derive
  }

  case class Version(
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends RawCommand

  object Version {
    implicit lazy val parser: Parser[Version] = Parser.derive
    implicit lazy val help: CaseAppHelp[Version] = CaseAppHelp.derive
  }

  case class Projects(
      @HelpMessage("Print out a dot graph you can pipe into `dot`. By default, false.")
      dotGraph: Boolean = false,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends RawCommand

  object Projects {
    implicit lazy val parser: Parser[Projects] = Parser.derive
    implicit lazy val help: CaseAppHelp[Projects] = CaseAppHelp.derive
  }

  private[bloop] final val DefaultThreadNumber = 0
  case class Configure(
      @HelpMessage("(deprecated) Set the number of threads used to compile and test all projects.")
      threads: Int = 0,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends RawCommand

  object Configure {
    implicit lazy val parser: Parser[Configure] = Parser.derive
    implicit lazy val help: CaseAppHelp[Configure] = CaseAppHelp.derive
  }

  case class Clean(
      @ExtraName("p")
      @ExtraName("project")
      @HelpMessage("The projects to clean (you can specify multiple). If none, all are cleaned.")
      projects: List[String] = Nil,
      @ExtraName("propagate")
      @HelpMessage("Clean a project and all its dependencies. By default, false.")
      includeDependencies: Boolean = false,
      @HelpMessage("Clean a project and all projects depending on it. By default, false.")
      cascade: Boolean = false,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends RawCommand

  object Clean {
    implicit lazy val parser: Parser[Clean] = Parser.derive
    implicit lazy val help: CaseAppHelp[Clean] = CaseAppHelp.derive
  }

  @CommandName("bsp")
  case class Bsp(
      @HelpMessage("The connection protocol for the bsp server. By default, local.")
      protocol: BspProtocol = BspProtocol.Local,
      @HelpMessage("The server host for the bsp server (TCP only).")
      host: String = "127.0.0.1",
      @HelpMessage("The port for the bsp server (TCP only).")
      port: Int = 5101,
      @HelpMessage("A path to a socket file to communicate through Unix sockets (local only).")
      socket: Option[Path] = None,
      @HelpMessage(
        "A path to a new existing socket file to communicate through Unix sockets (local only)."
      )
      pipeName: Option[String] = None,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends RawCommand

  object Bsp {
    implicit lazy val parser: Parser[Bsp] = Parser.derive
    implicit lazy val help: CaseAppHelp[Bsp] = CaseAppHelp.derive
  }

  case class Compile(
      @ExtraName("p")
      @ExtraName("project")
      @HelpMessage("The projects to compile (will be inferred from remaining cli args).")
      projects: List[String] = Nil,
      @HelpMessage("Compile the project incrementally. By default, true.")
      incremental: Boolean = true,
      @HelpMessage("Pipeline the compilation of modules in your build. By default, false.")
      pipeline: Boolean = false,
      @HelpMessage("Pick reporter to show compilation messages. By default, bloop's used.")
      reporter: ReporterKind = BloopReporter,
      @HelpMessage(
        "Print errors newest-first. Pass --reverse-order=false to print them as the compiler reports them. By default, bloop reverses and scalac does not."
      )
      reverseOrder: Option[Boolean] = None,
      @ExtraName("w")
      @HelpMessage("Run the command when projects' source files change. By default, false.")
      watch: Boolean = false,
      @HelpMessage("Compile a project and all projects depending on it. By default, false.")
      cascade: Boolean = false,
      @HelpMessage(
        "Print a summary of project compile times, blocked projects and totals. By default, false."
      )
      summary: Boolean = false,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends CompilingCommand

  object Compile {
    implicit lazy val parser: Parser[Compile] = Parser.derive
    implicit lazy val help: CaseAppHelp[Compile] = CaseAppHelp.derive
  }

  case class Test(
      @ExtraName("p")
      @ExtraName("project")
      @HelpMessage("The projects to test (will be inferred from remaining cli args).")
      projects: List[String] = Nil,
      @ExtraName("propagate")
      @HelpMessage("Test a project and all its dependencies. By default, false.")
      includeDependencies: Boolean = false,
      @HelpMessage("Test a project and all projects depending on it. By default, false.")
      cascade: Boolean = false,
      @HelpMessage("Compile the project incrementally. By default, true.")
      incremental: Boolean = true,
      @HelpMessage("Pipeline the compilation of modules in your build. By default, false.")
      pipeline: Boolean = false,
      @ExtraName("o")
      @HelpMessage("The list of test suite filters to test for only.")
      only: List[String] = Nil,
      @HelpMessage("The arguments to pass in to the test framework.")
      args: List[String] = Nil,
      @HelpMessage("Pick reporter to show compilation messages. By default, bloop's used.")
      reporter: ReporterKind = BloopReporter,
      @HelpMessage(
        "Print errors newest-first. Pass --reverse-order=false to print them as the compiler reports them. By default, bloop reverses and scalac does not."
      )
      reverseOrder: Option[Boolean] = None,
      @ExtraName("w")
      @HelpMessage("Run the command when projects' source files change. By default, false.")
      watch: Boolean = false,
      @Recurse cliOptions: CliOptions = CliOptions.default,
      @HelpMessage(
        "Run tests in parallel. Should be chosen at user's discretion. By default, false"
      )
      parallel: Boolean = false,
      @HelpMessage(
        "Fork the JVM with a JDWP debug agent on this port so a debugger (IntelliJ, jdb) can attach. JVM projects only; unrelated to --debug."
      )
      jvmDebug: Option[Int] = None,
      @HelpMessage(
        "With --jvm-debug, make the JVM wait for the debugger to attach before running. By default, false."
      )
      jvmDebugSuspend: Boolean = false
  ) extends CompilingCommand

  object Test {
    implicit lazy val parser: Parser[Test] = Parser.derive
    implicit lazy val help: CaseAppHelp[Test] = CaseAppHelp.derive
  }

  case class Console(
      @ExtraName("p")
      @ExtraName("project")
      @HelpMessage("The projects to run the console at (will be inferred from remaining cli args).")
      projects: List[String] = Nil,
      @HelpMessage("Compile the project incrementally. By default, true.")
      incremental: Boolean = true,
      @HelpMessage("Pipeline the compilation of modules in your build. By default, false.")
      pipeline: Boolean = false,
      @HelpMessage("Pick reporter to show compilation messages. By default, bloop's used.")
      reporter: ReporterKind = BloopReporter,
      @HelpMessage(
        "Print errors newest-first. Pass --reverse-order=false to print them as the compiler reports them. By default, bloop reverses and scalac does not."
      )
      reverseOrder: Option[Boolean] = None,
      @HelpMessage("Start up the console compiling only the target project's dependencies.")
      excludeRoot: Boolean = false,
      @HelpMessage(
        s"Pick REPL to run console. The default is Ammonite, available REPLs are: ${ReplKind.repls.map(_.name).mkString(", ")}"
      )
      repl: ReplKind = AmmoniteRepl,
      @HelpMessage("The arguments to pass in to Ammonite.")
      args: List[String] = Nil,
      @HelpMessage(
        "The Ammonite version to use, it defaults to latest release. Ammonite REPL only."
      )
      ammoniteVersion: Option[String] = None,
      @HelpMessage("The output file where the Ammonite command is written. Ammonite REPL only.")
      outFile: Option[Path] = None,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends CompilingCommand

  case class Run(
      @ExtraName("p")
      @ExtraName("project")
      @HelpMessage("The projects to run (will be inferred from remaining cli args).")
      projects: List[String] = Nil,
      @ExtraName("m")
      @HelpMessage("The main class to run. Leave unset to let bloop select automatically.")
      main: Option[String] = None,
      @HelpMessage("Compile the project incrementally. By default, true.")
      incremental: Boolean = true,
      @HelpMessage("Pipeline the compilation of modules in your build. By default, false.")
      pipeline: Boolean = false,
      @HelpMessage("Pick reporter to show compilation messages. By default, bloop's used.")
      reporter: ReporterKind = BloopReporter,
      @HelpMessage(
        "Print errors newest-first. Pass --reverse-order=false to print them as the compiler reports them. By default, bloop reverses and scalac does not."
      )
      reverseOrder: Option[Boolean] = None,
      @HelpMessage("The arguments to pass in to the main class.")
      args: List[String] = Nil,
      @ExtraName("w")
      @HelpMessage("If set, run the command whenever projects' source files change.")
      watch: Boolean = false,
      @HelpMessage("Ignore arguments starting with `-J` and forward them instead.")
      skipJargs: Boolean = false,
      @ExtraName("O")
      @HelpMessage(
        "If an optimizer is used (e.g. Scala Native or Scala.js), run it in `debug` or `release` mode. Defaults to `debug`."
      )
      optimize: Option[OptimizerConfig] = None,
      @HelpMessage(
        "Fork the JVM with a JDWP debug agent on this port so a debugger (IntelliJ, jdb) can attach. JVM projects only; unrelated to --debug."
      )
      jvmDebug: Option[Int] = None,
      @HelpMessage(
        "With --jvm-debug, make the JVM wait for the debugger to attach before running. By default, false."
      )
      jvmDebugSuspend: Boolean = false,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends LinkingCommand

  object Run {
    implicit lazy val parser: Parser[Run] = Parser.derive
    implicit lazy val help: CaseAppHelp[Run] = CaseAppHelp.derive
  }

  case class Link(
      @ExtraName("project")
      @ExtraName("p")
      @HelpMessage("The projects to link (will be inferred from remaining cli args).")
      projects: List[String] = Nil,
      @ExtraName("m")
      @HelpMessage("The main class to link. Leave unset to let bloop select automatically.")
      main: Option[String] = None,
      @HelpMessage("Compile the project incrementally. By default, true.")
      incremental: Boolean = true,
      @HelpMessage("Pipeline the compilation of modules in your build. By default, false.")
      pipeline: Boolean = false,
      @HelpMessage("Pick reporter to show compilation messages. By default, bloop's used.")
      reporter: ReporterKind = BloopReporter,
      @HelpMessage(
        "Print errors newest-first. Pass --reverse-order=false to print them as the compiler reports them. By default, bloop reverses and scalac does not."
      )
      reverseOrder: Option[Boolean] = None,
      @ExtraName("w")
      @HelpMessage("If set, run the command whenever projects' source files change.")
      watch: Boolean = false,
      @ExtraName("O")
      @HelpMessage(
        "Optimization level of the linker. Valid options: `debug` or `release` mode. Defaults to `debug`."
      )
      optimize: Option[OptimizerConfig] = None,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends LinkingCommand

  case class Package(
      @ExtraName("project")
      @ExtraName("p")
      @HelpMessage("JVM projects to package as individual JARs.")
      projects: List[String] = Nil,
      @ExtraName("m")
      @HelpMessage(
        "The main class to write into the manifest. Defaults to the configured or unique main class."
      )
      main: Option[String] = None,
      @HelpMessage(
        "Output JAR path for a single project. Defaults to the project name with a .jar suffix in its output directory."
      )
      out: Option[Path] = None,
      @HelpMessage("Write one JAR per project in this directory, named after the project.")
      outDir: Option[Path] = None,
      @HelpMessage("Include runtime dependencies and use the -uber.jar suffix by default.")
      uber: Boolean = false,
      @HelpMessage(
        "Additional resource directory relative to each project base. Repeatable. Missing directories are ignored."
      )
      resourceDir: List[Path] = Nil,
      @HelpMessage("Compile the project incrementally. By default, true.")
      incremental: Boolean = true,
      @HelpMessage("Pipeline the compilation of modules in your build. By default, false.")
      pipeline: Boolean = false,
      @HelpMessage("Pick reporter to show compilation messages. By default, bloop's used.")
      reporter: ReporterKind = BloopReporter,
      @HelpMessage(
        "Print errors newest-first. Pass --reverse-order=false to print them as the compiler reports them. By default, bloop reverses and scalac does not."
      )
      reverseOrder: Option[Boolean] = None,
      @Recurse cliOptions: CliOptions = CliOptions.default
  ) extends CompilingCommand

  object Package {
    implicit lazy val parser: Parser[Package] = Parser.derive
    implicit lazy val help: CaseAppHelp[Package] = CaseAppHelp.derive
  }
}
