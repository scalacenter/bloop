package bloop.rifle

import bloop.rifle.internal.BuildInfo

import java.io.{File, InputStream, OutputStream}
import java.nio.file.Path
import scala.concurrent.duration._
import scala.util.Try

final case class BloopRifleConfig(
    address: BloopRifleConfig.Address,
    javaPath: String,
    javaOpts: Seq[String],
    classPath: String => Either[Throwable, Seq[Path]],
    workingDir: Path,
    bspSocketOrPort: Option[() => BspConnectionAddress],
    bspStdin: Option[InputStream],
    bspStdout: Option[OutputStream],
    bspStderr: Option[OutputStream],
    period: FiniteDuration,
    timeout: FiniteDuration,
    startCheckPeriod: FiniteDuration,
    startCheckTimeout: FiniteDuration,
    initTimeout: FiniteDuration,
    minimumBloopJvm: Int,
    retainedBloopVersion: BloopRifleConfig.BloopVersionConstraint,
    /** How long to wait for `bloop about` to answer. */
    aboutTimeout: FiniteDuration = 30.seconds + BloopRifleConfig.extraTimeout,
    /** Added to `startCheckTimeout` when waiting for a server to start. */
    startTimeoutMargin: FiniteDuration = 30.seconds,
    /**
     * When set, a server that has to be restarted (wrong version or JVM) is stopped with a
     * graceful exit: it waits for running compilations, at most this long, before exiting. When
     * unset (the default), it's stopped at once, as before.
     */
    gracefulExitTimeout: Option[FiniteDuration] = None
)

object BloopRifleConfig {

  sealed abstract class Address extends Product with Serializable {
    def render: String
  }

  object Address {
    final case class Tcp(host: String, port: Int) extends Address {
      def render = s"$host:$port"
    }
    final case class DomainSocket(path: Path) extends Address {
      def render = path.toString
      def outputPath: Path =
        path.resolve("output")
    }
  }

  sealed trait BloopVersionConstraint { def version: BloopVersion }
  case class AtLeast(version: BloopVersion) extends BloopVersionConstraint
  case class Strict(version: BloopVersion) extends BloopVersionConstraint

  def hardCodedDefaultHost = "127.0.0.1"
  def hardCodedDefaultPort = 8212

  lazy val defaultHost: String = {
    val fromEnv = Option(System.getenv("BLOOP_SERVER")).filter(_.nonEmpty)
    def fromProps = sys.props.get("bloop.server").filter(_.nonEmpty)
    fromEnv
      .orElse(fromProps)
      .getOrElse(hardCodedDefaultHost)
  }
  lazy val defaultPort: Int = {
    val fromEnv = Option(System.getenv("BLOOP_PORT"))
      .filter(_.nonEmpty)
      .flatMap(s => Try(s.toInt).toOption)
    def fromProps = sys.props
      .get("bloop.port")
      .filter(_.nonEmpty)
      .flatMap(s => Try(s.toInt).toOption)
    fromEnv
      .orElse(fromProps)
      .getOrElse(hardCodedDefaultPort)
  }

  // from https://github.com/scalacenter/bloop/blob/cbddb8baaf639a4e08ee630f1ebc559dc70255a8/bloopgun/src/main/scala/bloop/bloopgun/util/Environment.scala#L89-L93
  def hardCodedDefaultJavaOpts: Seq[String] =
    Seq(
      "-Xss4m",
      "-XX:MaxInlineLevel=20", // Specific option for faster C2, ignored by GraalVM
      "-XX:+UseZGC", // ZGC returns unused memory back to the OS, so Bloop does not occupy so much memory if unused
      "-XX:ZUncommitDelay=30",
      "-XX:ZCollectionInterval=5",
      "-XX:+IgnoreUnrecognizedVMOptions", // Do not fail if an non-standard (-X, -XX) VM option is not recognized.
      "-XX:+ExitOnOutOfMemoryError",
      "-Dbloop.ignore-sig-int=true"
    )

  /**
   * Reads an environment variable, then (for property-style names) a Java property.
   */
  private def fromEnvOrProps(name: String): Option[String] =
    Option(System.getenv(name)).orElse(sys.props.get(name))

