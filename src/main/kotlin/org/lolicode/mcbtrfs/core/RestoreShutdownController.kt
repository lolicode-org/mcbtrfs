package org.lolicode.mcbtrfs.core

import org.slf4j.LoggerFactory

/**
 * Coordinates clean non-zero JVM exit for `systemd` restore-restarts without ever
 * swallowing crash errors or deadlocking Vanilla's `Server Shutdown Thread` (`Main$1`).
 */
object RestoreShutdownController {
	private val LOGGER = LoggerFactory.getLogger("mcbtrfs")

	@Volatile
	private var cleanRestoreHaltArmed: Boolean = false

	@Volatile
	private var serverCrashed: Boolean = false

	@Volatile
	private var configuredExitCode: Int? = null

	fun reset() {
		cleanRestoreHaltArmed = false
		serverCrashed = false
		configuredExitCode = null
	}

	@JvmStatic
	fun markServerCrashed() {
		serverCrashed = true
		cleanRestoreHaltArmed = false
	}

	fun armRestoreExit(exitCode: Int?) {
		configuredExitCode = exitCode?.takeIf { it in 1..255 }
		cleanRestoreHaltArmed = !serverCrashed && configuredExitCode != null
	}

	internal fun isRestoreExitArmed(): Boolean =
		cleanRestoreHaltArmed && !serverCrashed && configuredExitCode != null

	fun hasServerCrashed(): Boolean = serverCrashed

	/**
	 * Invoked at `@At("TAIL")` of `DedicatedServer.onServerExit()` after `stopServer()` and
	 * `SERVER_STOPPED` have completed.
	 *
	 * Because `Main$1` ("Server Shutdown Thread") calls `dedicatedServer.halt(true)` -> `serverThread.join()`,
	 * calling `System.exit()` directly on `"Server thread"` would deadlock! Instead we spawn a
	 * non-daemon helper thread that joins `"Server thread"` first and then invokes `System.exit(code)`.
	 */
	@JvmStatic
	fun onDedicatedServerExitTail() {
		val code = configuredExitCode
		if (!cleanRestoreHaltArmed || serverCrashed || code == null || code == 0) {
			return
		}
		cleanRestoreHaltArmed = false
		val serverThread = Thread.currentThread()
		LOGGER.info("Spawning restore exit helper to terminate JVM with exit code {} for restart", code)
		val exitHelper = Thread({
			try {
				serverThread.join(10_000L)
			} catch (_: InterruptedException) {
				Thread.currentThread().interrupt()
			}
			System.exit(code)
		}, "mcbtrfs-exit")
		exitHelper.isDaemon = false
		exitHelper.start()
	}
}
