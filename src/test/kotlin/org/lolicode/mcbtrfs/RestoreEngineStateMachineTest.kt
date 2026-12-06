package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.ErrnoException
import org.lolicode.mcbtrfs.nativefs.FsInfo
import org.lolicode.mcbtrfs.nativefs.SpaceReport
import org.lolicode.mcbtrfs.nativefs.SubvolInfo
import org.lolicode.mcbtrfs.nativefs.UnlinkHelper
import org.lolicode.mcbtrfs.preflight.PreflightChecker
import org.lolicode.mcbtrfs.preflight.PreflightFailedException
import org.lolicode.mcbtrfs.preflight.WorldPathResolver
import org.lolicode.mcbtrfs.restore.EarlyBootRestoreResult
import org.lolicode.mcbtrfs.restore.RestoreEngine
import org.lolicode.mcbtrfs.restore.RestoreFatalException
import org.lolicode.mcbtrfs.storage.RestoreJournal
import org.lolicode.mcbtrfs.storage.RestorePhase
import org.lolicode.mcbtrfs.storage.SessionAlertKind
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID

/**
 * Filesystem-independent unit tests for [RestoreEngine] crash-recovery transitions,
 * [WorldPathResolver], and monotonic ID formatting past 999,999.
 */
class RestoreEngineStateMachineTest {
	private class FakeBtrfsOps(val fsid: UUID = UUID.randomUUID()) : BtrfsOps {
		val subvolUuids = HashMap<Path, UUID>()
		val parentUuids = HashMap<Path, UUID?>()
		val roFlags = HashMap<Path, Boolean>()
		val inodeFlagsByPath = HashMap<Path, Int>()
		var failNextExchange: Boolean = false
		var failSnapshotWhenDestContains: String? = null
		var onFsyncDirectory: ((Path) -> Unit)? = null

		fun registerSubvol(path: Path, uuid: UUID = UUID.randomUUID(), ro: Boolean = false, parentUuid: UUID? = null): UUID {
			val norm = path.toAbsolutePath().normalize()
			subvolUuids[norm] = uuid
			parentUuids[norm] = parentUuid
			roFlags[norm] = ro
			return uuid
		}

		override fun isBtrfs(path: Path): Boolean = true
		override fun getFsInfo(dir: Path): FsInfo = FsInfo(fsid, 1L, 16384, 4096)
		override fun getSubvolInfo(subvolDir: Path): SubvolInfo {
			val norm = subvolDir.toAbsolutePath().normalize()
			val uuid = subvolUuids[norm] ?: throw ErrnoException("getSubvolInfo", BtrfsLayouts.EINVAL, "not a subvol")
			val ro = roFlags[norm] == true
			return SubvolInfo(
				treeId = 257L,
				name = norm.fileName.toString(),
				parentId = 5L,
				dirId = 256L,
				generation = 1L,
				rootFlags = if (ro) BtrfsLayouts.BTRFS_ROOT_SUBVOL_RDONLY else 0L,
				uuid = uuid,
				parentUuid = parentUuids[norm],
				receivedUuid = null,
			)
		}

		override fun getInodeNumber(path: Path): Long =
			if (subvolUuids.containsKey(path.toAbsolutePath().normalize())) BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID else 1000L

		override fun getInodeFlags(path: Path): Int = inodeFlagsByPath[path.toAbsolutePath().normalize()] ?: 0
		override fun isReadOnlySubvol(subvolDir: Path): Boolean = roFlags[subvolDir.toAbsolutePath().normalize()] == true
		override fun setReadOnlySubvol(subvolDir: Path, readOnly: Boolean) {
			roFlags[subvolDir.toAbsolutePath().normalize()] = readOnly
		}

		override fun createSubvolume(parentDir: Path, name: String) {
			val dir = parentDir.resolve(name)
			Files.createDirectories(dir)
			registerSubvol(dir, ro = false)
		}

		override fun createSnapshot(sourceSubvol: Path, destParentDir: Path, destName: String, readOnly: Boolean) {
			val match = failSnapshotWhenDestContains
			if (match != null && destParentDir.toString().contains(match)) {
				throw ErrnoException("SNAP_CREATE_V2", BtrfsLayouts.ENOSPC, "simulated archive ENOSPC")
			}
			val dst = destParentDir.resolve(destName)
			copyTree(sourceSubvol, dst)
			val srcUuid = subvolUuids[sourceSubvol.toAbsolutePath().normalize()]
			registerSubvol(dst, ro = readOnly, parentUuid = srcUuid)
		}

