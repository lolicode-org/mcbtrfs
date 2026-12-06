package org.lolicode.mcbtrfs.storage

import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.ErrnoException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class StartupSweepResult(
	val committedEntries: List<SnapshotMeta>,
	val pendingTrashDirs: List<Path>,
	val nextId: Long,
	val latestId: Long? = null,
)

data class PhaseATrashResult(
	val trashDir: Path,
	val latestId: Long?,
)

/**
 * Manages the on-disk snapshot envelope directory hierarchy under `<snapshot_dir>/<level-name>/`:
 * - `entries/<dirName>/{subvol, meta.json}`
 * - `.staging/<dirName>/`
 * - `.trash/<dirName>/`
 * - `state/{id-counter.json, restore-journal.json}`
 * - `latest -> entries/<newest>/subvol` (atomic relative symlink)
 */
class SnapshotRepository(
	val levelSnapDir: Path,
	private val ops: BtrfsOps,
) {
	val entriesDir: Path = levelSnapDir.resolve("entries")
	val stagingDir: Path = levelSnapDir.resolve(".staging")
	val trashDir: Path = levelSnapDir.resolve(".trash")
	val stateDir: Path = levelSnapDir.resolve("state")
	val latestLink: Path = levelSnapDir.resolve("latest")
	val idCounterFile: Path = stateDir.resolve("id-counter.json")
	val restoreJournalFile: Path = stateDir.resolve("restore-journal.json")

	private val idLock = Any()
	private var nextIdValue: Long = 1L

	fun ensureLayout() {
		Files.createDirectories(entriesDir)
		Files.createDirectories(stagingDir)
		Files.createDirectories(trashDir)
		Files.createDirectories(stateDir)
	}

	/**
	 * Performs startup housekeeping:
	 * 1. Moves any incomplete `.staging/` directories to `.trash/` for reclamation.
	 * 2. Deletes orphan `.tmp` files in `entries`, `state`, and `.latest.tmp`.
	 * 3. Loads committed snapshots from `entries/` sorted newest-first by numeric ID.
	 * 4. Reconciles monotonic ID counter (`max(counter, onDiskMax) + 1`) and `latest` symlink.
	 */
	fun sweepOnStartup(): StartupSweepResult {
		ensureLayout()

		// Clean stray .latest.tmp
		Files.deleteIfExists(levelSnapDir.resolve(LATEST_TMP_NAME))

		// Clean orphan *.tmp in state/
		cleanTmpFilesInDir(stateDir)

		// Move any interrupted .staging/* into .trash/*
		var maxDiscoveredId = readIdCounterSafe()
		if (Files.isDirectory(stagingDir, LinkOption.NOFOLLOW_LINKS)) {
			Files.list(stagingDir).use { stream ->
				for (item in stream) {
					val name = item.fileName.toString()
					extractPrefixId(name)?.let { if (it > maxDiscoveredId) maxDiscoveredId = it }
					if (name.endsWith(".tmp") && Files.isRegularFile(item, LinkOption.NOFOLLOW_LINKS)) {
						Files.deleteIfExists(item)
						continue
					}
					val targetTrash = uniqueTrashTarget(name)
					try {
						Files.move(item, targetTrash, StandardCopyOption.ATOMIC_MOVE)
						LOGGER.warn("Moved interrupted staging entry '{}' to .trash for cleanup", name)
					} catch (e: IOException) {
						LOGGER.error("Failed to move interrupted staging entry '{}' to .trash", name, e)
					}
				}
			}
			safeFsyncDir(stagingDir)
			safeFsyncDir(trashDir)
		}

		// Scan committed entries
		val loaded = ArrayList<SnapshotMeta>()
		if (Files.isDirectory(entriesDir, LinkOption.NOFOLLOW_LINKS)) {
			Files.list(entriesDir).use { stream ->
				for (entryDir in stream) {
					val name = entryDir.fileName.toString()
					if (name.endsWith(".tmp") && Files.isRegularFile(entryDir, LinkOption.NOFOLLOW_LINKS)) {
						Files.deleteIfExists(entryDir)
						continue
					}
					if (!Files.isDirectory(entryDir, LinkOption.NOFOLLOW_LINKS)) continue
					extractPrefixId(name)?.let { if (it > maxDiscoveredId) maxDiscoveredId = it }
					cleanTmpFilesInDir(entryDir)

					val meta = readEnvelopeMeta(entryDir)
					if (meta != null) {
						if (meta.id > maxDiscoveredId) maxDiscoveredId = meta.id
						loaded.add(meta)
					}
				}
			}
		}

		// Scan .trash/* for max ID and queue reclamation
		val pendingTrash = ArrayList<Path>()
		if (Files.isDirectory(trashDir, LinkOption.NOFOLLOW_LINKS)) {
			Files.list(trashDir).use { stream ->
				for (trashItem in stream) {
					val name = trashItem.fileName.toString()
					extractPrefixId(name)?.let { if (it > maxDiscoveredId) maxDiscoveredId = it }
					pendingTrash.add(trashItem)
				}
			}
		}

		loaded.sortByDescending { it.id }

		synchronized(idLock) {
			nextIdValue = maxDiscoveredId + 1L
			persistIdCounterLocked(maxDiscoveredId)
		}

		val latestId = reconcileLatestSymlink(loaded)

		return StartupSweepResult(
			committedEntries = loaded,
			pendingTrashDirs = pendingTrash,
			nextId = synchronized(idLock) { nextIdValue },
			latestId = latestId,
		)
	}

	fun allocateNextId(): Long = synchronized(idLock) {
		val assigned = nextIdValue
		nextIdValue = assigned + 1L
		persistIdCounterLocked(assigned)
		assigned
	}

	fun createStagingEnvelopeDir(dirName: String): Path {
		validateEnvelopeName(dirName)
		val dir = stagingDir.resolve(dirName)
		Files.createDirectory(dir)
		safeFsyncDir(stagingDir)
		return dir
	}

	fun writeEnvelopeMeta(envelopeDir: Path, meta: SnapshotMeta) {
		val metaFile = envelopeDir.resolve(META_FILE_NAME)
		writeJsonAtomic(metaFile, JSON.encodeToString(meta))
	}

	/**
	 * Atomically promotes `.staging/<dirName>` -> `entries/<dirName>`, fsyncs `entries/`,
	 * and optionally updates `latest -> entries/<dirName>/subvol` (skipped for `PRE_RESTORE` archival).
	 */
	fun promoteStagingEnvelope(meta: SnapshotMeta, updateLatest: Boolean = true): Path {
		validateEnvelopeName(meta.dirName)
		val src = stagingDir.resolve(meta.dirName)
		val dst = entriesDir.resolve(meta.dirName)
		Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE)
		ops.fsyncDirectory(entriesDir)
		safeFsyncDir(stagingDir)
		if (updateLatest) {
			updateLatestSymlinkTo(meta.dirName)
		}
		return dst
	}

	/**
	 * Moves a failed `.staging/<dirName>` into `.trash/` for reclamation.
	 */
	fun moveStagingToTrash(dirName: String): Path? {
		val src = stagingDir.resolve(dirName)
		if (!Files.exists(src, LinkOption.NOFOLLOW_LINKS)) return null
		val dst = uniqueTrashTarget(dirName)
		Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE)
		safeFsyncDir(stagingDir)
		safeFsyncDir(trashDir)
		return dst
	}

	/**
	 * Phase A (Logical Delete):
	 * 1. Atomically repoints (or removes) `latest` *before* moving `entries/<dirName>` so external
	 *    sync tools never observe a dangling `latest` symlink.
	 * 2. Atomically moves `entries/<dirName>` -> `.trash/<dirName>` and fsyncs parent directories.
	 *    If the move fails, restores `latest` to `meta.dirName` before rethrowing.
	 */
	fun trashEnvelopePhaseA(meta: SnapshotMeta, remainingEntries: List<SnapshotMeta>): PhaseATrashResult {
		validateEnvelopeName(meta.dirName)
		val src = entriesDir.resolve(meta.dirName)
		val dst = uniqueTrashTarget(meta.dirName)

		val previousLatestTarget = try {
			if (Files.isSymbolicLink(latestLink)) Files.readSymbolicLink(latestLink) else null
		} catch (_: IOException) {
			null
		}
		val wasPointingToTarget = previousLatestTarget == Path.of("entries", meta.dirName, SUBVOL_DIR_NAME)

		val newLatestId = reconcileLatestSymlink(remainingEntries)
		try {
			Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE)
		} catch (t: Throwable) {
			if (wasPointingToTarget) {
				try {
					updateLatestSymlinkTo(meta.dirName)
				} catch (restoreEx: Exception) {
					LOGGER.warn("Failed to restore latest symlink to '{}' after failed move: {}", meta.dirName, restoreEx.message)
				}
			}
			throw t
		}
		ops.fsyncDirectory(entriesDir)
		ops.fsyncDirectory(trashDir)
		return PhaseATrashResult(trashDir = dst, latestId = newLatestId)
	}

	/**
	 * Phase B (Physical Reclaim):
	 * 1. Flip `.trash/<dir>/subvol` to `rw` (`BTRFS_IOC_SUBVOL_SETFLAGS`).
	 * 2. Attempt O(1) `BTRFS_IOC_SNAP_DESTROY_V2` (`user_subvol_rm_allowed` fast path).
	 * 3. On `-EPERM`/`-EOPNOTSUPP`, recursively unlink contents with `SecureDirectoryStream`
	 *    (yielding between batches when `shouldYield()` is true) and `rmdir` empty subvolume.
	 * 4. Remove `meta.json` and `rmdir` the envelope wrapper directory.
	 */
	fun reclaimTrashEnvelopePhaseB(
		trashEnvelopeDir: Path,
		batchSize: Int,
		shouldYield: () -> Boolean,
		onYield: () -> Unit,
	) {
		if (!Files.exists(trashEnvelopeDir, LinkOption.NOFOLLOW_LINKS)) return
		if (!Files.isDirectory(trashEnvelopeDir, LinkOption.NOFOLLOW_LINKS)) {
			Files.deleteIfExists(trashEnvelopeDir)
			return
		}

		val subvolDir = trashEnvelopeDir.resolve(SUBVOL_DIR_NAME)
		if (Files.exists(subvolDir, LinkOption.NOFOLLOW_LINKS)) {
			deleteSubvolumeOrFallback(
				parentDir = trashEnvelopeDir,
				subvolName = SUBVOL_DIR_NAME,
				batchSize = batchSize,
				shouldYield = shouldYield,
				onYield = onYield,
			)
		}

		// Delete remaining envelope files (meta.json, any .tmp) safely
		ops.deleteDirectoryContentsSafely(trashEnvelopeDir, batchSize, shouldYield, onYield)
		ops.rmdir(trashEnvelopeDir)
		safeFsyncDir(trashDir)
	}

	/**
	 * Deletes a Btrfs subvolume (or plain directory) inside [parentDir]:
	 * flips `ro -> rw` first, tries `SNAP_DESTROY_V2`, and falls back to `SecureDirectoryStream`
	 * recursive unlink + `rmdir` on permission denied / unsupported.
	 */
	fun deleteSubvolumeOrFallback(
		parentDir: Path,
		subvolName: String,
		batchSize: Int,
		shouldYield: () -> Boolean,
		onYield: () -> Unit,
	) {
		val target = parentDir.resolve(subvolName)
		if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return
		if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
			Files.deleteIfExists(target)
			return
		}

		val isSubvol = try {
			ops.getInodeNumber(target) == BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID
		} catch (_: Exception) {
			false
		}

		if (isSubvol) {
			// Flip rw first: unprivileged user_subvol_rm_allowed and recursive unlink both require rw.
			try {
				if (ops.isReadOnlySubvol(target)) {
					ops.setReadOnlySubvol(target, false)
				}
			} catch (e: ErrnoException) {
				LOGGER.warn("Could not clear read-only flag on {} (errno={}); continuing delete attempt", target, e.errno)
			}

			try {
				ops.destroySubvolume(parentDir, subvolName)
				return
			} catch (e: ErrnoException) {
				if (!e.isPermissionDenied && !e.isNotSupported) {
					throw e
				}
				LOGGER.debug("SNAP_DESTROY_V2 unavailable for {} (errno={}); using SecureDirectoryStream fallback", target, e.errno)
			}
		}

		ops.deleteDirectoryContentsSafely(target, batchSize, shouldYield, onYield)
		ops.rmdir(target)
	}

	fun updateMetaPinned(meta: SnapshotMeta, pinned: Boolean): SnapshotMeta =
		updateMeta(meta) { it.copy(pinned = pinned) }

	fun updateMetaNote(meta: SnapshotMeta, note: String): SnapshotMeta =
		updateMeta(meta) { it.copy(note = note) }

	private fun updateMeta(meta: SnapshotMeta, transform: (SnapshotMeta) -> SnapshotMeta): SnapshotMeta {
		validateEnvelopeName(meta.dirName)
		val envelopeDir = entriesDir.resolve(meta.dirName)
		if (!Files.isDirectory(envelopeDir, LinkOption.NOFOLLOW_LINKS)) {
			throw IOException("Snapshot envelope directory missing: $envelopeDir")
		}
		val updated = transform(meta)
		writeEnvelopeMeta(envelopeDir, updated)
		return updated
	}

	fun writeRestoreJournal(journal: RestoreJournal) {
		ensureLayout()
		writeJsonAtomic(restoreJournalFile, JSON.encodeToString(journal))
	}

	fun readRestoreJournal(): RestoreJournal? {
		if (!Files.exists(restoreJournalFile, LinkOption.NOFOLLOW_LINKS)) return null
		val raw = Files.readString(restoreJournalFile, StandardCharsets.UTF_8)
		val journal = JSON.decodeFromString<RestoreJournal>(raw)
		if (journal.targetId < 1L || journal.targetDirName.isBlank() || journal.targetSubvolUuid.isBlank() ||
			journal.preRestoreId < 1L || journal.preRestoreDirName.isBlank() || journal.stagingSubvolName.isBlank()
		) {
			throw IOException("restore-journal.json contains invalid empty/non-positive fields")
		}
		validateEnvelopeName(journal.targetDirName)
		validateEnvelopeName(journal.preRestoreDirName)
		validateEnvelopeName(journal.stagingSubvolName)
		return journal
	}

	fun deleteRestoreJournal() {
		Files.deleteIfExists(restoreJournalFile)
		safeFsyncDir(stateDir)
	}

	/**
	 * Atomically updates `<levelSnapDir>/latest` to point via relative path to `entries/<dirName>/subvol`
	 * using `.latest.tmp` + POSIX `rename(2)` so external sync tools never see `ENOENT`.
	 */
	fun updateLatestSymlinkTo(dirName: String) {
		validateEnvelopeName(dirName)
		val tmpLink = levelSnapDir.resolve(LATEST_TMP_NAME)
		Files.deleteIfExists(tmpLink)
		val relativeTarget = Path.of("entries", dirName, SUBVOL_DIR_NAME)
		Files.createSymbolicLink(tmpLink, relativeTarget)
		ops.renameReplace(tmpLink, latestLink)
		safeFsyncDir(levelSnapDir)
	}

	/**
	 * Reconciles `latest`:
	 * - If `latest` already points to an existing committed snapshot in [committedEntries] (e.g., pinned to
	 *   the restored target snapshot after a rollback, or pointing to a newer snapshot after deleting an older one),
	 *   leave it untouched.
	 * - Otherwise (missing, dangling, or target was deleted/pruned), repoint to the newest remaining
	 *   non-`PRE_RESTORE` snapshot, or remove `latest` if no non-`PRE_RESTORE` snapshot remains.
	 */
	fun reconcileLatestSymlink(committedEntries: List<SnapshotMeta>): Long? {
		val targetToId = HashMap<Path, Long>(committedEntries.size)
		for (entry in committedEntries) {
			targetToId[Path.of("entries", entry.dirName, SUBVOL_DIR_NAME)] = entry.id
		}
		val currentTarget = try {
			if (Files.isSymbolicLink(latestLink)) Files.readSymbolicLink(latestLink) else null
		} catch (_: IOException) {
			null
		}
		if (currentTarget != null) {
			val existingId = targetToId[currentTarget]
			if (existingId != null) {
				return existingId
			}
		}

		val fallback = committedEntries
			.filter { it.trigger != SnapshotTrigger.PRE_RESTORE }
			.maxByOrNull { it.id }

		if (fallback == null) {
			if (Files.deleteIfExists(latestLink)) {
				safeFsyncDir(levelSnapDir)
			}
			return null
		}
		updateLatestSymlinkTo(fallback.dirName)
		return fallback.id
	}

	fun readEnvelopeMeta(envelopeDir: Path): SnapshotMeta? {
		val metaFile = envelopeDir.resolve(META_FILE_NAME)
		val subvolDir = envelopeDir.resolve(SUBVOL_DIR_NAME)
		if (!Files.isRegularFile(metaFile, LinkOption.NOFOLLOW_LINKS)) {
			LOGGER.error("Snapshot envelope '{}' is missing {}; ignoring entry", envelopeDir.fileName, META_FILE_NAME)
			return null
		}
		if (!Files.isDirectory(subvolDir, LinkOption.NOFOLLOW_LINKS)) {
			LOGGER.error("Snapshot envelope '{}' is missing {}/ directory; ignoring entry", envelopeDir.fileName, SUBVOL_DIR_NAME)
			return null
		}
		return try {
			val raw = Files.readString(metaFile, StandardCharsets.UTF_8)
			val meta = JSON.decodeFromString<SnapshotMeta>(raw)
			if (meta.id < 1L || meta.dirName.isBlank() || meta.subvolUuid.isBlank()) {
				LOGGER.error("Snapshot envelope '{}' has invalid metadata; ignoring entry", envelopeDir.fileName)
				null
			} else {
				val actualDirName = envelopeDir.fileName.toString()
				val cleanNote = SnapshotMeta.sanitizeNote(meta.note)
				val cleanTargetId = meta.restoreTargetId?.takeIf { it >= 1L }
				if (meta.dirName != actualDirName || meta.note != cleanNote || meta.restoreTargetId != cleanTargetId) {
					meta.copy(dirName = actualDirName, note = cleanNote, restoreTargetId = cleanTargetId)
				} else {
					meta
				}
			}
		} catch (e: Exception) {
			LOGGER.error("Failed to parse {} for snapshot envelope '{}'", META_FILE_NAME, envelopeDir.fileName, e)
			null
		}
	}

	fun writeJsonAtomic(target: Path, json: String) {
		val parent = target.parent ?: throw IOException("Target path has no parent: $target")
		Files.createDirectories(parent)
		val tmp = parent.resolve("${target.fileName}.tmp")
		val bytes = json.toByteArray(StandardCharsets.UTF_8)
		FileChannel.open(
			tmp,
			StandardOpenOption.CREATE,
			StandardOpenOption.TRUNCATE_EXISTING,
			StandardOpenOption.WRITE,
		).use { ch ->
			val buf = ByteBuffer.wrap(bytes)
			while (buf.hasRemaining()) {
				ch.write(buf)
			}
			ch.force(true)
		}
		Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		safeFsyncDir(parent)
	}

	private fun readIdCounterSafe(): Long {
		if (!Files.isRegularFile(idCounterFile, LinkOption.NOFOLLOW_LINKS)) return 0L
		return try {
			val raw = Files.readString(idCounterFile, StandardCharsets.UTF_8)
			val state = JSON.decodeFromString<IdCounterState>(raw)
			state.lastId.coerceAtLeast(0L)
		} catch (e: Exception) {
			LOGGER.warn("Failed to parse {}; reconstructing ID counter from on-disk envelopes", idCounterFile, e)
			0L
		}
	}

	private fun persistIdCounterLocked(lastId: Long) {
		writeJsonAtomic(idCounterFile, JSON.encodeToString(IdCounterState(lastId = lastId)))
	}

	private fun uniqueTrashTarget(baseName: String): Path {
		var candidate = trashDir.resolve(baseName)
		var suffix = 1
		while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
			candidate = trashDir.resolve("${baseName}_$suffix")
			suffix++
		}
		return candidate
	}

	private fun cleanTmpFilesInDir(dir: Path) {
		if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
		Files.list(dir).use { stream ->
			for (file in stream) {
				if (file.fileName.toString().endsWith(".tmp") && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
					Files.deleteIfExists(file)
				}
			}
		}
	}

	private fun safeFsyncDir(dir: Path) {
		try {
			ops.fsyncDirectory(dir)
		} catch (e: Exception) {
			LOGGER.debug("fsyncDirectory({}) skipped/failed: {}", dir, e.message)
		}
	}

	companion object {
		private val LOGGER = LoggerFactory.getLogger("mcbtrfs")
		private val JSON: Json = Json {
			prettyPrint = true
			encodeDefaults = true
			ignoreUnknownKeys = true
			explicitNulls = true
		}
		private val DIR_TIME_FORMATTER: DateTimeFormatter =
			DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
		private val SAFE_NAME_REGEX = Regex("^[a-zA-Z0-9._-]{1,128}$")

		const val SUBVOL_DIR_NAME: String = "subvol"
		const val META_FILE_NAME: String = "meta.json"
		const val LATEST_TMP_NAME: String = ".latest.tmp"

		/**
		 * Formats `<paddedId>_<yyyyMMdd-HHmmss>_<trigger>` using `padStart(6, '0')`
		 * (minimum 6 digits, expanding naturally past 999999 without truncation).
		 */
		fun formatEnvelopeDirName(id: Long, createdAt: Instant, trigger: SnapshotTrigger): String {
			require(id >= 1L) { "Snapshot id must be >= 1, got $id" }
			val paddedId = id.toString().padStart(6, '0')
			val ts = DIR_TIME_FORMATTER.format(createdAt)
			return "${paddedId}_${ts}_${trigger.dirSlug}"
		}

		fun extractPrefixId(dirName: String): Long? {
			val idx = dirName.indexOf('_')
			if (idx <= 0) return null
			return dirName.substring(0, idx).toLongOrNull()?.takeIf { it >= 1L }
		}

		fun validateEnvelopeName(name: String) {
			require(name != "." && name != ".." && SAFE_NAME_REGEX.matches(name)) {
				"Unsafe snapshot envelope name: '$name'"
			}
		}
	}
}
