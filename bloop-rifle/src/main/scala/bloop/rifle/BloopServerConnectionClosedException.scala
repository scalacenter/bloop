package bloop.rifle

import java.io.IOException

/**
 * Fails the BSP requests that were still waiting for a response when the connection to the Bloop
 * server was lost (the server exited, or the connection was shut down), and the ones sent after
 * that.
 */
final class BloopServerConnectionClosedException(message: String, cause: Throwable)
    extends IOException(message, cause) {
  def this(message: String) = this(message, null)
}