  /**
   * JVM options of the server: `BLOOP_JAVA_OPTS` (or the `bloop.java-opts` property) *replaces*
   * the defaults, `BLOOP_EXTRA_JAVA_OPTS` (or the `bloop.extra-java-opts` property) is *added* to
   * whatever results from that.
   */
  def javaOptsFrom(lookup: String => Option[String]): Seq[String] = {
    def opts(envName: String, propName: String): Option[Seq[String]] =
      lookup(envName)
        .filter(_.trim.nonEmpty)
        .orElse(lookup(propName).filter(_.trim.nonEmpty))
        .map(_.trim.split("\\s+").toSeq)
    val base = opts("BLOOP_JAVA_OPTS", "bloop.java-opts").getOrElse(hardCodedDefaultJavaOpts)
    val extra = opts("BLOOP_EXTRA_JAVA_OPTS", "bloop.extra-java-opts").getOrElse(Nil)
    base ++ extra
  }

  lazy val defaultJavaOpts: Seq[String] = javaOptsFrom(fromEnvOrProps)

  def bloopOrg = "ch.epfl.scala"
  def hardCodedDefaultModule: String =
    s"$bloopOrg:bloop-frontend_2.12"
  def hardCodedDefaultVersion: String =
    BuildInfo.version
  def hardCodedDefaultScalaVersion: String =
    BuildInfo.scalaVersion

  lazy val defaultModule: String = {
    val fromEnv = Option(System.getenv("BLOOP_MODULE")).map(_.trim).filter(_.nonEmpty)
    def fromProps = sys.props.get("bloop.module").map(_.trim).filter(_.nonEmpty)
    fromEnv
      .orElse(fromProps)
      .getOrElse(hardCodedDefaultModule)
  }
  lazy val defaultVersion: String = {
    val fromEnv = Option(System.getenv("BLOOP_VERSION")).filter(_.nonEmpty)
    def fromProps = sys.props.get("bloop.version").filter(_.nonEmpty)
    fromEnv
      .orElse(fromProps)
      .getOrElse(hardCodedDefaultVersion)
  }
  lazy val defaultScalaVersion: String = {
    val fromEnv = Option(System.getenv("BLOOP_SCALA_VERSION")).filter(_.nonEmpty)
    def fromProps = sys.props.get("bloop.scala-version").filter(_.nonEmpty)
    fromEnv
      .orElse(fromProps)
      .getOrElse(hardCodedDefaultScalaVersion)
  }

  /**
   * Added to the default timeouts. Read from `BLOOP_RIFLE_EXTRA_TIMEOUT`, else from
   * `SCALA_CLI_EXTRA_TIMEOUT` (its former, Scala CLI-specific, name).
   */
  def extraTimeoutFrom(lookup: String => Option[String]): FiniteDuration =
    lookup("BLOOP_RIFLE_EXTRA_TIMEOUT")
      .orElse(lookup("SCALA_CLI_EXTRA_TIMEOUT"))
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap(s => Try(Duration(s)).toOption)
      .collect { case d: FiniteDuration => d }
      .getOrElse(Duration.Zero)

  lazy val extraTimeout: FiniteDuration = extraTimeoutFrom(name => Option(System.getenv(name)))

  @deprecated(message = "Use default which accepts java.nio.file.Path parameters")
  def default(
      address: Address,
      bloopClassPath: String => Either[Throwable, Seq[File]],
      workingDir: File
  ): BloopRifleConfig =
    default(
      address = address,
      bloopClassPath = s => bloopClassPath(s).map(_.map(_.toPath)),
      workingDir = workingDir.toPath
    )

  def default(
      address: Address,
      bloopClassPath: String => Either[Throwable, Seq[Path]],
      workingDir: Path
  ): BloopRifleConfig =
    BloopRifleConfig(
      address = address,
      javaPath = "java",
      javaOpts = defaultJavaOpts,
      classPath = bloopClassPath,
      workingDir = workingDir,
      bspSocketOrPort = None,
      bspStdin = None,
      bspStdout = None,
      bspStderr = None,
      period = 100.milliseconds,
      timeout = 10.seconds + extraTimeout,
      startCheckPeriod = 100.millis,
      startCheckTimeout = 1.minute + extraTimeout,
      initTimeout = 30.seconds + extraTimeout,
      minimumBloopJvm = 8,
      retainedBloopVersion = AtLeast(BloopVersion(BuildInfo.version))
    )
}