		override fun destroySubvolume(parentDir: Path, subvolName: String) {
			throw ErrnoException("SNAP_DESTROY_V2", BtrfsLayouts.EPERM, "simulated unprivileged mount")
		}

		override fun querySpaceReport(path: Path): SpaceReport = SpaceReport(100L * 1024 * 1024 * 1024, 200L * 1024 * 1024 * 1024, emptyList())
		override fun fsyncDirectory(dir: Path) {
			onFsyncDirectory?.invoke(dir)
		}
		override fun renameReplace(oldPath: Path, newPath: Path) {
			Files.move(oldPath, newPath, StandardCopyOption.REPLACE_EXISTING)
		}

		override fun renameExchange(pathA: Path, pathB: Path) {
			if (failNextExchange) {
				failNextExchange = false
				throw ErrnoException("renameat2", BtrfsLayouts.EBUSY, "simulated busy")
			}
			val normA = pathA.toAbsolutePath().normalize()
			val normB = pathB.toAbsolutePath().normalize()
			val tmp = normA.parent.resolve(".swap_tmp_${UUID.randomUUID()}")
			Files.move(normA, tmp)
			Files.move(normB, normA)
			Files.move(tmp, normB)

			val uuidA = subvolUuids.remove(normA)
			val uuidB = subvolUuids.remove(normB)
			val parentA = parentUuids.remove(normA)
			val parentB = parentUuids.remove(normB)
			val roA = roFlags.remove(normA)
			val roB = roFlags.remove(normB)
			if (uuidB != null) subvolUuids[normA] = uuidB
			if (uuidA != null) subvolUuids[normB] = uuidA
			if (parentB != null) parentUuids[normA] = parentB
			if (parentA != null) parentUuids[normB] = parentA
			if (roB != null) roFlags[normA] = roB
			if (roA != null) roFlags[normB] = roA
		}

		override fun rmdir(dir: Path) {
			val norm = dir.toAbsolutePath().normalize()
			Files.deleteIfExists(norm)
			subvolUuids.remove(norm)
			roFlags.remove(norm)
		}

		override fun listMountRoots(): Set<Path> = emptySet()

		override fun deleteDirectoryContentsSafely(
			rootDir: Path,
			batchSize: Int,
			shouldYield: () -> Boolean,
			onYield: () -> Unit,
		) {
			UnlinkHelper.deleteDirectoryContentsSafely(rootDir, batchSize, shouldYield, onYield)
		}

