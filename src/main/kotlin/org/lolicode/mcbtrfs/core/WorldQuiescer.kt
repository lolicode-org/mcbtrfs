package org.lolicode.mcbtrfs.core

import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class QuiesceSnapshotTimings(
	val saveDurationMs: Long,
	val ioctlDurationMs: Long,
)

interface WorldQuiescer {
	fun saveAndSnapshot(
		sourceWorld: Path,
		destStagingDir: Path,
		destName: String,
		ops: BtrfsOps,
	): QuiesceSnapshotTimings

	/**
	 * Called from `SERVER_STOPPING` on `ServerThread` before draining `mcbtrfs-worker`.
	 * Cancels any pending `server.execute(...)` wait immediately so shutdown never deadlocks.
	 */
	fun cancelForShutdown() {}
}

/**
 * Runs world save + atomic `BTRFS_IOC_SNAP_CREATE_V2` synchronously inside one `ServerThread`
 * turn with an allocation-free `finally` block restoring each `ServerLevel.noSave` verbatim.
 */
class MinecraftWorldQuiescer(
	private val server: MinecraftServer,
) : WorldQuiescer {
	private val shuttingDown = AtomicBoolean(false)
	private val inFlightFuture = AtomicReference<CompletableFuture<QuiesceSnapshotTimings>?>(null)

	override fun cancelForShutdown() {
		shuttingDown.set(true)
		inFlightFuture.getAndSet(null)?.completeExceptionally(
			CancellationException("Snapshot quiesce aborted because server is stopping"),
		)
	}

	override fun saveAndSnapshot(
		sourceWorld: Path,
		destStagingDir: Path,
		destName: String,
		ops: BtrfsOps,
	): QuiesceSnapshotTimings {
		if (shuttingDown.get() || !server.isRunning) {
			throw CancellationException("Server is stopping; aborting live world quiesce")
		}
		if (server.isSameThread) {
			return runOnServerThread(sourceWorld, destStagingDir, destName, ops)
		}

		val future = CompletableFuture<QuiesceSnapshotTimings>()
		inFlightFuture.set(future)

		// Re-check after publishing future to close the race with concurrent cancelForShutdown()
		if (shuttingDown.get() || !server.isRunning) {
			inFlightFuture.compareAndSet(future, null)
			throw CancellationException("Server is stopping; aborting live world quiesce")
		}

		server.execute {
			if (shuttingDown.get() || future.isDone) {
				future.completeExceptionally(CancellationException("Server is stopping; aborting live world quiesce"))
				return@execute
			}
			try {
				future.complete(runOnServerThread(sourceWorld, destStagingDir, destName, ops))
			} catch (t: Throwable) {
				future.completeExceptionally(t)
			}
		}

		return try {
			future.get()
		} catch (e: ExecutionException) {
			throw e.cause ?: e
		} finally {
			inFlightFuture.compareAndSet(future, null)
		}
	}

	private fun runOnServerThread(
		sourceWorld: Path,
		destStagingDir: Path,
		destName: String,
		ops: BtrfsOps,
	): QuiesceSnapshotTimings {
		val collected = ArrayList<ServerLevel>()
		for (level in server.allLevels) {
			collected.add(level)
		}
		// Pre-allocate fixed arrays so finally performs zero heap allocations even under OOM.
		val levels = collected.toTypedArray()
		val priorNoSave = BooleanArray(levels.size)
		for (i in levels.indices) {
			priorNoSave[i] = levels[i].noSave
		}

		try {
			for (i in levels.indices) {
				levels[i].noSave = true
			}
			val t0 = System.nanoTime()
			server.saveEverything(true, true, true)
			val t1 = System.nanoTime()
			ops.createSnapshot(sourceWorld, destStagingDir, destName, readOnly = true)
			val t2 = System.nanoTime()
			return QuiesceSnapshotTimings(
				saveDurationMs = (t1 - t0) / 1_000_000L,
				ioctlDurationMs = (t2 - t1) / 1_000_000L,
			)
		} finally {
			for (i in levels.indices) {
				levels[i].noSave = priorNoSave[i]
			}
		}
	}
}
