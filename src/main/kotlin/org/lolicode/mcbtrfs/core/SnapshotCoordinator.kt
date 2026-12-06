package org.lolicode.mcbtrfs.core

import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.storage.RestoreFailureAlert
import org.lolicode.mcbtrfs.storage.RestoreJournal
import org.lolicode.mcbtrfs.storage.RestorePhase
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class WorkerState(val langKey: String) {
	IDLE("state.idle"),
	CREATING("state.creating"),
	TRASHING("state.trashing"),
	PRUNING("state.pruning"),
	DRAINING_RESTORE("state.draining_restore"),
	STOPPING("state.stopping"),
}

private enum class LifecycleState {
	RUNNING,
	DRAINING_RESTORE,
	STOPPING,
}

private enum class WorkerOp {
	IDLE,
	CREATING,
	PRUNING,
	TRASHING,
}

data class SnapshotCatalogView(
	val entries: List<SnapshotMeta>,
	val entriesById: Map<Long, SnapshotMeta>,
	val autoEntries: List<SnapshotMeta> = emptyList(),
	val scheduledEntries: List<SnapshotMeta> = emptyList(),
	val startupEntries: List<SnapshotMeta> = emptyList(),
	val shutdownEntries: List<SnapshotMeta> = emptyList(),
	val manualEntries: List<SnapshotMeta> = emptyList(),
	val preRestoreEntries: List<SnapshotMeta> = emptyList(),
	val pinnedEntries: List<SnapshotMeta> = emptyList(),
	val notedEntries: List<SnapshotMeta> = emptyList(),
	val entriesByCreatorKey: Map<String, List<SnapshotMeta>> = emptyMap(),
	val creatorDisplayByKey: Map<String, String> = emptyMap(),
	val creatorSuggestions: List<String> = emptyList(),
	val latestSnapshotId: Long? = null,
	val workerState: WorkerState,
	val pendingTrashCount: Int,
	val lastSpaceEval: SpaceEvaluation?,
	val activeAlert: RestoreFailureAlert?,
) {
	val scheduledCount: Int get() = scheduledEntries.size
	val startupCount: Int get() = startupEntries.size
	val shutdownCount: Int get() = shutdownEntries.size
	val lifecycleCount: Int get() = startupEntries.size + shutdownEntries.size
	val manualCount: Int get() = manualEntries.size
	val preRestoreCount: Int get() = preRestoreEntries.size
	val pinnedCount: Int get() = pinnedEntries.size
}

sealed interface CreateOutcome {
	data class Success(val meta: SnapshotMeta) : CreateOutcome
	data class SpaceInsufficient(val evaluation: SpaceEvaluation) : CreateOutcome
	data object Busy : CreateOutcome
	data object Stopping : CreateOutcome
	data class Failed(val error: Throwable) : CreateOutcome
}

sealed interface DeleteOutcome {
	data class Success(val deleted: SnapshotMeta) : DeleteOutcome
	data object NotFound : DeleteOutcome
	data object Pinned : DeleteOutcome
	data object StagedForRestore : DeleteOutcome
	data object Busy : DeleteOutcome
	data object Stopping : DeleteOutcome
	data class Failed(val error: Throwable) : DeleteOutcome
}

sealed interface PinOutcome {
	data class Updated(val meta: SnapshotMeta) : PinOutcome
	data class AlreadyInState(val meta: SnapshotMeta) : PinOutcome
	data object NotFound : PinOutcome
	data object Busy : PinOutcome
	data object Stopping : PinOutcome
	data class Failed(val error: Throwable) : PinOutcome
}

sealed interface NoteOutcome {
	data class Updated(val meta: SnapshotMeta, val previousNote: String) : NoteOutcome
	data class Unchanged(val meta: SnapshotMeta) : NoteOutcome
	data object NotFound : NoteOutcome
	data object Busy : NoteOutcome
	data object Stopping : NoteOutcome
	data class Failed(val error: Throwable) : NoteOutcome
}

data class PendingRestoreView(
	val targetId: Long,
	val initiatorUuid: UUID?,
	val initiatorName: String,
	val isConfirmedCountdown: Boolean,
	val remainingSeconds: Int,
)

sealed interface PruneOutcome {
	data class Success(val removedIds: List<Long>) : PruneOutcome
	data object Busy : PruneOutcome
	data object Stopping : PruneOutcome
	data class Failed(val error: Throwable) : PruneOutcome
}

sealed interface RestoreStageOutcome {
	data class Prompted(val meta: SnapshotMeta, val timeoutSeconds: Int) : RestoreStageOutcome
	data class AlreadyPending(
		val pendingTargetId: Long,
		val initiatorUuid: UUID?,
		val initiatorName: String,
	) : RestoreStageOutcome
	data object NotFound : RestoreStageOutcome
	data object Stopping : RestoreStageOutcome
}

sealed interface RestoreConfirmOutcome {
	data class Confirmed(val targetId: Long, val countdownSeconds: Int) : RestoreConfirmOutcome
	data object NoPending : RestoreConfirmOutcome
	data object Expired : RestoreConfirmOutcome
	data class TargetMismatch(val expectedTargetId: Long) : RestoreConfirmOutcome
	data class WrongInitiator(val expectedInitiatorName: String) : RestoreConfirmOutcome
	data object TargetMissing : RestoreConfirmOutcome
	data object Stopping : RestoreConfirmOutcome
	data class Failed(val error: Throwable) : RestoreConfirmOutcome
}

sealed interface RestoreCancelOutcome {
	data class Cancelled(val targetId: Long) : RestoreCancelOutcome
	data object NothingToCancel : RestoreCancelOutcome
	data object TooLate : RestoreCancelOutcome
	data class Failed(val error: Throwable) : RestoreCancelOutcome
}

private data class PendingRestoreConfirmation(
	val targetId: Long,
	val expiresAtMonoNanos: Long,
	val initiatorUuid: UUID?,
	val initiatorName: String,
)

private data class ActiveRestoreCountdown(
	val targetId: Long,
	val initiatorUuid: UUID?,
	val initiatorName: String,
	val remainingSeconds: Int,
	val nextStepMonoNanos: Long,
	val onCountdownBroadcast: (secondsLeft: Int, targetId: Long) -> Unit,
	val onExecuteHalt: () -> Unit,
)

private data class CreateRequest(
	val trigger: SnapshotTrigger,
	val pinned: Boolean,
	val note: String,
	val initiatorUuid: UUID?,
	val initiatorName: String,
	val onlinePlayersSupplier: () -> Int,
	val capturedActivityGeneration: Long,
	val callback: (CreateOutcome) -> Unit,
)

/**
 * Single-writer coordinator managing:
 * - Orthogonal [LifecycleState] (`RUNNING`, `DRAINING_RESTORE`, `STOPPING`) and [WorkerOp] (`IDLE`, `CREATING`, `PRUNING`, `TRASHING`).
 * - One serialized `mcbtrfs-worker` background thread.
 * - Cooperative inline yielding during `.trash/` batch unlinks so incoming `CREATE`, `DELETE` Phase A, `PIN`/`UNPIN`, and `NOTE`
 *   execute promptly without Btrfs transaction contention.
 * - Lock-free immutable `volatile` [SnapshotCatalogView] for read commands.
 * - Restore confirmation (same-initiator enforced), durable journal write on confirm, countdown, worker drain on `SERVER_STOPPING`,
 *   and late `SERVER_STOPPED` exit-code arming & closed-world shutdown snapshot.
 * - Session-scoped in-memory [RestoreFailureAlert] delivered at most once per eligible player.
 */
