package bloop

import java.io.InputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

import scala.annotation.tailrec
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration
import scala.util.Properties
import scala.util.Try
import scala.util.control.NonFatal

import bloop.engine.ExecutionContext
import bloop.engine.State
import bloop.util.ProxySetup

import com.martiansoftware.nailgun.Alias
import com.martiansoftware.nailgun.NGConstants
import com.martiansoftware.nailgun.NGContext
import com.martiansoftware.nailgun.NGListeningAddress
import com.martiansoftware.nailgun.NGServer
import libdaemonjvm._
import libdaemonjvm.internal.LockProcess
import libdaemonjvm.internal.SocketFile
import libdaemonjvm.internal.SocketHandler
import libdaemonjvm.server._
import org.slf4j
import sun.misc.Signal

sealed abstract class BloopServer

object BloopServer {
  private def ensureSafeDirectoryExists(dir: Path): Unit =
    if (!Files.exists(dir)) {
      Files.createDirectories(dir)
      if (!Properties.isWin) {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        ()
      }
    }
  private val defaultPort: Int = 8212 // 8100 + 'p'
  private val evictDeletedBuildsPeriod: FiniteDuration = 5.minutes
  def main(args: Array[String]): Unit = {
    ExecutionContext.installFatalOutOfMemoryHandler()
    def toPortNumber(userPort: String) = Try(userPort.toInt).getOrElse(BloopServer.defaultPort)
    val lockFilesDirOrHostPort = args match {
      case Array() =>
        val dir = bloop.io.Paths.daemonDir.underlying
        Right(dir)
      case Array(daemonArg) if daemonArg.startsWith("daemon:") =>
        val dir = Paths.get(daemonArg.stripPrefix("daemon:"))
        Right(dir)
      case Array(arg) =>
        Left((InetAddress.getLoopbackAddress(), toPortNumber(arg)))
      case Array(host, portStr) =>
        val addr = InetAddress.getByName(host)
        Left((addr, toPortNumber(portStr)))
      case _ =>
        throw new IllegalArgumentException(
          s"Invalid arguments to bloop server: $args, expected: ([address] [port] | [daemon:path])"
        )
    }

    val pid = ProcessHandle.current().pid()
    System.err.println(s"Bloop server PID: $pid")

    if (java.lang.Boolean.getBoolean("bloop.ignore-sig-int")) {
      System.err.println("Ignoring SIGINT")
      ignoreSigint()
    }

    for (value <- sys.props.get("bloop.truncate-output-file-periodically")) {
      System.err.println(s"Will truncate output file $value every 5 minutes")
      truncateFilePeriodically(Paths.get(value))
    }

    evictDeletedBuildsPeriodically()

    lockFilesDirOrHostPort match {
      case Left(hostPort) =>
        startServer(Left(hostPort))
      case Right(lockFilesDir) =>
        val period = 3.second
        val attempts = 10

        @tailrec
        def loop(remainingAttempts: Int): Unit = {
          ensureSafeDirectoryExists(lockFilesDir)
          val lockFiles = LockFiles.under(lockFilesDir)
          val res = Lock.tryAcquire(lockFiles, LockProcess.default) {
            startServer(Right(lockFiles.socketPaths))
          }
          res match {
            case Left(_: LockError.ZombieFound) =>
              val canConnect = () => SocketFile.canConnect(lockFiles.socketPaths).isRight
              handleZombie(lockFiles, canConnect, zombieChecks, zombieCheckPeriod) match {
                case ZombieOutcome.Alive =>
                  System.err.println(s"Server in $lockFilesDir is reachable after all")
                  sys.exit(222) // Same as LockError.AlreadyRunning
                case ZombieOutcome.Deleted =>
                  loop(remainingAttempts - 1)
                case ZombieOutcome.Locked =>
                  if (remainingAttempts > 0) {
                    Thread.sleep(period.toMillis)
                    loop(remainingAttempts - 1)
                  } else
                    throw new Exception(s"Could not lock $lockFilesDir to remove a zombie server")
              }
            case Left(err: LockError.RecoverableError) =>
              if (remainingAttempts > 0) {
                System.err.println(s"Caught $err, trying again in $period")
                Thread.sleep(period.toMillis)
                loop(remainingAttempts - 1)
              } else
                throw new Exception(err)
            case Left(_: LockError.AlreadyRunning) =>
              sys.exit(222) // Special exit code if a server is already running
            case Left(err: LockError.FatalError) =>
              throw new Exception(err)
            case Right(()) =>
          }
        }

        loop(attempts)
    }
  }

