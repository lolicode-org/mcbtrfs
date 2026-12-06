package org.lolicode.mcbtrfs.restore

import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.storage.RestoreFailureAlert
import org.lolicode.mcbtrfs.storage.RestoreJournal
import org.lolicode.mcbtrfs.storage.RestorePhase
import org.lolicode.mcbtrfs.storage.SessionAlertKind
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID

class RestoreFatalException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

sealed interface EarlyBootRestoreResult {
	data object NonePending : EarlyBootRestoreResult
	data class Restored(
		val targetId: Long,
		val preRestoreId: Long?,
		val archiveAlert: RestoreFailureAlert? = null,
	) : EarlyBootRestoreResult
	data class FailedOpen(val alert: RestoreFailureAlert) : EarlyBootRestoreResult
}

/**
 * Early-boot restore execution engine run inside `PreLaunchEntrypoint` before `session.lock`
 * or any mod touches `world/`.
 *
 * - Uses UUID-verified `renameat2(..., RENAME_EXCHANGE)` so power loss at any instruction is idempotent.
 * - Pre-swap failures abort cleanly **fail-open** without ever deleting an unrecognized staging directory,
 *   returning an in-memory [RestoreFailureAlert] so operators and the restore initiator are notified once
 *   on login while the original world boots intact.
 * - Once `renameExchange` succeeds (point of no return), `failOpen` is **never** invoked: post-swap
 *   `fsync` / journal-advance errors log warnings and proceed directly to archival, and any archival
 *   failure preserves the displaced world safely while still letting the restored world boot.
 * - Unrecognizable external tampering during `READY_TO_SWAP` fails closed to protect world data.
 */
object RestoreEngine {
	private val LOGGER = LoggerFactory.getLogger("mcbtrfs")

	fun executeIfPending(
		worldDir: Path,
		levelName: String,
		mcVersion: String,
		config: ModConfig,
		repo: SnapshotRepository,
		ops: BtrfsOps,
		spaceCheck: () -> String?,
	): EarlyBootRestoreResult {
		val journal = try {
			repo.readRestoreJournal()
		} catch (e: Exception) {
			LOGGER.error("Corrupt restore-journal.json detected; removing journal and booting untouched world", e)
			safeDeleteRestoreJournal(repo)
			return EarlyBootRestoreResult.FailedOpen(
				RestoreFailureAlert(
					targetId = -1L,
					initiatorUuid = null,
					initiatorName = "Unknown",
					occurredAtEpochMs = System.currentTimeMillis(),
					technicalReason = "Corrupt restore-journal.json: ${e.message}",
				)
			)
		} ?: return EarlyBootRestoreResult.NonePending

		val worldParent = worldDir.parent
			?: throw RestoreFatalException("World directory '$worldDir' has no parent directory.")

		try {
			SnapshotRepository.validateEnvelopeName(journal.stagingSubvolName)
		} catch (e: Exception) {
			return failOpen(
				worldParent = worldParent,
				stagingPath = worldParent,
				repo = repo,
				journal = journal,
				batchSize = config.worker.unlinkBatchSize,
				reason = "Invalid staging subvolume name in restore journal: ${e.message}",
				cleanStaging = false,
				cause = e,
			)
		}

		val stagingPath = worldParent.resolve(journal.stagingSubvolName)
		val batchSize = config.worker.unlinkBatchSize

		LOGGER.info(
			"Processing staged early-boot restore to snapshot #{} ({}) in phase {}",
			journal.targetId,
			journal.targetDirName,
			journal.phase,
		)

		return when (journal.phase) {
			RestorePhase.STAGED, RestorePhase.PREPARING ->
				handlePrePivotAndSwap(worldDir, worldParent, stagingPath, levelName, mcVersion, config, repo, ops, journal, spaceCheck, batchSize)

			RestorePhase.READY_TO_SWAP ->
				handleReadyToSwapRecovery(worldDir, worldParent, stagingPath, levelName, mcVersion, config, repo, ops, journal, batchSize)

			RestorePhase.SWAPPED_PENDING_ARCHIVE ->
				completePostSwapArchival(worldParent, stagingPath, levelName, mcVersion, config, repo, ops, journal, batchSize)
		}
	}