class SnapshotCoordinator(
	private val worldDir: Path,
	private val levelName: String,
	private val mcVersion: String,
	initialConfig: ModConfig,
	private val repo: SnapshotRepository,
	private val ops: BtrfsOps,
	private val quiescer: WorldQuiescer,
	initialAlert: RestoreFailureAlert? = null,
	val clock: Clock = Clock.systemUTC(),
	private val nanoClock: () -> Long = System::nanoTime,
) {
	private val stateLock = Any()

	@Volatile
	var config: ModConfig = initialConfig
		private set

	val scheduler: SnapshotScheduler = SnapshotScheduler()

	private val worker = Executors.newSingleThreadExecutor { r ->
		Thread(r, "mcbtrfs-worker").apply { isDaemon = false }
	}

	private var lifecycleState: LifecycleState = LifecycleState.RUNNING
	private var activeWorkerOp: WorkerOp = WorkerOp.IDLE
	private val entriesList = ArrayList<SnapshotMeta>()
	private var latestSnapshotId: Long? = null
	private val trashQueue = ArrayDeque<Path>()
	private var lastSpaceEval: SpaceEvaluation? = null
	private var lastSpaceEvalMonoNanos: Long = 0L
	private var hasSpaceEvalTimestamp: Boolean = false
	private var lastNotifiedSpaceStatus: SpaceStatus = SpaceStatus.HEALTHY

	// High-priority operations (CREATE, DELETE Phase A, PIN/UNPIN, NOTE) checked between `.trash/` unlink batches
	private val pendingPriorityOps = ConcurrentLinkedQueue<() -> Unit>()
	private val activePriorityOps = AtomicInteger(0)
	private val createActiveOrPending = AtomicBoolean(false)
	private val prunePending = AtomicBoolean(false)
	private val trashRunnerScheduled = AtomicBoolean(false)
	private var inFlightTrashingId: Long? = null

	// Restore confirmation & countdown state (guarded by stateLock)
	private var pendingConfirmation: PendingRestoreConfirmation? = null
	private var activeCountdown: ActiveRestoreCountdown? = null
	private var stagedRestoreTargetId: Long? = null
	private var restoreHaltTriggeredByCountdown: Boolean = false

	// Session-scoped early-boot alert (in-memory only)
	private var activeAlert: RestoreFailureAlert? = initialAlert
	private val alertNotifiedUuids: MutableSet<UUID> = ConcurrentHashMap.newKeySet()
	private val criticalSpaceNotifiedUuids: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

	@Volatile
	var catalogView: SnapshotCatalogView = SnapshotCatalogView(
		entries = emptyList(),
		entriesById = emptyMap(),
		workerState = WorkerState.IDLE,
		pendingTrashCount = 0,
		lastSpaceEval = null,
		activeAlert = initialAlert,
	)
		private set

	var onSpaceStatusAlert: ((SpaceEvaluation) -> Unit)? = null
	var onScheduledSnapshotCompleted: ((SnapshotMeta) -> Unit)? = null

	fun initializeOnStartup() {
		val sweep = repo.sweepOnStartup()
		val initialSpace = try {
			SpaceMonitor.evaluate(repo.levelSnapDir, config.storage, ops)
		} catch (e: Exception) {
			LOGGER.warn("Initial Btrfs space query failed: {}", e.message)
			null
		}
		synchronized(stateLock) {
			entriesList.clear()
			entriesList.addAll(sweep.committedEntries)
			latestSnapshotId = sweep.latestId
			trashQueue.clear()
			trashQueue.addAll(sweep.pendingTrashDirs)
			lastSpaceEval = initialSpace
			if (initialSpace != null) {
				lastSpaceEvalMonoNanos = nanoClock()
				hasSpaceEvalTimestamp = true
			}
			lastNotifiedSpaceStatus = SpaceStatus.HEALTHY
			publishCatalogLocked(rebuildEntries = true)
		}
		if (initialSpace != null) {
			maybeNotifySpaceTransition(initialSpace)
		}
		scheduler.onServerStarted(config, clock.instant(), nanoClock())
		if (sweep.pendingTrashDirs.isNotEmpty()) {
			LOGGER.info("Queued {} leftover .trash/ envelope(s) for background reclamation", sweep.pendingTrashDirs.size)
			scheduleTrashSweep()
		}
	}

	fun updateConfig(newConfig: ModConfig) {
		config = newConfig
		scheduler.onConfigReloaded(newConfig, clock.instant(), nanoClock())
		val reevaluated = synchronized(stateLock) {
			hasSpaceEvalTimestamp = false
			val updated = lastSpaceEval?.report?.let { SpaceMonitor.evaluateReport(it, newConfig.storage) }
			if (updated != null) {
				lastSpaceEval = updated
			}
			publishCatalogLocked()
			updated
		}
		if (reevaluated != null) {
			maybeNotifySpaceTransition(reevaluated)
		}
	}

	fun secondsUntilNextScheduled(): Long? = scheduler.secondsUntilNextScheduled(nanoClock())

	fun onPlayerJoin() {
		scheduler.onPlayerJoin()
	}

	/**
	 * Returns the active session restore/archive alert at most once per player UUID,
	 * for players who either have restore/admin alert permission or are the restore initiator.
	 */
	fun consumeAlertForJoiningPlayer(playerUuid: UUID, hasAlertPermission: Boolean): RestoreFailureAlert? {
		val alert = synchronized(stateLock) { activeAlert } ?: return null
		val isInitiator = alert.initiatorUuid != null && alert.initiatorUuid == playerUuid
		if (!hasAlertPermission && !isInitiator) return null
		return if (alertNotifiedUuids.add(playerUuid)) alert else null
	}

	/**
	 * Notifies joining `mcbtrfs:admin` operators once while disk space remains `CRITICAL`
	 * (covering the case where the server booted into critical disk space before any admin was online).
	 */
	fun consumeCriticalSpaceAlertForJoiningAdmin(playerUuid: UUID, hasAlertPermission: Boolean): SpaceEvaluation? {
		if (!hasAlertPermission) return null
		val eval = synchronized(stateLock) { lastSpaceEval } ?: return null
		if (eval.status != SpaceStatus.CRITICAL) return null
		return if (criticalSpaceNotifiedUuids.add(playerUuid)) eval else null
	}

	fun dismissAlert(actorName: String = "System"): Boolean {
		val dismissed = synchronized(stateLock) {
			val cur = activeAlert ?: return false
			activeAlert = null
			alertNotifiedUuids.clear()
			publishCatalogLocked()
			cur
		}
		LOGGER.info("Dismissed active session alert (kind={}, target=#{}, by={})", dismissed.kind, dismissed.targetId, actorName)
		return true
	}

	/**
	 * Polled every 500 ms from `mcbtrfs-timer` on `ServerThread`.
	 * Elapsed intervals (restore confirmation, countdown, scheduled snapshot cadence) use monotonic `nanoClock`,
	 * while calendar triggers (`dailyPruneTime`) use wall-clock `clock`.
	 */
	fun tickServer(onlinePlayers: Int) = tickServer { onlinePlayers }

	fun tickServer(onlinePlayersSupplier: () -> Int) {
		val wallNow = clock.instant()
		val monoNow = nanoClock()

		// 1. Handle active restore countdown if running (strictly monotonic)
		var broadcastTick: Triple<Int, Long, (Int, Long) -> Unit>? = null
		var triggerHalt: (() -> Unit)? = null
		synchronized(stateLock) {
			// Expire stale unconfirmed restore prompt silently
			val pending = pendingConfirmation
			if (pending != null && (monoNow - pending.expiresAtMonoNanos) > 0L) {
				pendingConfirmation = null
			}

			val cd = activeCountdown
			if (cd != null && (monoNow - cd.nextStepMonoNanos) >= 0L) {
				if (cd.remainingSeconds <= 0) {
					activeCountdown = null
					restoreHaltTriggeredByCountdown = true
					triggerHalt = cd.onExecuteHalt
				} else {
					val sec = cd.remainingSeconds
					if (sec == config.restore.countdownSeconds || sec == 5 || sec <= 3) {
						broadcastTick = Triple(sec, cd.targetId, cd.onCountdownBroadcast)
					}
					activeCountdown = cd.copy(
						remainingSeconds = sec - 1,
						nextStepMonoNanos = monoNow + TimeUnit.SECONDS.toNanos(1L),
					)
				}
			}
		}

		broadcastTick?.let { (sec, id, fn) -> fn(sec, id) }
		triggerHalt?.let { it() }

		// 2. Skip normal scheduler ticks when draining for restore or stopping
		val isRunning = synchronized(stateLock) { lifecycleState == LifecycleState.RUNNING }
		if (!isRunning) return

		val onlinePlayers = onlinePlayersSupplier()
		val action = scheduler.poll(config, onlinePlayers, wallNow, monoNow)
		if (action.shouldCreateScheduled) {
			val capturedGen = action.activityGeneration
			submitCreate(
				trigger = SnapshotTrigger.SCHEDULED,
				pinned = false,
				note = "",
				initiatorUuid = null,
				initiatorName = "Scheduler",
				onlinePlayersSupplier = onlinePlayersSupplier,
			) { outcome ->
				when (outcome) {
					is CreateOutcome.Success -> {
						scheduler.onScheduledSnapshotSucceeded(onlinePlayersSupplier(), capturedGen)
						onScheduledSnapshotCompleted?.invoke(outcome.meta)
					}
					is CreateOutcome.SpaceInsufficient -> LOGGER.error("Scheduled snapshot skipped: {}", outcome.evaluation.technicalReason)
					is CreateOutcome.Failed -> LOGGER.error("Scheduled snapshot failed", outcome.error)
					else -> {}
				}
			}
		}
		if (action.shouldRunDailyPrune) {
			submitAutoPrune()
		}
	}

	fun submitCreate(
		trigger: SnapshotTrigger,
		pinned: Boolean,
		note: String,
		initiatorUuid: UUID?,
		initiatorName: String,
		onlinePlayersSupplier: () -> Int,
		callback: (CreateOutcome) -> Unit,
	) {
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				callback(CreateOutcome.Stopping)
				return
			}
		}

		if (!createActiveOrPending.compareAndSet(false, true)) {
			callback(CreateOutcome.Busy)
			return
		}

		val req = CreateRequest(
			trigger = trigger,
			pinned = pinned,
			note = SnapshotMeta.sanitizeNote(note),
			initiatorUuid = initiatorUuid,
			initiatorName = initiatorName,
			onlinePlayersSupplier = onlinePlayersSupplier,
			capturedActivityGeneration = scheduler.currentActivityGeneration(),
			callback = callback,
		)
		enqueuePriorityOp(
			work = { executeCreateOnWorker(req) },
			managedDecrement = true,
		)
	}

	fun submitDelete(id: Long, actorName: String = "System", callback: (DeleteOutcome) -> Unit) {
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				callback(DeleteOutcome.Stopping)
				return
			}
			if (activeWorkerOp == WorkerOp.CREATING || activeWorkerOp == WorkerOp.PRUNING || createActiveOrPending.get()) {
				callback(DeleteOutcome.Busy)
				return
			}
		}

		enqueuePriorityOp(
			work = {
				val outcome = try {
					executeDeletePhaseAOnWorker(id, actorName)
				} finally {
					activePriorityOps.decrementAndGet()
				}
				callback(outcome)
			},
			managedDecrement = true,
		)
	}

	fun submitSetPinned(id: Long, pinned: Boolean, actorName: String = "System", callback: (PinOutcome) -> Unit) {
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				callback(PinOutcome.Stopping)
				return
			}
			if (activeWorkerOp == WorkerOp.CREATING || activeWorkerOp == WorkerOp.PRUNING || createActiveOrPending.get()) {
				callback(PinOutcome.Busy)
				return
			}
		}

		enqueuePriorityOp(
			work = {
				val outcome = try {
					executeSetPinnedOnWorker(id, pinned, actorName)
				} finally {
					activePriorityOps.decrementAndGet()
				}
				callback(outcome)
			},
			managedDecrement = true,
		)
	}

	fun submitSetNote(id: Long, rawNote: String, actorName: String = "System", callback: (NoteOutcome) -> Unit) {
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				callback(NoteOutcome.Stopping)
				return
			}
			if (activeWorkerOp == WorkerOp.CREATING || activeWorkerOp == WorkerOp.PRUNING || createActiveOrPending.get()) {
				callback(NoteOutcome.Busy)
				return
			}
		}

		val sanitized = SnapshotMeta.sanitizeNote(rawNote)
		enqueuePriorityOp(
			work = {
				val outcome = try {
					executeSetNoteOnWorker(id, sanitized, actorName)
				} finally {
					activePriorityOps.decrementAndGet()
				}
				callback(outcome)
			},
			managedDecrement = true,
		)
	}

	fun currentPendingRestore(): PendingRestoreView? = synchronized(stateLock) {
		val cd = activeCountdown
		if (cd != null) {
			return PendingRestoreView(
				targetId = cd.targetId,
				initiatorUuid = cd.initiatorUuid,
				initiatorName = cd.initiatorName,
				isConfirmedCountdown = true,
				remainingSeconds = cd.remainingSeconds.coerceAtLeast(0),
			)
		}
		val pending = pendingConfirmation ?: return null
		val remNanos = pending.expiresAtMonoNanos - nanoClock()
		if (remNanos <= 0L) {
			pendingConfirmation = null
			return null
		}
		PendingRestoreView(
			targetId = pending.targetId,
			initiatorUuid = pending.initiatorUuid,
			initiatorName = pending.initiatorName,
			isConfirmedCountdown = false,
			remainingSeconds = ((remNanos + TimeUnit.SECONDS.toNanos(1L) - 1L) / TimeUnit.SECONDS.toNanos(1L))
				.toInt()
				.coerceAtLeast(1),
		)
	}

	fun submitManualPrune(actorName: String = "System", callback: (PruneOutcome) -> Unit) {
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				callback(PruneOutcome.Stopping)
				return
			}
			if (activeWorkerOp != WorkerOp.IDLE ||
				createActiveOrPending.get() ||
				activePriorityOps.get() > 0 ||
				pendingPriorityOps.isNotEmpty()
			) {
				callback(PruneOutcome.Busy)
				return
			}
		}

		if (!trySubmitToWorker {
				val outcome = executePruneOnWorker(actorName)
				callback(outcome)
			}
		) {
			callback(PruneOutcome.Stopping)
		}
	}

	fun submitAutoPrune() {
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) return
		}
		if (!prunePending.compareAndSet(false, true)) return
		val submitted = trySubmitToWorker {
			prunePending.set(false)
			synchronized(stateLock) {
				if (lifecycleState != LifecycleState.RUNNING) return@trySubmitToWorker
			}
			executePruneOnWorker("AutoPrune")
		}
		if (!submitted) {
			prunePending.set(false)
		}
	}

	fun requestRestore(id: Long, initiatorUuid: UUID?, initiatorName: String): RestoreStageOutcome = synchronized(stateLock) {
		if (lifecycleState != LifecycleState.RUNNING) {
			return RestoreStageOutcome.Stopping
		}
		val monoNow = nanoClock()
		val existing = pendingConfirmation
		if (existing != null && (monoNow - existing.expiresAtMonoNanos) <= 0L) {
			return RestoreStageOutcome.AlreadyPending(existing.targetId, existing.initiatorUuid, existing.initiatorName)
		}
		if (inFlightTrashingId == id) {
			return RestoreStageOutcome.NotFound
		}
		val meta = entriesList.firstOrNull { it.id == id } ?: return RestoreStageOutcome.NotFound
		val timeoutSec = config.restore.confirmationTimeoutSeconds
		pendingConfirmation = PendingRestoreConfirmation(
			targetId = id,
			expiresAtMonoNanos = monoNow + TimeUnit.SECONDS.toNanos(timeoutSec.toLong()),
			initiatorUuid = initiatorUuid,
			initiatorName = initiatorName,
		)
		RestoreStageOutcome.Prompted(meta, timeoutSec)
	}

	/**
	 * Confirms a pending restore prompt. Enforces that [targetId] matches the pending snapshot ID
	 * and that the caller matches the original initiator (`player.uuid == pending.initiatorUuid`,
	 * or console-to-console `null == null`).
	 * Writes `state/restore-journal.json` immediately on confirm so a mid-countdown crash still rolls back.
	 */
	fun confirmRestore(
		targetId: Long,
		callerUuid: UUID?,
		onCountdownBroadcast: (secondsLeft: Int, targetId: Long) -> Unit,
		onExecuteHalt: () -> Unit,
	): RestoreConfirmOutcome {
		val pending: PendingRestoreConfirmation
		val targetMeta: SnapshotMeta
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				return RestoreConfirmOutcome.Stopping
			}
			val current = pendingConfirmation ?: return RestoreConfirmOutcome.NoPending
			if ((nanoClock() - current.expiresAtMonoNanos) > 0L) {
				pendingConfirmation = null
				return RestoreConfirmOutcome.Expired
			}
			if (current.targetId != targetId) {
				return RestoreConfirmOutcome.TargetMismatch(current.targetId)
			}
			if (current.initiatorUuid != callerUuid) {
				return RestoreConfirmOutcome.WrongInitiator(current.initiatorName)
			}
			pending = current
			if (inFlightTrashingId == pending.targetId) {
				pendingConfirmation = null
				return RestoreConfirmOutcome.TargetMissing
			}
			targetMeta = entriesList.firstOrNull { it.id == pending.targetId } ?: run {
				pendingConfirmation = null
				return RestoreConfirmOutcome.TargetMissing
			}
			// Reserve lifecycle transition & protect target ID immediately BEFORE writing journal so
			// an active prune loop cannot trash targetMeta while journal is being written.
			pendingConfirmation = null
			stagedRestoreTargetId = targetMeta.id
			lifecycleState = LifecycleState.DRAINING_RESTORE
			publishCatalogLocked()
		}

		// Write durable restore journal immediately upon confirmation
		try {
			val preRestoreId = repo.allocateNextId()
			val preRestoreDir = SnapshotRepository.formatEnvelopeDirName(
				id = preRestoreId,
				createdAt = clock.instant(),
				trigger = SnapshotTrigger.PRE_RESTORE,
			)
			val journal = RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = targetMeta.id,
				targetDirName = targetMeta.dirName,
				targetSubvolUuid = targetMeta.subvolUuid,
				preRestoreId = preRestoreId,
				preRestoreDirName = preRestoreDir,
				originalWorldUuid = null,
				newWorldUuid = null,
				stagingSubvolName = RestoreJournal.stagingSubvolNameFor(preRestoreId),
				initiatorUuid = pending.initiatorUuid?.toString(),
				initiatorName = pending.initiatorName,
				requestedAtEpochMs = clock.instant().toEpochMilli(),
			)
			repo.writeRestoreJournal(journal)
		} catch (e: Exception) {
			LOGGER.error("Failed to write restore-journal.json for snapshot #{}", targetMeta.id, e)
			synchronized(stateLock) {
				stagedRestoreTargetId = null
				if (lifecycleState == LifecycleState.DRAINING_RESTORE) {
					lifecycleState = LifecycleState.RUNNING
				}
				publishCatalogLocked()
			}
			return RestoreConfirmOutcome.Failed(e)
		}

		val countdownSec = config.restore.countdownSeconds
		synchronized(stateLock) {
			if (lifecycleState == LifecycleState.DRAINING_RESTORE) {
				activeCountdown = ActiveRestoreCountdown(
					targetId = targetMeta.id,
					initiatorUuid = pending.initiatorUuid,
					initiatorName = pending.initiatorName,
					remainingSeconds = countdownSec,
					nextStepMonoNanos = nanoClock(),
					onCountdownBroadcast = onCountdownBroadcast,
					onExecuteHalt = onExecuteHalt,
				)
				publishCatalogLocked()
			}
		}
		LOGGER.info(
			"Staged restore to snapshot #{} ({}) (by={}); initiating {}s shutdown countdown",
			targetMeta.id,
			targetMeta.dirName,
			pending.initiatorName,
			countdownSec,
		)
		return RestoreConfirmOutcome.Confirmed(targetMeta.id, countdownSec)
	}

	fun cancelRestore(actorName: String = "System"): RestoreCancelOutcome {
		val cancelledId: Long
		val wasCountdown: Boolean
		val savedCountdown: ActiveRestoreCountdown?
		synchronized(stateLock) {
			if (restoreHaltTriggeredByCountdown || lifecycleState == LifecycleState.STOPPING) {
				return RestoreCancelOutcome.TooLate
			}
			val cd = activeCountdown
			if (cd != null || lifecycleState == LifecycleState.DRAINING_RESTORE) {
				cancelledId = cd?.targetId ?: stagedRestoreTargetId ?: return RestoreCancelOutcome.NothingToCancel
				// Pause countdown ticks while removing restore-journal.json, keeping stagedRestoreTargetId
				// and DRAINING_RESTORE intact until journal removal actually succeeds!
				savedCountdown = cd
				activeCountdown = null
				wasCountdown = true
			} else {
				val pending = pendingConfirmation ?: return RestoreCancelOutcome.NothingToCancel
				cancelledId = pending.targetId
				pendingConfirmation = null
				savedCountdown = null
				wasCountdown = false
			}
		}

		if (wasCountdown) {
			try {
				repo.deleteRestoreJournal()
			} catch (e: Exception) {
				LOGGER.error("Failed to remove restore-journal.json while cancelling restore #{}; keeping target protected", cancelledId, e)
				synchronized(stateLock) {
					if (lifecycleState == LifecycleState.DRAINING_RESTORE && activeCountdown == null && savedCountdown != null) {
						activeCountdown = savedCountdown
					}
				}
				return RestoreCancelOutcome.Failed(e)
			}

			val hasTrash: Boolean
			synchronized(stateLock) {
				stagedRestoreTargetId = null
				if (lifecycleState == LifecycleState.DRAINING_RESTORE) {
					lifecycleState = LifecycleState.RUNNING
				}
				publishCatalogLocked()
				hasTrash = trashQueue.isNotEmpty() && lifecycleState == LifecycleState.RUNNING
			}
			LOGGER.info("Cancelled active restore countdown for snapshot #{} (by={})", cancelledId, actorName)
			if (hasTrash) {
				scheduleTrashSweep()
			}
		} else {
			LOGGER.info("Cancelled pending restore confirmation for snapshot #{} (by={})", cancelledId, actorName)
		}
		return RestoreCancelOutcome.Cancelled(cancelledId)
	}

	fun refreshSpaceEvaluation(force: Boolean = false): SpaceEvaluation? {
		if (!force) {
			val cached = synchronized(stateLock) {
				val existing = lastSpaceEval
				if (hasSpaceEvalTimestamp && existing != null) {
					val ageNanos = nanoClock() - lastSpaceEvalMonoNanos
					if (ageNanos in 0L..<SPACE_EVAL_CACHE_TTL_NANOS) existing else null
				} else {
					null
				}
			}
			if (cached != null) return cached
		}
		return try {
			val eval = SpaceMonitor.evaluate(repo.levelSnapDir, config.storage, ops)
			synchronized(stateLock) {
				lastSpaceEval = eval
				lastSpaceEvalMonoNanos = nanoClock()
				hasSpaceEvalTimestamp = true
				publishCatalogLocked()
			}
			maybeNotifySpaceTransition(eval)
			eval
		} catch (e: Exception) {
			LOGGER.warn("Failed to evaluate Btrfs space: {}", e.message)
			null
		}
	}

	/**
	 * Phase 1 of shutdown — called from `ServerLifecycleEvents.SERVER_STOPPING` (`HEAD` of `stopServer()`).
	 * Transitions to `STOPPING`, cancels any pending `WorldQuiescer` future (preventing a 60s deadlock
	 * because `runServer()` no longer drains `server.execute()`), and drains/joins `mcbtrfs-worker`.
	 */
	fun onServerStopping() {
		synchronized(stateLock) {
			activeCountdown = null
			pendingConfirmation = null
			lifecycleState = LifecycleState.STOPPING
			publishCatalogLocked()
		}

		// Immediately abort any worker waiting on ServerThread's `server.execute(...)` queue
		quiescer.cancelForShutdown()

		worker.shutdown()
		val timeoutSec = config.worker.shutdownDrainTimeoutSeconds.toLong()
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
		var waitedSec = 0L

		while (!worker.isTerminated) {
			val remainingNanos = deadline - System.nanoTime()
			if (remainingNanos <= 0L) {
				LOGGER.warn(
					"Snapshot background worker did not finish within {}s; interrupting batch cleanup (remaining .trash/ items will safely resume on next boot)",
					timeoutSec,
				)
				worker.shutdownNow()
				worker.awaitTermination(5, TimeUnit.SECONDS)
				break
			}
			val stepNanos = minOf(remainingNanos, TimeUnit.SECONDS.toNanos(5))
			if (worker.awaitTermination(stepNanos, TimeUnit.NANOSECONDS)) {
				break
			}
			waitedSec += 5L
			LOGGER.info("Waiting for Btrfs snapshot background task to finish ({}s / {}s)...", waitedSec, timeoutSec)
		}

		// Drain any un-executed priority ops strictly AFTER worker termination so only one thread touches them.
		if (worker.isTerminated) {
			drainPendingPriorityOpsOnWorker()
		}
	}

	/**
	 * Phase 2 of shutdown — called from a late phase of `ServerLifecycleEvents.SERVER_STOPPED` (`TAIL` of `stopServer()`),
	 * strictly AFTER `stopServer()` has saved & closed all worlds, other mods' `SERVER_STOPPED` handlers have finished,
	 * and `mcbtrfs-worker` is completely terminated.
	 */
	fun onServerStopped() {
		val (countdownHaltedForRestore, hasStagedRestore) = synchronized(stateLock) {
			restoreHaltTriggeredByCountdown to (stagedRestoreTargetId != null)
		}

		if (countdownHaltedForRestore) {
			// Only arm exit code after stopServer() completed without throwing AND our own countdown halted the server.
			RestoreShutdownController.armRestoreExit(config.restore.restartExitCode)
			return
		}

		if (hasStagedRestore) {
			// External SIGTERM or manual /stop arrived during countdown: keep restore-journal.json staged for next manual start,
			// but do NOT arm restartExitCode so systemd stays cleanly stopped.
			LOGGER.warn("Server stopped externally during restore countdown; restore-journal.json remains staged and will execute on the next server start (restart exit code not armed).")
			return
		}

		if (config.schedule.snapshotOnShutdown) {
			if (RestoreShutdownController.hasServerCrashed()) {
				LOGGER.warn("Skipping shutdown snapshot because the server exited after a crash")
				return
			}
			if (!worker.isTerminated) {
				LOGGER.warn("Skipping shutdown snapshot because the background snapshot worker did not finish draining cleanly")
				return
			}
			LOGGER.info("Taking configured closed-world shutdown snapshot...")
			executeClosedWorldShutdownSnapshot()
		}
	}

	/** Convenience wrapper for tests that do not run Minecraft's full `stopServer()` lifecycle. */
	fun shutdownAndDrain(onlinePlayers: Int) {
		onServerStopping()
		onServerStopped()
	}

	private fun executeClosedWorldShutdownSnapshot() {
		try {
			val spaceEval = SpaceMonitor.evaluate(repo.levelSnapDir, config.storage, ops)
			if (spaceEval.status == SpaceStatus.CRITICAL) {
				LOGGER.warn("Shutdown snapshot skipped due to critical disk space: {}", spaceEval.technicalReason)
				return
			}
			val createdAt = clock.instant()
			val id = repo.allocateNextId()
			val dirName = SnapshotRepository.formatEnvelopeDirName(id, createdAt, SnapshotTrigger.SHUTDOWN)
			val stagingEnv = repo.createStagingEnvelopeDir(dirName)
			try {
				val t0 = System.nanoTime()
				ops.createSnapshot(worldDir, stagingEnv, SnapshotRepository.SUBVOL_DIR_NAME, readOnly = true)
				val ioctlMs = (System.nanoTime() - t0) / 1_000_000L
				val subvolInfo = ops.getSubvolInfo(stagingEnv.resolve(SnapshotRepository.SUBVOL_DIR_NAME))
				val meta = SnapshotMeta(
					id = id,
					dirName = dirName,
					createdAtEpochMs = createdAt.toEpochMilli(),
					trigger = SnapshotTrigger.SHUTDOWN,
					pinned = false,
					note = "",
					mcVersion = mcVersion,
					levelName = levelName,
					subvolId = subvolInfo.treeId,
					subvolUuid = subvolInfo.uuid.toString(),
					parentSubvolUuid = subvolInfo.parentUuid?.toString(),
					initiatorUuid = null,
					initiatorName = "Shutdown",
					saveDurationMs = 0L,
					ioctlDurationMs = ioctlMs,
				)
				repo.writeEnvelopeMeta(stagingEnv, meta)
				repo.promoteStagingEnvelope(meta)
				synchronized(stateLock) {
					entriesList.add(0, meta)
					entriesList.sortByDescending { it.id }
					latestSnapshotId = meta.id
					publishCatalogLocked(rebuildEntries = true)
				}
				LOGGER.info("Committed closed-world shutdown snapshot #{} ({}, ioctlMs={})", meta.id, meta.dirName, ioctlMs)

				if (config.retention.pruneAfterCreate) {
					runClosedWorldShutdownPrunePhaseA()
				}
			} catch (t: Throwable) {
				try {
					repo.moveStagingToTrash(dirName)
				} catch (_: Exception) {
				}
				throw t
			}
		} catch (t: Throwable) {
			LOGGER.error("Shutdown snapshot failed", t)
		}
	}

	/**
	 * Performs fast Phase A logical retention pruning after a closed-world shutdown snapshot,
	 * moving expired envelopes to `.trash/` so Phase B physical reclaim runs on next startup.
	 */
	private fun runClosedWorldShutdownPrunePhaseA() {
		try {
			val toPrune = synchronized(stateLock) {
				RetentionPolicy.selectToPrune(entriesList, config.retention, emptySet())
			}
			if (toPrune.isEmpty()) return
			val removedIds = ArrayList<Long>()
			for (entry in toPrune) {
				val remaining = synchronized(stateLock) {
					val current = entriesList.firstOrNull { it.id == entry.id }
					if (current == null || current.pinned) null else entriesList.filter { it.id != entry.id }
				} ?: continue
				val phaseA = repo.trashEnvelopePhaseA(entry, remaining)
				synchronized(stateLock) {
					entriesList.removeIf { it.id == entry.id }
					latestSnapshotId = phaseA.latestId
					trashQueue.addLast(phaseA.trashDir)
					publishCatalogLocked(rebuildEntries = true)
				}
				removedIds.add(entry.id)
			}
			if (removedIds.isNotEmpty()) {
				LOGGER.info("Shutdown retention prune moved {} snapshot(s) to .trash/ for next-boot reclaim: {}", removedIds.size, removedIds)
			}
		} catch (e: Exception) {
			LOGGER.warn("Shutdown retention prune failed: {}", e.message)
		}
	}

	private fun trySubmitToWorker(task: () -> Unit): Boolean {
		if (worker.isShutdown) return false
		return try {
			worker.execute(task)
			true
		} catch (_: RejectedExecutionException) {
			false
		}
	}

	/**
	 * Enqueues a high-priority operation (`CREATE`, `DELETE` Phase A, `PIN`/`UNPIN`, `NOTE`), incrementing
	 * [activePriorityOps] *before* queueing so there is zero gap between `pendingPriorityOps.poll()`
	 * and execution where `submitManualPrune` could see the worker as idle.
	 *
	 * When [managedDecrement] is `true`, [work] decrements [activePriorityOps] right before firing its
	 * user callback so follow-up commands submitted from callbacks never race `Busy`.
	 */
	private fun enqueuePriorityOp(work: () -> Unit, managedDecrement: Boolean = false) {
		val executed = AtomicBoolean(false)
		activePriorityOps.incrementAndGet()
		val once: () -> Unit = {
			if (executed.compareAndSet(false, true)) {
				if (managedDecrement) {
					work()
				} else {
					try {
						work()
					} finally {
						activePriorityOps.decrementAndGet()
					}
				}
			}
		}
		pendingPriorityOps.add(once)
		if (!trySubmitToWorker { drainPendingPriorityOpsOnWorker() } && worker.isTerminated) {
			drainPendingPriorityOpsOnWorker()
		}
	}

	private fun drainPendingPriorityOpsOnWorker() {
		while (true) {
			val next = pendingPriorityOps.poll() ?: break
			next()
		}
	}

	private fun executeCreateOnWorker(req: CreateRequest) {
		val prevOp: WorkerOp
		val blocked = synchronized(stateLock) {
			prevOp = activeWorkerOp
			if (lifecycleState != LifecycleState.RUNNING) {
				createActiveOrPending.set(false)
				true
			} else {
				activeWorkerOp = WorkerOp.CREATING
				publishCatalogLocked()
				false
			}
		}
		if (blocked) {
			activePriorityOps.decrementAndGet()
			req.callback(CreateOutcome.Stopping)
			return
		}

		var createdMeta: SnapshotMeta? = null
		val outcome: CreateOutcome = try {
			val spaceEval = SpaceMonitor.evaluate(repo.levelSnapDir, config.storage, ops)
			synchronized(stateLock) {
				lastSpaceEval = spaceEval
				lastSpaceEvalMonoNanos = nanoClock()
				hasSpaceEvalTimestamp = true
				publishCatalogLocked()
			}
			maybeNotifySpaceTransition(spaceEval)

			if (spaceEval.status == SpaceStatus.CRITICAL) {
				LOGGER.error("Blocked snapshot creation due to critical disk space: {}", spaceEval.technicalReason)
				CreateOutcome.SpaceInsufficient(spaceEval)
			} else {
				val meta = performCreateCore(req)
				createdMeta = meta
				if (req.trigger == SnapshotTrigger.MANUAL) {
					scheduler.onManualSnapshotCompleted(
						config = config,
						onlinePlayers = req.onlinePlayersSupplier(),
						monoNowNanos = nanoClock(),
						capturedGeneration = req.capturedActivityGeneration,
					)
				}
				CreateOutcome.Success(meta)
			}
		} catch (_: CancellationException) {
			LOGGER.info("Aborted in-flight snapshot creation (trigger={}) due to server shutdown", req.trigger)
			CreateOutcome.Stopping
		} catch (t: Throwable) {
			LOGGER.error("Snapshot creation failed (trigger={})", req.trigger, t)
			CreateOutcome.Failed(t)
		} finally {
			createActiveOrPending.set(false)
			synchronized(stateLock) {
				if (activeWorkerOp == WorkerOp.CREATING) {
					activeWorkerOp = if (prevOp == WorkerOp.TRASHING) WorkerOp.TRASHING else WorkerOp.IDLE
				}
				publishCatalogLocked()
			}
			activePriorityOps.decrementAndGet()
		}

		// Deliver callback AFTER state & lock flags are released so immediate follow-up operations never race Busy.
		req.callback(outcome)
		if (createdMeta != null && config.retention.pruneAfterCreate) {
			submitAutoPrune()
		}
	}

	private fun performCreateCore(req: CreateRequest): SnapshotMeta {
		val createdAt = clock.instant()
		val id = repo.allocateNextId()
		val dirName = SnapshotRepository.formatEnvelopeDirName(id, createdAt, req.trigger)
		val stagingEnv = repo.createStagingEnvelopeDir(dirName)

		try {
			val timings = quiescer.saveAndSnapshot(
				sourceWorld = worldDir,
				destStagingDir = stagingEnv,
				destName = SnapshotRepository.SUBVOL_DIR_NAME,
				ops = ops,
			)
			if (timings.ioctlDurationMs > config.storage.slowIoctlWarnMs) {
				LOGGER.warn(
					"BTRFS_IOC_SNAP_CREATE_V2 took {} ms (threshold={} ms, saveMs={}). " +
						"Check if legacy Btrfs qgroups are enabled or storage I/O is saturated.",
					timings.ioctlDurationMs,
					config.storage.slowIoctlWarnMs,
					timings.saveDurationMs,
				)
			}

			val subvolInfo = ops.getSubvolInfo(stagingEnv.resolve(SnapshotRepository.SUBVOL_DIR_NAME))
			val meta = SnapshotMeta(
				id = id,
				dirName = dirName,
				createdAtEpochMs = createdAt.toEpochMilli(),
				trigger = req.trigger,
				pinned = req.pinned,
				note = req.note,
				mcVersion = mcVersion,
				levelName = levelName,
				subvolId = subvolInfo.treeId,
				subvolUuid = subvolInfo.uuid.toString(),
				parentSubvolUuid = subvolInfo.parentUuid?.toString(),
				initiatorUuid = req.initiatorUuid?.toString(),
				initiatorName = req.initiatorName,
				saveDurationMs = timings.saveDurationMs,
				ioctlDurationMs = timings.ioctlDurationMs,
			)
			repo.writeEnvelopeMeta(stagingEnv, meta)
			repo.promoteStagingEnvelope(meta)

			synchronized(stateLock) {
				entriesList.add(0, meta)
				entriesList.sortByDescending { it.id }
				latestSnapshotId = meta.id
				publishCatalogLocked(rebuildEntries = true)
			}
			LOGGER.info(
				"Committed snapshot #{} ({}, trigger={}, pinned={}, by={}, saveMs={}, ioctlMs={}, uuid={})",
				meta.id,
				meta.dirName,
				meta.trigger,
				meta.pinned,
				meta.initiatorName,
				meta.saveDurationMs,
				meta.ioctlDurationMs,
				meta.subvolUuid,
			)
			return meta
		} catch (t: Throwable) {
			try {
				val trashed = repo.moveStagingToTrash(dirName)
				if (trashed != null) {
					val shouldSchedule = synchronized(stateLock) {
						trashQueue.addLast(trashed)
						publishCatalogLocked()
						lifecycleState == LifecycleState.RUNNING
					}
					if (shouldSchedule) {
						scheduleTrashSweep()
					}
				}
			} catch (cleanupEx: Exception) {
				LOGGER.warn("Failed to move aborted staging dir '{}' to .trash/", dirName, cleanupEx)
			}
			throw t
		}
	}

	private fun executeDeletePhaseAOnWorker(id: Long, actorName: String): DeleteOutcome {
		val target: SnapshotMeta
		val remaining: List<SnapshotMeta>
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				return DeleteOutcome.Stopping
			}
			if (inFlightTrashingId == id) {
				return DeleteOutcome.NotFound
			}
			target = entriesList.firstOrNull { it.id == id } ?: return DeleteOutcome.NotFound
			if (target.pinned) return DeleteOutcome.Pinned
			if (stagedRestoreTargetId == id || pendingConfirmation?.targetId == id) {
				return DeleteOutcome.StagedForRestore
			}
			remaining = entriesList.filter { it.id != id }
			inFlightTrashingId = id
		}

		return try {
			val phaseA = repo.trashEnvelopePhaseA(target, remaining)
			synchronized(stateLock) {
				entriesList.removeIf { it.id == id }
				latestSnapshotId = phaseA.latestId
				trashQueue.addLast(phaseA.trashDir)
				inFlightTrashingId = null
				publishCatalogLocked(rebuildEntries = true)
			}
			LOGGER.info("Logically deleted snapshot #{} ({}) into .trash/ (by={})", target.id, target.dirName, actorName)
			scheduleTrashSweep()
			DeleteOutcome.Success(target)
		} catch (e: Exception) {
			LOGGER.error("Failed to logically delete snapshot #{} ({})", target.id, target.dirName, e)
			DeleteOutcome.Failed(e)
		} finally {
			synchronized(stateLock) {
				if (inFlightTrashingId == id) {
					inFlightTrashingId = null
				}
			}
		}
	}

	private fun executeSetPinnedOnWorker(id: Long, pinned: Boolean, actorName: String): PinOutcome {
		val target = synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				return PinOutcome.Stopping
			}
			if (inFlightTrashingId == id) {
				return PinOutcome.NotFound
			}
			entriesList.firstOrNull { it.id == id } ?: return PinOutcome.NotFound
		}
		if (target.pinned == pinned) return PinOutcome.AlreadyInState(target)

		return try {
			val updated = repo.updateMetaPinned(target, pinned)
			synchronized(stateLock) {
				val idx = entriesList.indexOfFirst { it.id == id }
				if (idx >= 0) entriesList[idx] = updated
				publishCatalogLocked(rebuildEntries = true)
			}
			LOGGER.info("Updated snapshot #{} pinned={} (by={})", id, pinned, actorName)
			PinOutcome.Updated(updated)
		} catch (e: Exception) {
			LOGGER.error("Failed to update pinned={} on snapshot #{}", pinned, id, e)
			PinOutcome.Failed(e)
		}
	}

	private fun executeSetNoteOnWorker(id: Long, note: String, actorName: String): NoteOutcome {
		val target = synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				return NoteOutcome.Stopping
			}
			if (inFlightTrashingId == id) {
				return NoteOutcome.NotFound
			}
			entriesList.firstOrNull { it.id == id } ?: return NoteOutcome.NotFound
		}
		if (target.note == note) return NoteOutcome.Unchanged(target)

		return try {
			val updated = repo.updateMetaNote(target, note)
			synchronized(stateLock) {
				val idx = entriesList.indexOfFirst { it.id == id }
				if (idx >= 0) entriesList[idx] = updated
				publishCatalogLocked(rebuildEntries = true)
			}
			LOGGER.info("Updated snapshot #{} note '{}' -> '{}' (by={})", id, target.note, note, actorName)
			NoteOutcome.Updated(updated, previousNote = target.note)
		} catch (e: Exception) {
			LOGGER.error("Failed to update note on snapshot #{}", id, e)
			NoteOutcome.Failed(e)
		}
	}

	private fun executePruneOnWorker(actorName: String): PruneOutcome {
		val toPrune: List<SnapshotMeta>
		synchronized(stateLock) {
			if (lifecycleState != LifecycleState.RUNNING) {
				return PruneOutcome.Stopping
			}
			val protectedIds = buildSet {
				stagedRestoreTargetId?.let { add(it) }
				pendingConfirmation?.targetId?.let { add(it) }
			}
			toPrune = RetentionPolicy.selectToPrune(entriesList, config.retention, protectedIds)
			if (toPrune.isEmpty()) {
				return PruneOutcome.Success(emptyList())
			}
			activeWorkerOp = WorkerOp.PRUNING
			publishCatalogLocked()
		}

		val removedIds = ArrayList<Long>()
		return try {
			for (entry in toPrune) {
				// Re-verify lifecycle & restore target protection before trashing EVERY item, and claim
				// inFlightTrashingId under stateLock so ServerThread cannot concurrently stage a restore to it!
				val remaining = synchronized(stateLock) {
					if (lifecycleState != LifecycleState.RUNNING) {
						return PruneOutcome.Success(removedIds)
					}
					if (entry.id == stagedRestoreTargetId || entry.id == pendingConfirmation?.targetId) {
						null
					} else {
						val current = entriesList.firstOrNull { it.id == entry.id }
						if (current == null || current.pinned) {
							null
						} else {
							inFlightTrashingId = entry.id
							entriesList.filter { it.id != entry.id }
						}
					}
				} ?: continue

				try {
					val phaseA = repo.trashEnvelopePhaseA(entry, remaining)
					synchronized(stateLock) {
						entriesList.removeIf { it.id == entry.id }
						latestSnapshotId = phaseA.latestId
						trashQueue.addLast(phaseA.trashDir)
						inFlightTrashingId = null
						publishCatalogLocked(rebuildEntries = true)
					}
					removedIds.add(entry.id)
				} finally {
					synchronized(stateLock) {
						if (inFlightTrashingId == entry.id) {
							inFlightTrashingId = null
						}
					}
				}
			}
			if (removedIds.isNotEmpty()) {
				LOGGER.info("Retention prune moved {} snapshot(s) to .trash/ (by={}): {}", removedIds.size, actorName, removedIds)
				scheduleTrashSweep()
			}
			PruneOutcome.Success(removedIds)
		} catch (e: Exception) {
			LOGGER.error("Snapshot retention prune failed", e)
			PruneOutcome.Failed(e)
		} finally {
			synchronized(stateLock) {
				inFlightTrashingId = null
				if (activeWorkerOp == WorkerOp.PRUNING) {
					activeWorkerOp = WorkerOp.IDLE
				}
				publishCatalogLocked()
			}
		}
	}

	private fun scheduleTrashSweep() {
		if (!trashRunnerScheduled.compareAndSet(false, true)) return
		val submitted = trySubmitToWorker {
			try {
				drainTrashQueueOnWorker()
			} finally {
				trashRunnerScheduled.set(false)
				val more = synchronized(stateLock) {
					trashQueue.isNotEmpty() && lifecycleState == LifecycleState.RUNNING
				}
				if (more) {
					scheduleTrashSweep()
				}
			}
		}
		if (!submitted) {
			trashRunnerScheduled.set(false)
		}
	}

	private fun drainTrashQueueOnWorker() {
		while (true) {
			drainPendingPriorityOpsOnWorker()

			val nextTrash: Path = synchronized(stateLock) {
				if (lifecycleState != LifecycleState.RUNNING || trashQueue.isEmpty()) {
					if (activeWorkerOp == WorkerOp.TRASHING) {
						activeWorkerOp = WorkerOp.IDLE
						publishCatalogLocked()
					}
					return
				}
				if (activeWorkerOp == WorkerOp.IDLE) {
					activeWorkerOp = WorkerOp.TRASHING
					publishCatalogLocked()
				}
				trashQueue.first()
			}

			try {
				repo.reclaimTrashEnvelopePhaseB(
					trashEnvelopeDir = nextTrash,
					batchSize = config.worker.unlinkBatchSize,
					shouldYield = {
						synchronized(stateLock) { lifecycleState != LifecycleState.RUNNING } ||
							pendingPriorityOps.isNotEmpty()
					},
					onYield = {
						val abortTrash = synchronized(stateLock) { lifecycleState != LifecycleState.RUNNING }
						if (abortTrash) {
							throw InterruptedException("Pausing .trash/ cleanup for restore/shutdown")
						}
						LOGGER.debug("Yielding .trash/ batch unlink to run waiting priority operation(s)")
						drainPendingPriorityOpsOnWorker()
					},
				)
				synchronized(stateLock) {
					if (trashQueue.firstOrNull() == nextTrash) {
						trashQueue.removeFirst()
					} else {
						trashQueue.remove(nextTrash)
					}
					publishCatalogLocked()
				}
				LOGGER.debug("Physically reclaimed trashed snapshot envelope '{}'", nextTrash.fileName)
			} catch (_: InterruptedException) {
				val stopping = synchronized(stateLock) { lifecycleState == LifecycleState.STOPPING }
				if (stopping) {
					Thread.currentThread().interrupt()
				}
				synchronized(stateLock) {
					if (activeWorkerOp == WorkerOp.TRASHING) {
						activeWorkerOp = WorkerOp.IDLE
						publishCatalogLocked()
					}
				}
				LOGGER.info("Paused .trash/ reclamation of '{}'; will resume when running or on next boot", nextTrash.fileName)
				return
			} catch (e: Exception) {
				LOGGER.error("Failed to physically reclaim .trash/ envelope '{}'; leaving for next startup sweep", nextTrash.fileName, e)
				synchronized(stateLock) {
					trashQueue.remove(nextTrash)
					publishCatalogLocked()
				}
			}
		}
	}

	private fun maybeNotifySpaceTransition(eval: SpaceEvaluation) {
		val shouldNotify = synchronized(stateLock) {
			val prev = lastNotifiedSpaceStatus
			lastNotifiedSpaceStatus = eval.status
			if (eval.status != SpaceStatus.CRITICAL) {
				criticalSpaceNotifiedUuids.clear()
			}
			eval.status != SpaceStatus.HEALTHY && eval.status != prev
		}
		if (shouldNotify) {
			onSpaceStatusAlert?.invoke(eval)
		}
	}

	private fun effectiveWorkerStateLocked(): WorkerState = when (lifecycleState) {
		LifecycleState.STOPPING -> WorkerState.STOPPING
		LifecycleState.DRAINING_RESTORE -> WorkerState.DRAINING_RESTORE
		LifecycleState.RUNNING -> when (activeWorkerOp) {
			WorkerOp.IDLE -> WorkerState.IDLE
			WorkerOp.CREATING -> WorkerState.CREATING
			WorkerOp.PRUNING -> WorkerState.PRUNING
			WorkerOp.TRASHING -> WorkerState.TRASHING
		}
	}

	private fun publishCatalogLocked(rebuildEntries: Boolean = false) {
		val prev = catalogView
		if (!rebuildEntries) {
			catalogView = prev.copy(
				latestSnapshotId = latestSnapshotId,
				workerState = effectiveWorkerStateLocked(),
				pendingTrashCount = trashQueue.size,
				lastSpaceEval = lastSpaceEval,
				activeAlert = activeAlert,
			)
			return
		}

		val snapshot = ArrayList(entriesList)
		val byId = LinkedHashMap<Long, SnapshotMeta>(snapshot.size)
		val autoList = ArrayList<SnapshotMeta>()
		val scheduledList = ArrayList<SnapshotMeta>()
		val startupList = ArrayList<SnapshotMeta>()
		val shutdownList = ArrayList<SnapshotMeta>()
		val manualList = ArrayList<SnapshotMeta>()
		val preRestoreList = ArrayList<SnapshotMeta>()
		val pinnedList = ArrayList<SnapshotMeta>()
		val notedList = ArrayList<SnapshotMeta>()
		val byCreatorMutable = LinkedHashMap<String, ArrayList<SnapshotMeta>>()
		val creatorDisplayMutable = LinkedHashMap<String, String>()
		for (item in snapshot) {
			byId[item.id] = item
			when (item.trigger) {
				SnapshotTrigger.SCHEDULED -> {
					autoList.add(item)
					scheduledList.add(item)
				}
				SnapshotTrigger.STARTUP -> {
					autoList.add(item)
					startupList.add(item)
				}
				SnapshotTrigger.SHUTDOWN -> {
					autoList.add(item)
					shutdownList.add(item)
				}
				SnapshotTrigger.MANUAL -> manualList.add(item)
				SnapshotTrigger.PRE_RESTORE -> preRestoreList.add(item)
			}
			if (item.pinned) pinnedList.add(item)
			if (item.note.isNotEmpty()) notedList.add(item)
			if (item.trigger.hasUserCreator) {
				val cleanCreator = SnapshotMeta.sanitizeInlineText(item.initiatorName, collapseSpaces = true)
				if (cleanCreator.isNotEmpty() && cleanCreator.length <= SnapshotMeta.MAX_CREATOR_QUERY_LENGTH) {
					val creatorKey = cleanCreator.lowercase(Locale.ROOT)
					byCreatorMutable.getOrPut(creatorKey) { ArrayList() }.add(item)
					creatorDisplayMutable.putIfAbsent(creatorKey, cleanCreator)
				}
			}
		}
		val entriesByCreator = LinkedHashMap<String, List<SnapshotMeta>>(byCreatorMutable.size)
		for ((key, list) in byCreatorMutable) {
			entriesByCreator[key] = Collections.unmodifiableList(list)
		}
		catalogView = SnapshotCatalogView(
			entries = Collections.unmodifiableList(snapshot),
			entriesById = Collections.unmodifiableMap(byId),
			autoEntries = Collections.unmodifiableList(autoList),
			scheduledEntries = Collections.unmodifiableList(scheduledList),
			startupEntries = Collections.unmodifiableList(startupList),
			shutdownEntries = Collections.unmodifiableList(shutdownList),
			manualEntries = Collections.unmodifiableList(manualList),
			preRestoreEntries = Collections.unmodifiableList(preRestoreList),
			pinnedEntries = Collections.unmodifiableList(pinnedList),
			notedEntries = Collections.unmodifiableList(notedList),
			entriesByCreatorKey = Collections.unmodifiableMap(entriesByCreator),
			creatorDisplayByKey = Collections.unmodifiableMap(creatorDisplayMutable),
			creatorSuggestions = Collections.unmodifiableList(ArrayList(creatorDisplayMutable.values)),
			latestSnapshotId = latestSnapshotId,
			workerState = effectiveWorkerStateLocked(),
			pendingTrashCount = trashQueue.size,
			lastSpaceEval = lastSpaceEval,
			activeAlert = activeAlert,
		)
	}

	companion object {
		private val LOGGER = LoggerFactory.getLogger("mcbtrfs")
		internal val SPACE_EVAL_CACHE_TTL_NANOS: Long = TimeUnit.SECONDS.toNanos(5L)
	}
}