  private val zombieChecks = 10
  private val zombieCheckPeriod = 200.millis

  sealed abstract class ZombieOutcome extends Product with Serializable
  object ZombieOutcome {

    /** The server could be reached after all: it was starting, or busy. */
    case object Alive extends ZombieOutcome

    /** The server stayed unreachable, its files were deleted. */
    case object Deleted extends ZombieOutcome

    /** Someone else holds the lock (likely a server starting), nothing was deleted. */
    case object Locked extends ZombieOutcome
  }

  /**
   * Called when libdaemon finds a "zombie": the process in the pid file is alive, but connecting
   * to its socket failed. That also happens to a server that is starting, or too busy to accept
   * a connection at once, so check again for a little while before deleting its files, and only
   * delete them while holding the lock, after checking one last time.
   */
  private[bloop] def handleZombie(
      lockFiles: LockFiles,
      canConnect: () => Boolean,
      checks: Int,
      period: FiniteDuration
  ): ZombieOutcome = {
    @tailrec
    def reachable(remaining: Int): Boolean =
      if (canConnect()) true
      else if (remaining <= 1) false
      else {
        Thread.sleep(period.toMillis)
        reachable(remaining - 1)
      }

    if (reachable(checks)) ZombieOutcome.Alive
    else {
      val dir = lockFiles.lockFile.getParent
      val res = lockFiles.withLock[ZombieOutcome] {
        if (canConnect()) Right(ZombieOutcome.Alive)
        else {
          System.err.println(s"Found zombie process, removing files in $dir")
          Files.deleteIfExists(lockFiles.pidFile)
          Files.deleteIfExists(lockFiles.socketPaths.path)
          Right(ZombieOutcome.Deleted)
        }
      }
      res match {
        case Right(outcome) => outcome
        case Left(_) => ZombieOutcome.Locked
      }
    }
  }

  private def ignoreSigint(): Unit = {
    Signal.handle(
      new Signal("INT"),
      _ => {
        System.err.println("Ignoring Ctrl+C interruption")
      }
    )
    ()
  }

  private def truncateFilePeriodically(file: Path): Unit = {
    val scheduler = Executors.newSingleThreadScheduledExecutor(
      new ThreadFactory {
        val count = new AtomicInteger
        def newThread(r: Runnable): Thread = {
          val t = new Thread(r, s"truncate-file-${count.incrementAndGet()}")
          t.setDaemon(true)
          t
        }
      }
    )
    val period = 5.minutes
    val maxSize = 1024 * 1024 // 1 MiB
    val runnable: Runnable =
      () =>
        try {
          if (Files.exists(file)) {
            val size = Files.size(file)
            if (size > maxSize) {
              var bc: SeekableByteChannel = null
              try {
                bc = Files.newByteChannel(file, StandardOpenOption.WRITE)
                bc.truncate(0L)
              } finally {
                if (bc != null)
                  bc.close()
              }

              // Seems closing / re-opening the output file is needed for truncation to work
              val ps = new PrintStream(Files.newOutputStream(file))
              val formerOut = System.out
              val formerErr = System.err
              System.setOut(ps)
              System.setErr(ps)
              formerOut.close()
              formerErr.close()

              System.err.println(s"Truncated $file (former size: $size B)")
              ()
            }
          }
        } catch {
          case NonFatal(t) =>
            System.err.println(
              s"Caught $t while checking if $file needs to be truncated, ignoring it"
            )
            t.printStackTrace(System.err)
        }
    scheduler.scheduleAtFixedRate(
      runnable,
      period.length,
      period.length,
      period.unit
    )
    ()
  }