	private fun handlePrePivotAndSwap(
		worldDir: Path,
		worldParent: Path,
		stagingPath: Path,
		levelName: String,
		mcVersion: String,
		config: ModConfig,
		repo: SnapshotRepository,
		ops: BtrfsOps,
		initialJournal: RestoreJournal,
		spaceCheck: () -> String?,
		batchSize: Int,
	): EarlyBootRestoreResult {
		var createdStagingClone = false
		val readyJournal: RestoreJournal = try {
			// Validate target envelope and UUID
			SnapshotRepository.validateEnvelopeName(initialJournal.targetDirName)
			val targetSubvol = repo.entriesDir.resolve(initialJournal.targetDirName).resolve(SnapshotRepository.SUBVOL_DIR_NAME)
			if (!Files.isDirectory(targetSubvol, LinkOption.NOFOLLOW_LINKS)) {
				return failOpen(
					worldParent,
					stagingPath,
					repo,
					initialJournal,
					batchSize,
					"Target snapshot subvolume not found: $targetSubvol",
					cleanStaging = false,
				)
			}
			val actualTargetInfo = ops.getSubvolInfo(targetSubvol)
			if (actualTargetInfo.uuid.toString() != initialJournal.targetSubvolUuid) {
				return failOpen(
					worldParent,
					stagingPath,
					repo,
					initialJournal,
					batchSize,
					"Target snapshot UUID mismatch (expected=${initialJournal.targetSubvolUuid}, actual=${actualTargetInfo.uuid})",
					cleanStaging = false,
				)
			}

			// Verify sufficient disk/metadata space before creating RW staging clone
			val spaceError = spaceCheck()
			if (spaceError != null) {
				return failOpen(worldParent, stagingPath, repo, initialJournal, batchSize, spaceError, cleanStaging = false)
			}

			// Record live original world UUID
			val originalWorldUuid = ops.getSubvolInfo(worldDir).uuid.toString()
			val preparingJournal = initialJournal.copy(
				phase = RestorePhase.PREPARING,
				originalWorldUuid = originalWorldUuid,
			)
			repo.writeRestoreJournal(preparingJournal)

			// If stagingPath already exists, ONLY remove it if verified as an actual Btrfs subvolume root
			// (inode == 256) that is an unswapped clone of targetSubvol — NEVER wipe a plain dir or unarchived world!
			if (Files.exists(stagingPath, LinkOption.NOFOLLOW_LINKS)) {
				val existingSubvol = if (Files.isDirectory(stagingPath, LinkOption.NOFOLLOW_LINKS)) {
					try {
						if (ops.getInodeNumber(stagingPath) == BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID) {
							ops.getSubvolInfo(stagingPath)
						} else {
							null
						}
					} catch (_: Exception) {
						null
					}
				} else {
					null
				}
				val isSafeRetryClone = existingSubvol != null &&
					existingSubvol.parentUuid?.toString() == initialJournal.targetSubvolUuid &&
					existingSubvol.uuid.toString() != originalWorldUuid
				if (!isSafeRetryClone) {
					return failOpen(
						worldParent,
						stagingPath,
						repo,
						preparingJournal,
						batchSize,
						"Pre-existing staging path '$stagingPath' does not match an unswapped clone of target snapshot #${initialJournal.targetId}; refusing to delete it.",
						cleanStaging = false,
					)
				}
				repo.deleteSubvolumeOrFallback(worldParent, initialJournal.stagingSubvolName, batchSize, { false }, {})
			}

			// Create writable clone of target snapshot in world's parent dir (keeping original RO snapshot untouched)
			ops.createSnapshot(targetSubvol, worldParent, initialJournal.stagingSubvolName, readOnly = false)
			createdStagingClone = true
			ops.fsyncDirectory(worldParent)
			val newWorldUuid = ops.getSubvolInfo(stagingPath).uuid.toString()

			val ready = preparingJournal.copy(
				phase = RestorePhase.READY_TO_SWAP,
				newWorldUuid = newWorldUuid,
			)
			repo.writeRestoreJournal(ready)
			ready
		} catch (e: Exception) {
			return failOpen(
				worldParent,
				stagingPath,
				repo,
				initialJournal,
				batchSize,
				"Restore preparation error: ${e.message ?: e.javaClass.simpleName}",
				cleanStaging = createdStagingClone,
				cause = e,
			)
		}

		// Strictly outside the preparation try/catch: once RENAME_EXCHANGE commits inside
		// executeAtomicSwapAndArchive, no post-swap failure may ever fall back into failOpen().
		return executeAtomicSwapAndArchive(
			worldDir,
			worldParent,
			stagingPath,
			levelName,
			mcVersion,
			config,
			repo,
			ops,
			readyJournal,
			batchSize,
		)
	}

