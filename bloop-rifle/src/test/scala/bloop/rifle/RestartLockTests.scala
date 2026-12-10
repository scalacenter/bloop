package bloop.rifle

import bloop.rifle.BloopRifle.{BloopNotRunning, BloopServerRuntimeInfo}
import bloop.rifle.internal.{RestartLock, ServerLifecycle}
import com.eed3si9n.expecty.Expecty.expect

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, CyclicBarrier, Executors, TimeUnit}

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

class RestartLockTests extends munit.FunSuite {

  private val config = BloopRifleConfig
    .default(
      BloopRifleConfig.Address.Tcp("127.0.0.1", 1),
      _ => Right(Nil),
      Paths.get(".")
    )
    .copy(retainedBloopVersion = BloopRifleConfig.AtLeast(BloopVersion("2.0.0")))

  /** The state of one shared, fake, Bloop server. */
  final class FakeServer {
    @volatile var version = "1.5.0"
    @volatile var running = true
    val exits = new AtomicInteger
    val starts = new AtomicInteger
    def info = BloopServerRuntimeInfo(BloopVersion(version), 17, "/jvm/17")
  }

  /** One client of the fake server, taking the real restart lock in `dir`. */
  final class ClientOps(server: FakeServer, dir: Path, firstAbout: CyclicBarrier)
      extends ServerLifecycle.Ops {
    private var aboutCalls = 0
    def isRunning(): Boolean = server.running
    def about() = {
      aboutCalls += 1
      // Both clients read the outdated state before either of them restarts the server
      if (aboutCalls == 1) firstAbout.await(10, TimeUnit.SECONDS)
      if (server.running) Right(server.info) else Left(BloopNotRunning)
    }
    def exit(reason: String): Unit = server.synchronized {
      server.exits.incrementAndGet()
      server.running = false
    }
    def start(version: String, javaPath: String): Unit = server.synchronized {
      server.starts.incrementAndGet()
      server.version = version
      server.running = true
    }
    override def pause(duration: FiniteDuration): Unit = ()
    override def withRestartLock[T](body: => T): T =
      RestartLock.withLock(dir.resolve("restart.lock"), 30.seconds, BloopRifleLogger.nop)(body)
  }

  test("two clients finding an outdated server restart it only once") {
    val dir = Files.createTempDirectory("bloop-rifle-restart-lock")
    val pool = Executors.newFixedThreadPool(2)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutorService(pool)
    try {
      val server = new FakeServer
      val barrier = new CyclicBarrier(2)
      val results = (1 to 2).map { _ =>
        Future(
          ServerLifecycle.ensureRunning(
            config,
            new ClientOps(server, dir, barrier),
            BloopRifleLogger.nop
          )
        )
      }
      val infos = Await.result(Future.sequence(results), 30.seconds)
      expect(server.exits.get == 1)
      expect(server.starts.get == 1)
      expect(infos.forall(_.bloopVersion == BloopVersion("2.0.0")))
    } finally {
      pool.shutdownNow(): Unit
      Files.deleteIfExists(dir.resolve("restart.lock"))
      Files.deleteIfExists(dir): Unit
    }
  }

  test("the body still runs, without the lock, when the lock can't be had in time") {
    val dir = Files.createTempDirectory("bloop-rifle-restart-lock")
    val lockFile = dir.resolve("restart.lock")
    val holding = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val holder = new Thread(() =>
      RestartLock.withLock(lockFile, 10.seconds, BloopRifleLogger.nop) {
        holding.countDown()
        release.await(30, TimeUnit.SECONDS)
      }: Unit
    )
    holder.setDaemon(true)
    holder.start()
    try {
      expect(holding.await(10, TimeUnit.SECONDS))
      val res = RestartLock.withLock(lockFile, 200.millis, BloopRifleLogger.nop)(42)
      expect(res == 42)
    } finally {
      release.countDown()
      holder.join(10000)
      Files.deleteIfExists(lockFile)
      Files.deleteIfExists(dir): Unit
    }
  }
}