		private fun copyTree(src: Path, dst: Path) {
			Files.walk(src).use { stream ->
				for (p in stream) {
					val target = dst.resolve(src.relativize(p))
					if (Files.isDirectory(p)) {
						Files.createDirectories(target)
					} else {
						Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING)
					}
				}
			}
		}
	}

	@Test
	fun `full STAGED restore swaps world archives PRE_RESTORE and updates latest`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		Files.writeString(worldDir.resolve("marker.txt"), "CURRENT_V2")
		ops.registerSubvol(worldDir, ro = false)

		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		// Create target snapshot #1 containing V1
		val snapDirName = SnapshotRepository.formatEnvelopeDirName(1L, Instant.parse("2026-11-25T10:00:00Z"), SnapshotTrigger.MANUAL)
		val snapEnv = repo.entriesDir.resolve(snapDirName)
		val snapSubvol = snapEnv.resolve("subvol")
		Files.createDirectories(snapSubvol)
		Files.writeString(snapSubvol.resolve("marker.txt"), "SNAPSHOT_V1")
		val snapUuid = ops.registerSubvol(snapSubvol, ro = true)
		repo.writeEnvelopeMeta(
			snapEnv,
			SnapshotMeta(
				id = 1L,
				dirName = snapDirName,
				createdAtEpochMs = 1000L,
				trigger = SnapshotTrigger.MANUAL,
				pinned = false,
				note = "",
				mcVersion = "26.3",
				levelName = "world",
				subvolId = 257L,
				subvolUuid = snapUuid.toString(),
				parentSubvolUuid = null,
				initiatorUuid = null,
				initiatorName = "Admin",
				saveDurationMs = 1L,
				ioctlDurationMs = 1L,
			)
		)

		val preRestoreDir = SnapshotRepository.formatEnvelopeDirName(2L, Instant.parse("2026-11-25T11:00:00Z"), SnapshotTrigger.PRE_RESTORE)
		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = 1L,
				targetDirName = snapDirName,
				targetSubvolUuid = snapUuid.toString(),
				preRestoreId = 2L,
				preRestoreDirName = preRestoreDir,
				originalWorldUuid = null,
				newWorldUuid = null,
				initiatorUuid = UUID.randomUUID().toString(),
				initiatorName = "Admin",
				requestedAtEpochMs = 2000L,
			)
		)

		val result = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		val restored = assertInstanceOf(EarlyBootRestoreResult.Restored::class.java, result)
		assertEquals(1L, restored.targetId)
		assertEquals(2L, restored.preRestoreId)
		assertEquals("SNAPSHOT_V1", Files.readString(worldDir.resolve("marker.txt")))
		assertEquals("CURRENT_V2", Files.readString(repo.entriesDir.resolve(preRestoreDir).resolve("subvol/marker.txt")))
		// `latest` points to restored target #1 (not displaced PRE_RESTORE #2) and stays pinned across startup sweep!
		assertEquals(Path.of("entries", snapDirName, "subvol"), Files.readSymbolicLink(repo.latestLink))
		repo.sweepOnStartup()
		assertEquals(Path.of("entries", snapDirName, "subvol"), Files.readSymbolicLink(repo.latestLink))

		// Deleting restored target #1 when only PRE_RESTORE #2 remains removes `latest` rather than pointing to PRE_RESTORE
		val sweepEntries = repo.sweepOnStartup().committedEntries
		val preRestoreMeta = sweepEntries.first { it.id == 2L }
		assertEquals("", preRestoreMeta.note, "PRE_RESTORE archival should keep user note empty")
		assertEquals(1L, preRestoreMeta.restoreTargetId, "PRE_RESTORE archival should record structured restoreTargetId")
		val targetMeta = sweepEntries.first { it.id == 1L }
		repo.trashEnvelopePhaseA(targetMeta, sweepEntries.filter { it.id != 1L })
		assertFalse(Files.exists(repo.latestLink, java.nio.file.LinkOption.NOFOLLOW_LINKS))
		assertFalse(Files.exists(repo.restoreJournalFile))
		assertFalse(Files.exists(tmp.resolve(RestoreJournal.DEFAULT_STAGING_SUBVOL_NAME)))
	}

	@Test
	fun `missing target snapshot or low space fails open and returns initiator alert`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		Files.writeString(worldDir.resolve("marker.txt"), "UNTOUCHED")
		ops.registerSubvol(worldDir, ro = false)

		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		val initiator = UUID.randomUUID()
		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = 99L,
				targetDirName = "000099_20261125-100000_manual",
				targetSubvolUuid = UUID.randomUUID().toString(),
				preRestoreId = 100L,
				preRestoreDirName = "000100_20261125-110000_pre-restore",
				originalWorldUuid = null,
				newWorldUuid = null,
				initiatorUuid = initiator.toString(),
				initiatorName = "ModeratorA",
				requestedAtEpochMs = 2000L,
			)
		)

		val result = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		val failed = assertInstanceOf(EarlyBootRestoreResult.FailedOpen::class.java, result)
		assertEquals(99L, failed.alert.targetId)
		assertEquals(initiator, failed.alert.initiatorUuid)
		assertEquals("UNTOUCHED", Files.readString(worldDir.resolve("marker.txt")))
		assertFalse(Files.exists(repo.restoreJournalFile))
	}

	@Test
	fun `READY_TO_SWAP recovery distinguishes already-swapped vs not-yet-swapped vs tampered world`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		val stagingDir = tmp.resolve(RestoreJournal.DEFAULT_STAGING_SUBVOL_NAME)
		Files.createDirectories(worldDir)
		Files.createDirectories(stagingDir)
		Files.writeString(worldDir.resolve("marker.txt"), "ALREADY_RESTORED_V1")
		Files.writeString(stagingDir.resolve("marker.txt"), "OLD_DISPLACED_V2")

		val newWorldUuid = ops.registerSubvol(worldDir, ro = false)
		val origWorldUuid = ops.registerSubvol(stagingDir, ro = false)

		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		// Case A: power dropped right after RENAME_EXCHANGE (world has newWorldUuid!) -> must NOT swap back!
		val preDir = "000002_20261125-110000_pre-restore"
		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.READY_TO_SWAP,
				targetId = 1L,
				targetDirName = "000001_20261125-100000_auto",
				targetSubvolUuid = UUID.randomUUID().toString(),
				preRestoreId = 2L,
				preRestoreDirName = preDir,
				originalWorldUuid = origWorldUuid.toString(),
				newWorldUuid = newWorldUuid.toString(),
				initiatorUuid = null,
				initiatorName = "Admin",
				requestedAtEpochMs = 2000L,
			)
		)

		val res = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		assertInstanceOf(EarlyBootRestoreResult.Restored::class.java, res)
		assertEquals("ALREADY_RESTORED_V1", Files.readString(worldDir.resolve("marker.txt")))
		assertEquals("OLD_DISPLACED_V2", Files.readString(repo.entriesDir.resolve(preDir).resolve("subvol/marker.txt")))

		// Case B: world UUID matches neither original nor new -> fail-closed!
		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.READY_TO_SWAP,
				targetId = 1L,
				targetDirName = "000001_20261125-100000_auto",
				targetSubvolUuid = UUID.randomUUID().toString(),
				preRestoreId = 3L,
				preRestoreDirName = "000003_20261125-120000_pre-restore",
				originalWorldUuid = UUID.randomUUID().toString(),
				newWorldUuid = UUID.randomUUID().toString(),
				initiatorUuid = null,
				initiatorName = "Admin",
				requestedAtEpochMs = 3000L,
			)
		)
		assertThrows(RestoreFatalException::class.java) {
			RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		}
	}

	@Test
	fun `WorldPathResolver handles launch flags eula and server properties`(@TempDir gameDir: Path) {
		// Without eula.txt -> skipBootstrap
		val noEula = WorldPathResolver.resolve(gameDir, emptyArray())
		assertTrue(noEula.skipBootstrap)

		Files.writeString(gameDir.resolve("eula.txt"), "eula=true\n")
		Files.writeString(gameDir.resolve("server.properties"), "level-name=survival_smp\n")

		// --initSettings skips even with eula=true
		assertTrue(WorldPathResolver.resolve(gameDir, arrayOf("--initSettings")).skipBootstrap)

		// Reads level-name from server.properties
		val fromProps = WorldPathResolver.resolve(gameDir, arrayOf("--nogui"))
		assertFalse(fromProps.skipBootstrap)
		assertEquals("survival_smp", fromProps.levelName)
		assertEquals(gameDir.resolve("survival_smp").toAbsolutePath().normalize(), fromProps.worldDir)

		// CLI --universe and --world override server.properties (both -- and JOpt single-dash - forms)
		val fromCli = WorldPathResolver.resolve(gameDir, arrayOf("--universe", "worlds", "--world", "custom_w"))
		assertEquals("custom_w", fromCli.levelName)
		assertEquals(gameDir.resolve("worlds/custom_w").toAbsolutePath().normalize(), fromCli.worldDir)

		val fromSingleDash = WorldPathResolver.resolve(gameDir, arrayOf("-universe", "alt_worlds", "-world=single_w"))
		assertEquals("single_w", fromSingleDash.levelName)
		assertEquals(gameDir.resolve("alt_worlds/single_w").toAbsolutePath().normalize(), fromSingleDash.worldDir)

		assertTrue(WorldPathResolver.resolve(gameDir, arrayOf("-initSettings")).skipBootstrap)
		assertTrue(WorldPathResolver.resolve(gameDir, arrayOf("-help")).skipBootstrap)
		assertTrue(WorldPathResolver.resolve(gameDir, arrayOf("-version")).skipBootstrap)
	}

	@Test
	fun `corrupt empty-object or unknown-enum restore-journal fails open cleanly and corrupt meta is skipped on sweep`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		ops.registerSubvol(worldDir, ro = false)

		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		// 1. Corrupt `{}` restore-journal.json -> fails open cleanly (no Kotlin NPE!) and removes journal
		Files.writeString(repo.restoreJournalFile, "{}")
		val emptyRes = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		assertInstanceOf(EarlyBootRestoreResult.FailedOpen::class.java, emptyRes)
		assertFalse(Files.exists(repo.restoreJournalFile))

		// 2. Unknown enum phase in restore-journal.json -> fails open cleanly
		Files.writeString(repo.restoreJournalFile, """{"phase":"UNKNOWN_PHASE","targetId":1}""")
		val badEnumRes = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		assertInstanceOf(EarlyBootRestoreResult.FailedOpen::class.java, badEnumRes)
		assertFalse(Files.exists(repo.restoreJournalFile))

		// 3. Corrupt meta.json with `{}` or unknown trigger enum is skipped during sweepOnStartup() without crashing
		val badEnv = repo.entriesDir.resolve("000001_20261125-100000_auto")
		Files.createDirectories(badEnv.resolve("subvol"))
		Files.writeString(badEnv.resolve("meta.json"), "{}")
		val badEnumEnv = repo.entriesDir.resolve("000002_20261125-100000_auto")
		Files.createDirectories(badEnumEnv.resolve("subvol"))
		Files.writeString(badEnumEnv.resolve("meta.json"), """{"id":2,"dirName":"000002_20261125-100000_auto","createdAtEpochMs":1,"trigger":"BOGUS","pinned":false,"mcVersion":"26.3","levelName":"world","subvolId":1,"subvolUuid":"u","initiatorName":"x"}""")

		val sweep = repo.sweepOnStartup()
		assertTrue(sweep.committedEntries.isEmpty())
	}

	@Test
	fun `failed PRE_RESTORE archival preserves staging subvol at unique unarchived path and returns archive alert`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		Files.writeString(worldDir.resolve("marker.txt"), "PREVIOUS_WORLD_VALUABLE")
		ops.registerSubvol(worldDir, ro = false)

		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		val snapDirName = SnapshotRepository.formatEnvelopeDirName(1L, Instant.parse("2026-11-25T10:00:00Z"), SnapshotTrigger.MANUAL)
		val snapEnv = repo.entriesDir.resolve(snapDirName)
		val snapSubvol = snapEnv.resolve("subvol")
		Files.createDirectories(snapSubvol)
		Files.writeString(snapSubvol.resolve("marker.txt"), "RESTORED_TARGET")
		val snapUuid = ops.registerSubvol(snapSubvol, ro = true)

		val preRestoreDir = SnapshotRepository.formatEnvelopeDirName(2L, Instant.parse("2026-11-25T11:00:00Z"), SnapshotTrigger.PRE_RESTORE)
		ops.failSnapshotWhenDestContains = preRestoreDir

		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = 1L,
				targetDirName = snapDirName,
				targetSubvolUuid = snapUuid.toString(),
				preRestoreId = 2L,
				preRestoreDirName = preRestoreDir,
				initiatorUuid = null,
				initiatorName = "Admin",
				requestedAtEpochMs = 2000L,
			)
		)

		val res = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		val restored = assertInstanceOf(EarlyBootRestoreResult.Restored::class.java, res)
		assertEquals("RESTORED_TARGET", Files.readString(worldDir.resolve("marker.txt")))
		assertEquals(null, restored.preRestoreId)
		val alert = restored.archiveAlert
		assertNotNull(alert)
		assertEquals(SessionAlertKind.PRE_RESTORE_ARCHIVE_FAILED, alert!!.kind)
		assertNotNull(alert.recoveryPath)

		val preservedPath = Path.of(alert.recoveryPath!!)
		assertTrue(preservedPath.fileName.toString().startsWith(".world.unarchived_"))
		assertEquals("PREVIOUS_WORLD_VALUABLE", Files.readString(preservedPath.resolve("marker.txt")))
		assertFalse(Files.exists(tmp.resolve(RestoreJournal.DEFAULT_STAGING_SUBVOL_NAME)))
		assertFalse(Files.exists(repo.restoreJournalFile))
	}

	@Test
	fun `PreflightChecker rejects level-name path traversal escaping snapshot root`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		ops.registerSubvol(worldDir, ro = false)
		val snapRoot = tmp.resolve("snapshots")
		Files.createDirectories(snapRoot)

		assertThrows(PreflightFailedException::class.java) {
			PreflightChecker.validate(worldDir, snapRoot, "../escaped", ops)
		}
		assertThrows(PreflightFailedException::class.java) {
			PreflightChecker.validate(worldDir, snapRoot, ".", ops)
		}
	}

	@Test
	fun `post-swap fsyncDirectory or journal write failure NEVER calls failOpen or deletes displaced original world`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		Files.writeString(worldDir.resolve("marker.txt"), "ORIGINAL_PRECIOUS_WORLD")
		ops.registerSubvol(worldDir, ro = false)

		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		val snapDirName = SnapshotRepository.formatEnvelopeDirName(1L, Instant.parse("2026-11-25T10:00:00Z"), SnapshotTrigger.MANUAL)
		val snapSubvol = repo.entriesDir.resolve(snapDirName).resolve("subvol")
		Files.createDirectories(snapSubvol)
		Files.writeString(snapSubvol.resolve("marker.txt"), "RESTORED_V1")
		val snapUuid = ops.registerSubvol(snapSubvol, ro = true)

		val preRestoreDir = SnapshotRepository.formatEnvelopeDirName(2L, Instant.parse("2026-11-25T11:00:00Z"), SnapshotTrigger.PRE_RESTORE)
		val stagingName = RestoreJournal.stagingSubvolNameFor(2L)
		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = 1L,
				targetDirName = snapDirName,
				targetSubvolUuid = snapUuid.toString(),
				preRestoreId = 2L,
				preRestoreDirName = preRestoreDir,
				stagingSubvolName = stagingName,
				initiatorUuid = null,
				initiatorName = "Admin",
				requestedAtEpochMs = 2000L,
			)
		)

		// 1) Make post-swap fsyncDirectory(worldParent) genuinely throw EIO
		// 2) Simultaneously plant a directory at restore-journal.json.tmp so post-swap
		//    writeRestoreJournal(SWAPPED_PENDING_ARCHIVE) genuinely throws IOException!
		val journalTmpBlocker = repo.stateDir.resolve("restore-journal.json.tmp")
		var worldParentFsyncCount = 0
		var postSwapFsyncThrew = false
		ops.onFsyncDirectory = { dir ->
			if (dir == tmp) {
				worldParentFsyncCount++
				if (worldParentFsyncCount == 2) {
					Files.createDirectory(journalTmpBlocker)
					postSwapFsyncThrew = true
					throw ErrnoException("fsync", BtrfsLayouts.EIO, "simulated post-swap fsync EIO")
				}
			}
		}

		try {
			val result = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
			assertTrue(postSwapFsyncThrew, "Expected post-swap fsyncDirectory to have executed and thrown")
			val restored = assertInstanceOf(EarlyBootRestoreResult.Restored::class.java, result)
			assertEquals(1L, restored.targetId)
			assertEquals(2L, restored.preRestoreId)
			assertEquals("RESTORED_V1", Files.readString(worldDir.resolve("marker.txt")))
			assertEquals(
				"ORIGINAL_PRECIOUS_WORLD",
				Files.readString(repo.entriesDir.resolve(preRestoreDir).resolve("subvol/marker.txt")),
				"Original displaced world MUST be archived intact even if post-swap fsync and journal update throw!",
			)
		} finally {
			Files.deleteIfExists(journalTmpBlocker)
		}
	}

	@Test
	fun `PREPARING refuses to delete unrecognized pre-existing staging directory instead of wiping unarchived world`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		Files.writeString(worldDir.resolve("marker.txt"), "LIVE_WORLD")
		ops.registerSubvol(worldDir, ro = false)

		// Simulate an unrecognized/unarchived displaced world left at the staging path!
		val stagingName = RestoreJournal.stagingSubvolNameFor(2L)
		val strayWorld = tmp.resolve(stagingName)
		Files.createDirectories(strayWorld)
		Files.writeString(strayWorld.resolve("marker.txt"), "UNARCHIVED_PREVIOUS_WORLD")
		ops.registerSubvol(strayWorld, ro = false, parentUuid = null)

		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		val snapDirName = SnapshotRepository.formatEnvelopeDirName(1L, Instant.parse("2026-11-25T10:00:00Z"), SnapshotTrigger.MANUAL)
		val snapSubvol = repo.entriesDir.resolve(snapDirName).resolve("subvol")
		Files.createDirectories(snapSubvol)
		Files.writeString(snapSubvol.resolve("marker.txt"), "SNAPSHOT_V1")
		val snapUuid = ops.registerSubvol(snapSubvol, ro = true)

		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = 1L,
				targetDirName = snapDirName,
				targetSubvolUuid = snapUuid.toString(),
				preRestoreId = 2L,
				preRestoreDirName = "000002_20261125-110000_pre-restore",
				stagingSubvolName = stagingName,
				initiatorUuid = null,
				initiatorName = "Admin",
				requestedAtEpochMs = 2000L,
			)
		)

		val res = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		assertInstanceOf(EarlyBootRestoreResult.FailedOpen::class.java, res)
		assertEquals("LIVE_WORLD", Files.readString(worldDir.resolve("marker.txt")))
		assertTrue(Files.isDirectory(strayWorld), "PREPARING MUST NOT delete an unrecognized pre-existing staging dir!")
		assertEquals("UNARCHIVED_PREVIOUS_WORLD", Files.readString(strayWorld.resolve("marker.txt")))
	}

	@Test
	fun `PREPARING rejects plain non-subvolume directory even if parent subvol matches and PreflightChecker audits 26_1+ dimensions region NOCOW`(@TempDir tmp: Path) {
		val ops = FakeBtrfsOps()
		val worldDir = tmp.resolve("world")
		val netherRegion = worldDir.resolve("dimensions/minecraft/the_nether/region")
		Files.createDirectories(netherRegion)
		ops.registerSubvol(worldDir, ro = false)
		ops.inodeFlagsByPath[netherRegion.toAbsolutePath().normalize()] = BtrfsLayouts.FS_NOCOW_FL

		val snapRoot = tmp.resolve("snapshots")
		Files.createDirectories(snapRoot)
		val report = PreflightChecker.validate(worldDir, snapRoot, "world", ops)
		assertTrue(report.hasNoCowWarning, "Expected FS_NOCOW_FL warning on 26.1+ dimensions/minecraft/the_nether/region")

		// Plain directory at stagingPath (inode != 256) must NOT be deleted by PREPARING
		val repo = SnapshotRepository(snapRoot.resolve("world"), ops)
		repo.ensureLayout()
		val snapDirName = SnapshotRepository.formatEnvelopeDirName(1L, Instant.parse("2026-11-25T10:00:00Z"), SnapshotTrigger.MANUAL)
		val snapSubvol = repo.entriesDir.resolve(snapDirName).resolve("subvol")
		Files.createDirectories(snapSubvol)
		val snapUuid = ops.registerSubvol(snapSubvol, ro = true)

		val stagingName = RestoreJournal.stagingSubvolNameFor(2L)
		val plainStagingDir = tmp.resolve(stagingName)
		Files.createDirectories(plainStagingDir)
		Files.writeString(plainStagingDir.resolve("keep.txt"), "PLAIN_DIR")
		// Note: NOT registered in ops.subvolUuids -> getInodeNumber returns 1000L (!= 256)

		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = 1L,
				targetDirName = snapDirName,
				targetSubvolUuid = snapUuid.toString(),
				preRestoreId = 2L,
				preRestoreDirName = "000002_20261125-110000_pre-restore",
				stagingSubvolName = stagingName,
				initiatorUuid = null,
				initiatorName = "Admin",
				requestedAtEpochMs = 2000L,
			)
		)

		val res = RestoreEngine.executeIfPending(worldDir, "world", "26.3", ModConfig(), repo, ops) { null }
		assertInstanceOf(EarlyBootRestoreResult.FailedOpen::class.java, res)
		assertEquals("PLAIN_DIR", Files.readString(plainStagingDir.resolve("keep.txt")))
	}

	@Test
	fun `monotonic ID directory naming expands cleanly past 999999 without truncation`() {
		val ts = Instant.parse("2084-01-01T12:00:00Z")
		val d42 = SnapshotRepository.formatEnvelopeDirName(42L, ts, SnapshotTrigger.SCHEDULED)
		val d999k = SnapshotRepository.formatEnvelopeDirName(999_999L, ts, SnapshotTrigger.SCHEDULED)
		val d1m = SnapshotRepository.formatEnvelopeDirName(1_000_000L, ts, SnapshotTrigger.MANUAL)

		assertEquals("000042_20840101-120000_auto", d42)
		assertEquals("999999_20840101-120000_auto", d999k)
		assertEquals("1000000_20840101-120000_manual", d1m)
		assertEquals(42L, SnapshotRepository.extractPrefixId(d42))
		assertEquals(999_999L, SnapshotRepository.extractPrefixId(d999k))
		assertEquals(1_000_000L, SnapshotRepository.extractPrefixId(d1m))
	}
}