	private fun handleReadyToSwapRecovery(
		worldDir: Path,
		worldParent: Path,
		stagingPath: Path,
		levelName: String,
		mcVersion: String,
		config: ModConfig,
		repo: SnapshotRepository,
		ops: BtrfsOps,
		journal: RestoreJournal,
		batchSize: Int,
	): EarlyBootRestoreResult {
		val liveWorldUuid = try {
			ops.getSubvolInfo(worldDir).uuid.toString()
		} catch (e: Exception) {
			throw RestoreFatalException("Failed to inspect world/ subvolume UUID during READY_TO_SWAP recovery.", e)
		}

		return when (liveWorldUuid) {
			journal.originalWorldUuid -> {
				LOGGER.warn("Recovering interrupted READY_TO_SWAP restore: world/ still matches originalWorldUuid; verifying staging clone")
				if (!Files.isDirectory(stagingPath, LinkOption.NOFOLLOW_LINKS)) {
					return failOpen(
						worldParent,
						stagingPath,
						repo,
						journal,
						batchSize,
						"Interrupted READY_TO_SWAP recovery aborted: staging clone '$stagingPath' no longer exists",
						cleanStaging = false,
					)
				}
				val stagingUuid = try {
					ops.getSubvolInfo(stagingPath).uuid.toString()
				} catch (e: Exception) {
					return failOpen(
						worldParent,
						stagingPath,
						repo,
						journal,
						batchSize,
						"Interrupted READY_TO_SWAP recovery aborted: invalid staging clone (${e.message})",
						cleanStaging = false,
						cause = e,
					)
				}
				if (stagingUuid != journal.newWorldUuid) {
					return failOpen(
						worldParent,
						stagingPath,
						repo,
						journal,
						batchSize,
						"Interrupted READY_TO_SWAP recovery aborted: staging UUID mismatch (expected=${journal.newWorldUuid}, actual=$stagingUuid)",
						cleanStaging = false,
					)
				}
				executeAtomicSwapAndArchive(worldDir, worldParent, stagingPath, levelName, mcVersion, config, repo, ops, journal, batchSize)
			}

			journal.newWorldUuid -> {
				LOGGER.warn("Recovering interrupted READY_TO_SWAP restore: RENAME_EXCHANGE already committed; finishing post-swap archival")
				val swappedJournal = journal.copy(phase = RestorePhase.SWAPPED_PENDING_ARCHIVE)
				try {
					repo.writeRestoreJournal(swappedJournal)
				} catch (e: Exception) {
					LOGGER.warn(
						"Could not advance restore journal to SWAPPED_PENDING_ARCHIVE during recovery ({}); continuing post-swap archival directly",
						e.message,
					)
				}
				completePostSwapArchival(worldParent, stagingPath, levelName, mcVersion, config, repo, ops, swappedJournal, batchSize)
			}

			else -> {
				throw RestoreFatalException(
					"FATAL: Restore recovery cannot reconcile world/ UUID '$liveWorldUuid' against restore journal " +
						"(originalWorldUuid=${journal.originalWorldUuid}, newWorldUuid=${journal.newWorldUuid}). " +
						"Manual intervention is required before booting the server; inspect '$worldDir' and '${repo.restoreJournalFile}'.",
				)
			}
		}
	}

	private fun executeAtomicSwapAndArchive(
		worldDir: Path,
		worldParent: Path,
		stagingPath: Path,
		levelName: String,
		mcVersion: String,
		config: ModConfig,
		repo: SnapshotRepository,
		ops: BtrfsOps,
		readyJournal: RestoreJournal,
		batchSize: Int,
	): EarlyBootRestoreResult {
		// ONLY renameExchange itself is eligible for failOpen: if it throws, world/ was NOT swapped.
		try {
			ops.renameExchange(worldDir, stagingPath)
		} catch (e: Exception) {
			return failOpen(
				worldParent,
				stagingPath,
				repo,
				readyJournal,
				batchSize,
				"Atomic RENAME_EXCHANGE failed before swap: ${e.message}",
				cleanStaging = true,
				cause = e,
			)
		}

		// POINT OF NO RETURN: worldDir is now the restored world, and stagingPath is the original displaced world.
		// Never call failOpen() past this point! If power drops before journal update, READY_TO_SWAP +
		// worldUuid == newWorldUuid already recovers into post-swap archival on the next boot.
		try {
			ops.fsyncDirectory(worldParent)
		} catch (e: Exception) {
			LOGGER.warn("Post-swap fsyncDirectory({}) failed ({}); swap already committed, continuing archival", worldParent, e.message)
		}

		val swappedJournal = readyJournal.copy(phase = RestorePhase.SWAPPED_PENDING_ARCHIVE)
		try {
			repo.writeRestoreJournal(swappedJournal)
		} catch (e: Exception) {
			LOGGER.warn(
				"Failed to persist SWAPPED_PENDING_ARCHIVE journal after swap ({}); READY_TO_SWAP remains valid for crash recovery, continuing archival",
				e.message,
			)
		}

		return completePostSwapArchival(worldParent, stagingPath, levelName, mcVersion, config, repo, ops, swappedJournal, batchSize)
	}

