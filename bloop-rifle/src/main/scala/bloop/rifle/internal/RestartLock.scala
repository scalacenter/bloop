package bloop.rifle.internal

import bloop.rifle.BloopRifleLogger

import java.nio.channels.{FileChannel, FileLock, OverlappingFileLockException}
import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.{ConcurrentHashMap, TimeUnit}

import scala.concurrent.duration._

/**
 * Lets one client at a time decide whether to restart a Bloop server, across processes (an OS
 * file lock, released by the OS if its holder dies) and within a process (file locks are held
 * per JVM, so threads of one JVM are serialized with an in-memory lock too).
 *
 * If the lock can't be had within the given time, the body is run without it, which is what
 * happened before the lock existed, and a warning is logged.
 */
private[rifle] object RestartLock {

  private val inProcessLocks = new ConcurrentHashMap[Path, ReentrantLock]

  private val pollPeriod = 100.millis

  def withLock[T](lockFile: Path, timeout: FiniteDuration, logger: BloopRifleLogger)(
      body: => T
  ): T = {
    val key = lockFile.toAbsolutePath.normalize
    val deadline = timeout.fromNow
    val jvmLock = inProcessLocks.computeIfAbsent(key, _ => new ReentrantLock)

    def withoutLock(): T = {
      logger.info(
        s"Warning: could not get the Bloop restart lock $lockFile within $timeout, going on without it"
      )
      body
    }

    if (!jvmLock.tryLock(math.max(0L, deadline.timeLeft.toMillis), TimeUnit.MILLISECONDS))
      withoutLock()
    else
      try {
        Files.createDirectories(key.getParent)
        val channel = FileChannel.open(key, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        try {
          def tryLock(): FileLock =
            try channel.tryLock()
            catch { case _: OverlappingFileLockException => null }
          var lock = tryLock()
          while (lock == null && deadline.hasTimeLeft()) {
            Thread.sleep(pollPeriod.toMillis)
            lock = tryLock()
          }
          if (lock == null) withoutLock()
          else {
            logger.debug(s"Got the Bloop restart lock $lockFile")
            try body
            finally lock.release()
          }
        } finally channel.close()
      } finally jvmLock.unlock()
  }
}
