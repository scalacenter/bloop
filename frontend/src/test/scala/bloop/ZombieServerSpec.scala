package bloop

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration._

import libdaemonjvm.LockFiles

/**
 * A server that looks like a zombie (its pid is alive, but connecting to its socket failed) may
 * just be starting, or busy. Its files must only be deleted if it still can't be reached, and
 * while holding the lock.
 */
object ZombieServerSpec extends bloop.testing.BaseSuite {

  private def withLockFiles[T](f: LockFiles => T): T = {
    val dir = Files.createTempDirectory("bloop-zombie")
    val files = LockFiles.under(dir, addPipePrefix = true, checkPermissions = false)
    Files.write(files.pidFile, "12345".getBytes)
    Files.write(files.lockFile, Array.emptyByteArray)
    Files.write(files.socketPaths.path, Array.emptyByteArray)
    try f(files)
    finally {
      Files.deleteIfExists(files.pidFile)
      Files.deleteIfExists(files.lockFile)
      Files.deleteIfExists(files.socketPaths.path)
      Files.deleteIfExists(dir)
    }
  }

  private def allExist(files: LockFiles): Boolean =
    Files.exists(files.pidFile) && Files.exists(files.lockFile) &&
      Files.exists(files.socketPaths.path)

  test("a server that becomes reachable is not a zombie, its files are kept") {
    withLockFiles { files =>
      val attempts = new AtomicInteger
      val outcome = BloopServer.handleZombie(
        files,
        canConnect = () => attempts.incrementAndGet() >= 2,
        checks = 5,
        period = 1.milli
      )
      assertEquals(outcome, BloopServer.ZombieOutcome.Alive)
      assert(allExist(files))
    }
  }

  test("a server that stays unreachable is a zombie, its files are deleted") {
    withLockFiles { files =>
      val outcome = BloopServer.handleZombie(files, canConnect = () => false, 3, 1.milli)
      assertEquals(outcome, BloopServer.ZombieOutcome.Deleted)
      assert(!Files.exists(files.pidFile))
      assert(!Files.exists(files.socketPaths.path))
    }
  }

  test("files are not deleted while another process holds the lock") {
    withLockFiles { files =>
      val channel = FileChannel.open(files.lockFile, StandardOpenOption.WRITE)
      val lock = channel.lock()
      try {
        val outcome = BloopServer.handleZombie(files, canConnect = () => false, 3, 1.milli)
        assertEquals(outcome, BloopServer.ZombieOutcome.Locked)
        assert(allExist(files))
      } finally {
        lock.release()
        channel.close()
      }
    }
  }
}