	private fun completePostSwapArchival(
		worldParent: Path,
		displacedWorldPath: Path,
		levelName: String,
		mcVersion: String,
		config: ModConfig,
		repo: SnapshotRepository,
		ops: BtrfsOps,
		journal: RestoreJournal,
		batchSize: Int,
	): EarlyBootRestoreResult {
		var archivedPreRestoreId: Long? = null

		if (config.restore.keepPreRestoreSnapshots && Files.isDirectory(displacedWorldPath, LinkOption.NOFOLLOW_LINKS)) {
			val finalEnvelope = repo.entriesDir.resolve(journal.preRestoreDirName)
			if (Files.isDirectory(finalEnvelope, LinkOption.NOFOLLOW_LINKS)) {
				archivedPreRestoreId = journal.preRestoreId
			} else {
				try {
					// Take an O(1) RO snapshot across possible subvolume boundaries to avoid -EXDEV on rename.
					val stagingEnv = repo.stagingDir.resolve(journal.preRestoreDirName)
					if (Files.exists(stagingEnv, LinkOption.NOFOLLOW_LINKS)) {
						repo.moveStagingToTrash(journal.preRestoreDirName)
					}
					repo.createStagingEnvelopeDir(journal.preRestoreDirName)
					ops.createSnapshot(displacedWorldPath, stagingEnv, SnapshotRepository.SUBVOL_DIR_NAME, readOnly = true)
					val subvolInfo = ops.getSubvolInfo(stagingEnv.resolve(SnapshotRepository.SUBVOL_DIR_NAME))
					val meta = SnapshotMeta(
						id = journal.preRestoreId,
						dirName = journal.preRestoreDirName,
						createdAtEpochMs = Instant.now().toEpochMilli(),
						trigger = SnapshotTrigger.PRE_RESTORE,
						pinned = false,
						note = "",
						restoreTargetId = journal.targetId,
						mcVersion = mcVersion,
						levelName = levelName,
						subvolId = subvolInfo.treeId,
						subvolUuid = subvolInfo.uuid.toString(),
						parentSubvolUuid = subvolInfo.parentUuid?.toString(),
						initiatorUuid = journal.initiatorUuid,
						initiatorName = journal.initiatorName,
						saveDurationMs = 0L,
						ioctlDurationMs = 0L,
					)
					repo.writeEnvelopeMeta(stagingEnv, meta)
					repo.promoteStagingEnvelope(meta, updateLatest = false)
					archivedPreRestoreId = journal.preRestoreId
					LOGGER.info("Archived displaced pre-restore world as snapshot #{} ({})", meta.id, meta.dirName)
				} catch (e: Exception) {
					// Preserve displaced world under a unique timestamped recovery path.
					// Even if rename fails, stagingSubvolName is unique per restore (and PREPARING refuses
					// to delete unrecognized directories), so future restores will never wipe it.
					val preservedPath = preserveUnarchivedWorld(worldParent, displacedWorldPath)
					LOGGER.error(
						"Restore swap succeeded, but archiving displaced world into pre-restore snapshot #{} failed. " +
							"Displaced world preserved safely at '{}' for manual recovery.",
						journal.preRestoreId,
						preservedPath,
						e,
					)
					pointLatestToRestoredTarget(repo, journal)
					safeDeleteRestoreJournal(repo)
					val alert = RestoreFailureAlert(
						targetId = journal.targetId,
						initiatorUuid = parseUuidOrNull(journal.initiatorUuid),
						initiatorName = journal.initiatorName,
						occurredAtEpochMs = System.currentTimeMillis(),
						technicalReason = "Pre-restore archival failed (${e.message}); displaced world preserved at $preservedPath",
						kind = SessionAlertKind.PRE_RESTORE_ARCHIVE_FAILED,
						recoveryPath = preservedPath.toString(),
					)
					return EarlyBootRestoreResult.Restored(journal.targetId, null, archiveAlert = alert)
				}
			}
		}

		// Point `latest` to the restored target snapshot (not the displaced PRE_RESTORE backup)
		pointLatestToRestoredTarget(repo, journal)

		// Delete displaced old world subvolume now that archival succeeded (or keepPreRestoreSnapshots=false)
		if (Files.exists(displacedWorldPath, LinkOption.NOFOLLOW_LINKS)) {
			try {
				repo.deleteSubvolumeOrFallback(worldParent, journal.stagingSubvolName, batchSize, { false }, {})
			} catch (e: Exception) {
				LOGGER.warn("Restore succeeded, but cleanup of displaced staging subvolume '{}' failed: {}", displacedWorldPath, e.message)
			}
		}

		safeDeleteRestoreJournal(repo)
		LOGGER.info("Successfully restored world '{}' to snapshot #{} ({})", levelName, journal.targetId, journal.targetDirName)
		return EarlyBootRestoreResult.Restored(journal.targetId, archivedPreRestoreId)
	}