  private def evictDeletedBuildsPeriodically(): Unit = {
    ExecutionContext.ioScheduler.scheduleWithFixedDelay(
      evictDeletedBuildsPeriod,
      evictDeletedBuildsPeriod
    ) {
      try {
        val evicted = State.evictDeletedBuilds()
        if (evicted.nonEmpty)
          System.err.println(
            s"Evicted state of deleted config directories: ${evicted.mkString(", ")}"
          )
      } catch {
        case NonFatal(t) =>
          System.err.println(s"Caught $t while evicting deleted builds, ignoring it")
          t.printStackTrace(System.err)
      }
    }
    ()
  }

  def startServer(socketPathsOrHostPort: Either[(InetAddress, Int), SocketPaths]): Unit = {
    val socketAndPathOrHostPort = socketPathsOrHostPort.map { socketPaths =>
      val socket = libdaemonjvm.Util.serverSocketFromChannel(
        SocketHandler.server(socketPaths)
      )
      (socket, socketPaths.path)
    }
    val server = instantiateServer(socketAndPathOrHostPort.map {
      case (sock, path) => (sock, path.toString)
    })
    val runServer: Runnable = () =>
      try server.run()
      finally {
        for (path <- socketAndPathOrHostPort.toOption.map(_._2))
          Files.deleteIfExists(path)
      }
    // libdaemon calls this method while holding the lock, and the socket is already bound and
    // listening when it returns (connections are queued by the OS until NGServer accepts them).
    // A concurrent start that still fails to connect (busy server) and sees a live pid reports
    // a zombie: handleZombie checks again, and deletes files only under the lock.
    new Thread(runServer, "bloop-server").start()
  }

  private[bloop] def instantiateServer(
      socketAndPathOrHostPort: Either[(InetAddress, Int), (ServerSocket, String)]
  ): NGServer =
    socketAndPathOrHostPort match {
      case Left((addr, port)) =>
        val tcpAddress = new NGListeningAddress(addr, port)
        launchServer(System.in, System.out, System.err, tcpAddress, None)
      case Right((socket, socketPath)) =>
        val socketAddress = new NGListeningAddress(socketPath)
        launchServer(System.in, System.out, System.err, socketAddress, Some(socket))
    }

  private[bloop] def launchServer(
      in: InputStream,
      out: PrintStream,
      err: PrintStream,
      address: NGListeningAddress,
      serverSocketOpt: Option[ServerSocket]
  ): NGServer = {
    val javaLogger = slf4j.LoggerFactory.getLogger(classOf[NGServer])
    val poolSize = NGServer.DEFAULT_SESSIONPOOLSIZE
    val heartbeatMs = NGConstants.HEARTBEAT_TIMEOUT_MILLIS.toInt

    val domainSocketProvider: NGServer.DomainSocketProvider = { () =>
      serverSocketOpt.getOrElse(
        sys.error("Shouldn't be called")
      )
    }

    val server =
      new NGServer(
        address,
        poolSize,
        heartbeatMs,
        in,
        out,
        err,
        javaLogger,
        domainSocketProvider,
        false
      )
    registerAliases(server)
    ProxySetup.init()
    server
  }

  def nailMain(ngContext: NGContext): Unit = {
    val server = ngContext.getNGServer
    val args = ngContext.getArgs

    val soft = args.contains("--soft")

    exitCommand(
      args,
      sendExitCode = code => ngContext.exit(code),
      errorOutput = ngContext.err,
      // Passing true by default to force exiting the JVM (System.exit).
      // When using JNI/JNA-based domain sockets, it seems the call to accept()
      // isn't interrupted when the underlying socket is closed (on Linux at least).
      // So we have to force a call to System.exit to actually exit.
      shutdown = () => server.shutdown(!soft)
    )
  }

  /**
   * Handles `exit` / `ng-stop`. A plain exit shuts down at once, as it always did. With
   * `--graceful [--timeout <duration>] [--reason <text>]`, compile requests are refused, running
   * compilations are waited for (at most the timeout, 30 seconds by default), and the exit code
   * sent to the client says how it went: 0 if no compilation was running anymore, 2 if the exit
   * was forced. Invalid arguments get exit code 1 and the server keeps running.
   */
  private val notifyTimeout = 2.seconds

  /** What connected BSP clients are told before a graceful exit. */
  private[bloop] def exitMessage(reason: Option[String]): String =
    s"Bloop server is exiting${reason.fold("")(r => s": $r")}. Reconnect to start a new server."

  private[bloop] def exitCommand(
      args: Array[String],
      sendExitCode: Int => Unit,
      shutdown: () => Unit,
      errorOutput: PrintStream = System.err
  ): Unit =
    GracefulExit.parseOptions(args.toSeq) match {
      case None =>
        shutdown()
      case Some(Left(error)) =>
        errorOutput.println(error)
        sendExitCode(GracefulExit.InvalidArgumentsExitCode)
      case Some(Right(options)) =>
        val reasonSuffix = options.reason.fold("")(r => s" ($r)")
        System.err.println(
          s"Graceful exit requested$reasonSuffix, waiting at most ${options.timeout} for " +
            s"${bloop.engine.tasks.CompileTask.runningCompilations} running compilation(s)"
        )
        val (outcome, _) = GracefulExit.waitForCompilations(
          options,
          () => bloop.engine.tasks.CompileTask.runningCompilations
        )
        val told = bloop.bsp.BspServer.notifyAndCloseConnections(
          exitMessage(options.reason),
          notifyTimeout
        )
        System.err.println(s"Graceful exit: $outcome, told $told BSP client(s), exiting")
        sendExitCode(outcome.exitCode)
        shutdown()
    }

  private def registerAliases(server: NGServer): Unit = {
    val aliasManager = server.getAliasManager
    aliasManager.addAlias(new Alias("about", "Show bloop information.", classOf[Cli]))
    aliasManager.addAlias(new Alias("clean", "Clean project(s) in the build.", classOf[Cli]))
    aliasManager.addAlias(new Alias("compile", "Compile project(s) in the build.", classOf[Cli]))
    aliasManager.addAlias(new Alias("test", "Run project(s)' tests in the build.", classOf[Cli]))
    aliasManager.addAlias(
      new Alias("run", "Run a main entrypoint for project(s) in the build.", classOf[Cli])
    )
    aliasManager.addAlias(new Alias("bsp", "Spawn a build server protocol instance.", classOf[Cli]))
    aliasManager.addAlias(
      new Alias("console", "Run the console for project(s) in the build.", classOf[Cli])
    )
    aliasManager.addAlias(new Alias("projects", "Show projects in the build.", classOf[Cli]))
    aliasManager.addAlias(new Alias("configure", "Configure the bloop server.", classOf[Cli]))
    aliasManager.addAlias(new Alias("help", "Show bloop help message.", classOf[Cli]))
    aliasManager.addAlias(
      new Alias(
        "exit",
        "Kill the bloop server.",
        classOf[BloopServer]
      )
    )
    aliasManager.addAlias(
      new Alias(
        "ng-stop",
        "Kill the bloop server.",
        classOf[BloopServer]
      )
    )

    // Register the default entrypoint in case the user doesn't use the right alias
    server.setDefaultNailClass(classOf[Cli])
    // Disable nails by class name so that we prevent classloading incorrect aliases
    server.setAllowNailsByClassName(false)
  }
}