	private fun pointLatestToRestoredTarget(repo: SnapshotRepository, journal: RestoreJournal) {
		try {
			val targetSubvol = repo.entriesDir.resolve(journal.targetDirName).resolve(SnapshotRepository.SUBVOL_DIR_NAME)
			if (Files.isDirectory(targetSubvol, LinkOption.NOFOLLOW_LINKS)) {
				repo.updateLatestSymlinkTo(journal.targetDirName)
			}
		} catch (e: Exception) {
			LOGGER.warn("Failed to repoint latest symlink to restored snapshot #{}: {}", journal.targetId, e.message)
		}
	}

	private fun safeDeleteRestoreJournal(repo: SnapshotRepository) {
		try {
			repo.deleteRestoreJournal()
		} catch (e: Exception) {
			LOGGER.error("Failed to remove restore journal '{}': {}", repo.restoreJournalFile, e.message, e)
		}
	}

	private fun failOpen(
		worldParent: Path,
		stagingPath: Path,
		repo: SnapshotRepository,
		journal: RestoreJournal,
		batchSize: Int,
		reason: String,
		cleanStaging: Boolean,
		cause: Throwable? = null,
	): EarlyBootRestoreResult.FailedOpen {
		LOGGER.error("========================================================================")
		LOGGER.error("EARLY-BOOT RESTORE ABORTED (FAIL-OPEN) — PREVIOUS WORLD KEPT UNTOUCHED")
		LOGGER.error("  Target snapshot: #{} ({})", journal.targetId, journal.targetDirName)
		LOGGER.error("  Initiator: {} ({})", journal.initiatorName, journal.initiatorUuid ?: "console")
		LOGGER.error("  Reason: {}", reason, cause)
		LOGGER.error("========================================================================")

		if (cleanStaging && Files.exists(stagingPath, LinkOption.NOFOLLOW_LINKS)) {
			try {
				repo.deleteSubvolumeOrFallback(worldParent, journal.stagingSubvolName, batchSize, { false }, {})
			} catch (e: Exception) {
				LOGGER.warn("Failed to clean up staging clone '{}' during fail-open abort: {}", stagingPath, e.message)
			}
		}
		safeDeleteRestoreJournal(repo)

		val parsedInitiatorUuid = parseUuidOrNull(journal.initiatorUuid)
		return EarlyBootRestoreResult.FailedOpen(
			RestoreFailureAlert(
				targetId = journal.targetId,
				initiatorUuid = parsedInitiatorUuid,
				initiatorName = journal.initiatorName,
				occurredAtEpochMs = System.currentTimeMillis(),
				technicalReason = reason,
				kind = SessionAlertKind.RESTORE_ABORTED_FAIL_OPEN,
			)
		)
	}

	private fun preserveUnarchivedWorld(worldParent: Path, displacedWorldPath: Path): Path {
		if (!Files.exists(displacedWorldPath, LinkOption.NOFOLLOW_LINKS)) return displacedWorldPath
		val baseName = ".world.unarchived_${System.currentTimeMillis()}"
		var candidate = worldParent.resolve(baseName)
		var suffix = 1
		while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
			candidate = worldParent.resolve("${baseName}_$suffix")
			suffix++
		}
		return try {
			Files.move(displacedWorldPath, candidate, StandardCopyOption.ATOMIC_MOVE)
			candidate
		} catch (moveEx: Exception) {
			LOGGER.warn("Failed to rename '{}' to '{}': {}", displacedWorldPath, candidate, moveEx.message)
			displacedWorldPath
		}
	}

	private fun parseUuidOrNull(raw: String?): UUID? = raw?.let {
		try {
			UUID.fromString(it)
		} catch (_: IllegalArgumentException) {
			null
		}
	}
}
