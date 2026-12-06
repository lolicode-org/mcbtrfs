package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.config.ScheduleConfig
import org.lolicode.mcbtrfs.config.StorageConfig
import org.lolicode.mcbtrfs.config.WorkerConfig
import org.lolicode.mcbtrfs.core.CreateOutcome
import org.lolicode.mcbtrfs.core.DeleteOutcome
import org.lolicode.mcbtrfs.core.QuiesceSnapshotTimings
import org.lolicode.mcbtrfs.core.SnapshotCoordinator
import org.lolicode.mcbtrfs.core.WorldQuiescer
import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.NativeBtrfsOps
import org.lolicode.mcbtrfs.preflight.PreflightChecker
import org.lolicode.mcbtrfs.preflight.PreflightFailedException
import org.lolicode.mcbtrfs.restore.EarlyBootRestoreResult
import org.lolicode.mcbtrfs.restore.RestoreEngine
import org.lolicode.mcbtrfs.storage.RestoreFailureAlert
import org.lolicode.mcbtrfs.storage.RestoreJournal
import org.lolicode.mcbtrfs.storage.RestorePhase
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Real Linux kernel Btrfs integration test suite using Java 25 FFM [NativeBtrfsOps].
 *
 * Automatically skips via JUnit `Assumptions` on non-Btrfs environments (`ext4`, macOS, etc.).
 * Set `BTRFS_TEST_DIR` (e.g. loopback Btrfs mount in GitHub Actions) or run inside a Btrfs workspace.
 */
class BtrfsIntegrationTest {
	private lateinit var testRoot: Path

	@BeforeEach
	fun setUp() {
		assumeTrue(System.getProperty("os.name").lowercase().contains("linux"), "Btrfs integration tests require Linux")

		val configuredRoot = System.getenv("BTRFS_TEST_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
			?: Path.of("build/btrfs-it-sandbox").toAbsolutePath()
		Files.createDirectories(configuredRoot)
		assumeTrue(
			NativeBtrfsOps.isBtrfs(configuredRoot),
			"Skipping Btrfs integration tests: '$configuredRoot' is not on a Btrfs filesystem (set BTRFS_TEST_DIR)",
		)
		testRoot = Files.createTempDirectory(configuredRoot, "btrfs-snap-it-")
	}

	@AfterEach
	fun tearDown() {
		if (::testRoot.isInitialized && Files.exists(testRoot, LinkOption.NOFOLLOW_LINKS)) {
			recursivelyCleanSubvolumesAndDirs(testRoot)
		}
	}

	private fun recursivelyCleanSubvolumesAndDirs(dir: Path) {
		if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
		if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
			Files.deleteIfExists(dir)
			return
		}
		// Ensure subvolume is RW before descending
		val isSubvol = try {
			NativeBtrfsOps.getInodeNumber(dir) == BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID
		} catch (_: Exception) {
			false
		}
		if (isSubvol) {
			try {
				if (NativeBtrfsOps.isReadOnlySubvol(dir)) {
					NativeBtrfsOps.setReadOnlySubvol(dir, false)
				}
			} catch (_: Exception) {
			}
		}
		// Ensure owner rwx on directories (e.g. 0555 ro_datapack) so non-root CI runners can unlink children
		try {
			val view = Files.getFileAttributeView(dir, java.nio.file.attribute.PosixFileAttributeView::class.java)
			if (view != null) {
				val perms = HashSet(view.readAttributes().permissions())
				if (perms.add(java.nio.file.attribute.PosixFilePermission.OWNER_READ) or
					perms.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE) or
					perms.add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)
				) {
					view.setPermissions(perms)
				}
			}
		} catch (_: Exception) {
		}
		Files.list(dir).use { stream ->
			for (child in stream) {
				recursivelyCleanSubvolumesAndDirs(child)
			}
		}
		if (isSubvol) {
			try {
				NativeBtrfsOps.destroySubvolume(dir.parent, dir.fileName.toString())
				return
			} catch (_: Exception) {
				// Fallback to rmdir on empty subvolume
			}
		}
		NativeBtrfsOps.rmdir(dir)
	}

	@Test
	fun `preflight validates valid inline subvolume and rejects plain dir nested subvol and inner snapshotDir`() {
		val snapRoot = testRoot.resolve("snapshots")

		// 1. Plain directory world/ -> must be rejected
		val plainWorld = testRoot.resolve("plain_world")
		Files.createDirectory(plainWorld)
		assertThrows(PreflightFailedException::class.java) {
			PreflightChecker.validate(plainWorld, snapRoot, "plain_world", NativeBtrfsOps)
		}

		// 2. Real inline Btrfs subvolume world/ -> passes preflight!
		NativeBtrfsOps.createSubvolume(testRoot, "world")
		val worldDir = testRoot.resolve("world")
		Files.writeString(worldDir.resolve("level.dat"), "dummy-level")

		val report = PreflightChecker.validate(worldDir, snapRoot, "world", NativeBtrfsOps)
		assertEquals(BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID, NativeBtrfsOps.getInodeNumber(report.worldDir))
		assertNotNull(report.fsInfo.fsid)
		assertNotNull(report.worldSubvolInfo.uuid)

		// 3. Snapshot dir inside world/ -> must be rejected
		assertThrows(PreflightFailedException::class.java) {
			PreflightChecker.validate(worldDir, worldDir.resolve("inner_snaps"), "world", NativeBtrfsOps)
		}

		// 4. Nested subvolume inside world/ -> must be rejected
		NativeBtrfsOps.createSubvolume(worldDir, "DIM-1")
		assertThrows(PreflightFailedException::class.java) {
			PreflightChecker.validate(worldDir, snapRoot, "world", NativeBtrfsOps)
		}
	}

	@Test
	fun `end-to-end RO snapshot creation atomic latest symlink symlink-safe deletion and real RENAME_EXCHANGE restore`() {
		NativeBtrfsOps.createSubvolume(testRoot, "world")
		val worldDir = testRoot.resolve("world")
		val snapRoot = testRoot.resolve("snapshots")

		// External canary file referenced by a symlink inside world/ — MUST survive fallback recursive unlink!
		val externalCanary = testRoot.resolve("external_canary.txt")
		Files.writeString(externalCanary, "DO_NOT_DELETE_ME")

		Files.createDirectories(worldDir.resolve("region"))
		Files.writeString(worldDir.resolve("region/r.0.0.mca"), "WORLD_STATE_V1")
		Files.createSymbolicLink(worldDir.resolve("external_link"), externalCanary)
		// Read-only 0555 inner directory inside world/ — verifies fallback unlinkat chmod-retry reclaim
		val roInnerDir = worldDir.resolve("ro_datapack")
		Files.createDirectories(roInnerDir)
		Files.writeString(roInnerDir.resolve("pack.mcmeta"), "{}")
		Files.setPosixFilePermissions(roInnerDir, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"))

		val preflight = PreflightChecker.validate(worldDir, snapRoot, "world", NativeBtrfsOps)
		val repo = SnapshotRepository(preflight.levelSnapDir, NativeBtrfsOps)
		val config = ModConfig(
			storage = StorageConfig(warnFreeSpaceGiB = 0.0, minFreeSpaceGiB = 0.0, minMetadataHeadroomMiB = 0L),
			worker = WorkerConfig(unlinkBatchSize = 4, shutdownDrainTimeoutSeconds = 30),
		)

		val directQuiescer = object : WorldQuiescer {
			override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps): QuiesceSnapshotTimings {
				val t0 = System.nanoTime()
				ops.createSnapshot(sourceWorld, destStagingDir, destName, readOnly = true)
				val dt = (System.nanoTime() - t0) / 1_000_000L
				return QuiesceSnapshotTimings(saveDurationMs = 1L, ioctlDurationMs = dt)
			}
		}

		val alertInitiator = UUID.randomUUID()
		val coordinator = SnapshotCoordinator(
			worldDir = preflight.worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = config,
			repo = repo,
			ops = NativeBtrfsOps,
			quiescer = directQuiescer,
			initialAlert = RestoreFailureAlert(99L, alertInitiator, "InitMod", 1000L, "test"),
		)
		coordinator.initializeOnStartup()

		// Verify one-time session alert delivery per eligible user
		assertNotNull(coordinator.consumeAlertForJoiningPlayer(alertInitiator, hasAlertPermission = false))
		assertNull(coordinator.consumeAlertForJoiningPlayer(alertInitiator, hasAlertPermission = false))
		val adminUuid = UUID.randomUUID()
		assertNotNull(coordinator.consumeAlertForJoiningPlayer(adminUuid, hasAlertPermission = true))
		assertNull(coordinator.consumeAlertForJoiningPlayer(UUID.randomUUID(), hasAlertPermission = false))
		assertTrue(coordinator.dismissAlert())
		assertNull(coordinator.consumeAlertForJoiningPlayer(UUID.randomUUID(), hasAlertPermission = true))

		// Verify real BTRFS_IOC_SPACE_INFO query succeeds
		val spaceReport = NativeBtrfsOps.querySpaceReport(preflight.levelSnapDir)
		assertTrue(spaceReport.totalBytes > 0L)
		assertTrue(spaceReport.groups.isNotEmpty(), "Expected BTRFS_IOC_SPACE_INFO to return block groups")

		// 1. Create snapshot #1 (V1)
		val c1 = createSync(coordinator, pinned = false, note = "v1")
		assertEquals(1L, c1.meta.id)
		val snap1Subvol = repo.entriesDir.resolve(c1.meta.dirName).resolve("subvol")
		assertTrue(NativeBtrfsOps.isReadOnlySubvol(snap1Subvol), "Committed snapshot must be RO at rest")
		assertEquals(Path.of("entries", c1.meta.dirName, "subvol"), Files.readSymbolicLink(repo.latestLink))

		// 2. Mutate world to V2 and create snapshot #2 (V2)
		Files.writeString(worldDir.resolve("region/r.0.0.mca"), "WORLD_STATE_V2")
		val c2 = createSync(coordinator, pinned = false, note = "v2")
		assertEquals(2L, c2.meta.id)
		assertEquals(Path.of("entries", c2.meta.dirName, "subvol"), Files.readSymbolicLink(repo.latestLink))

		// 3. Delete snapshot #2 -> latest atomically repoints back to #1, and external canary MUST survive unlink!
		val del2 = deleteSync(coordinator, 2L)
		assertInstanceOf(DeleteOutcome.Success::class.java, del2)
		assertEquals(Path.of("entries", c1.meta.dirName, "subvol"), Files.readSymbolicLink(repo.latestLink))

		// Wait while RUNNING for Phase B physical reclaim to finish, then drain worker cleanly
		waitForTrashEmpty(repo.trashDir)
		coordinator.shutdownAndDrain(0)
		assertTrue(Files.exists(externalCanary), "Symlink escape guard failed: external canary was deleted!")
		assertEquals("DO_NOT_DELETE_ME", Files.readString(externalCanary))
		assertTrue(Files.list(repo.trashDir).use { it.count() } == 0L, "Expected .trash/ to be completely reclaimed")

		// 4. Real atomic RENAME_EXCHANGE restore from V2 back to snapshot #1 (V1)
		val preRestoreId = repo.allocateNextId()
		val preRestoreDir = SnapshotRepository.formatEnvelopeDirName(preRestoreId, java.time.Instant.now(), SnapshotTrigger.PRE_RESTORE)
		repo.writeRestoreJournal(
			RestoreJournal(
				phase = RestorePhase.STAGED,
				targetId = 1L,
				targetDirName = c1.meta.dirName,
				targetSubvolUuid = c1.meta.subvolUuid,
				preRestoreId = preRestoreId,
				preRestoreDirName = preRestoreDir,
				originalWorldUuid = null,
				newWorldUuid = null,
				initiatorUuid = null,
				initiatorName = "TestAdmin",
				requestedAtEpochMs = System.currentTimeMillis(),
			)
		)

		val restoreRes = RestoreEngine.executeIfPending(preflight.worldDir, "world", "26.3", config, repo, NativeBtrfsOps) { null }
		val restored = assertInstanceOf(EarlyBootRestoreResult.Restored::class.java, restoreRes)
		assertEquals(1L, restored.targetId)
		assertEquals(preRestoreId, restored.preRestoreId)

		// Restored world/ now has V1 and is RW; pre-restore snapshot has V2 and is RO; original #1 is intact & RO!
		assertEquals("WORLD_STATE_V1", Files.readString(worldDir.resolve("region/r.0.0.mca")))
		assertFalse(NativeBtrfsOps.isReadOnlySubvol(worldDir), "Restored world/ must be writable")
		val preRestoreSubvol = repo.entriesDir.resolve(preRestoreDir).resolve("subvol")
		assertEquals("WORLD_STATE_V2", Files.readString(preRestoreSubvol.resolve("region/r.0.0.mca")))
		assertTrue(NativeBtrfsOps.isReadOnlySubvol(preRestoreSubvol), "Archived PRE_RESTORE snapshot must be RO")
		assertTrue(NativeBtrfsOps.isReadOnlySubvol(snap1Subvol), "Original snapshot #1 must remain untouched & RO")
		// After restore, `latest` points to the restored target (#1), not the displaced PRE_RESTORE backup,
		// and remains pointed at #1 across startup sweep!
		assertEquals(Path.of("entries", c1.meta.dirName, "subvol"), Files.readSymbolicLink(repo.latestLink))
		repo.sweepOnStartup()
		assertEquals(Path.of("entries", c1.meta.dirName, "subvol"), Files.readSymbolicLink(repo.latestLink))
	}

	@Test
	fun `startup sweep cleans interrupted staging dirs tmp files and reconciles monotonic IDs and latest symlink`() {
		NativeBtrfsOps.createSubvolume(testRoot, "world")
		val worldDir = testRoot.resolve("world")
		Files.writeString(worldDir.resolve("level.dat"), "data")

		val preflight = PreflightChecker.validate(worldDir, testRoot.resolve("snapshots"), "world", NativeBtrfsOps)
		val repo = SnapshotRepository(preflight.levelSnapDir, NativeBtrfsOps)
		repo.ensureLayout()

		// Simulate an interrupted CREATE left in .staging/ and orphan .tmp files
		val crashedStaging = repo.createStagingEnvelopeDir("000010_20261125-100000_auto")
		NativeBtrfsOps.createSnapshot(worldDir, crashedStaging, SnapshotRepository.SUBVOL_DIR_NAME, readOnly = true)
		Files.writeString(repo.stateDir.resolve("id-counter.json.tmp"), "{corrupt")
		Files.createSymbolicLink(repo.latestLink, Path.of("entries/000099_missing/subvol"))

		val sweep = repo.sweepOnStartup()
		assertEquals(0, sweep.committedEntries.size)
		assertEquals(1, sweep.pendingTrashDirs.size)
		assertEquals(11L, sweep.nextId, "Next ID must exceed interrupted staging prefix ID 10")
		assertFalse(Files.exists(repo.latestLink, LinkOption.NOFOLLOW_LINKS), "Dangling latest symlink must be removed when entries is empty")
		assertFalse(Files.exists(repo.stateDir.resolve("id-counter.json.tmp")))

		// Reclaim swept trash envelope cleanly
		repo.reclaimTrashEnvelopePhaseB(sweep.pendingTrashDirs.first(), batchSize = 16, shouldYield = { false }, onYield = {})
		assertEquals(0L, Files.list(repo.trashDir).use { it.count() })
	}

	@Test
	fun `batch trash unlink yields inline when a concurrent CREATE arrives`() {
		NativeBtrfsOps.createSubvolume(testRoot, "world")
		val worldDir = testRoot.resolve("world")
		Files.createDirectories(worldDir.resolve("many"))
		for (i in 0 until 60) {
			Files.writeString(worldDir.resolve("many/file_$i.dat"), "payload-$i")
		}

		val preflight = PreflightChecker.validate(worldDir, testRoot.resolve("snapshots"), "world", NativeBtrfsOps)
		val repo = SnapshotRepository(preflight.levelSnapDir, NativeBtrfsOps)
		val config = ModConfig(
			schedule = ScheduleConfig(snapshotOnShutdown = false),
			storage = StorageConfig(warnFreeSpaceGiB = 0.0, minFreeSpaceGiB = 0.0, minMetadataHeadroomMiB = 0L),
			worker = WorkerConfig(unlinkBatchSize = 5, shutdownDrainTimeoutSeconds = 30),
		)

		val quiescer = object : WorldQuiescer {
			override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps): QuiesceSnapshotTimings {
				ops.createSnapshot(sourceWorld, destStagingDir, destName, readOnly = true)
				return QuiesceSnapshotTimings(1L, 1L)
			}
		}

		val coordinator = SnapshotCoordinator(
			worldDir = preflight.worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = config,
			repo = repo,
			ops = NativeBtrfsOps,
			quiescer = quiescer,
		)
		coordinator.initializeOnStartup()

		val s1 = createSync(coordinator, pinned = false, note = "big")
		assertInstanceOf(DeleteOutcome.Success::class.java, deleteSync(coordinator, s1.meta.id))

		// Immediately submit CREATE while Phase B trash reclaim is running in small batches of 5
		val s2 = createSync(coordinator, pinned = true, note = "while-trashing")
		assertEquals(2L, s2.meta.id)
		assertTrue(s2.meta.pinned)

		// Also verify PIN/UNPIN yields inline cleanly while trashing
		val unpinLatch = CountDownLatch(1)
		val unpinRef = AtomicReference<org.lolicode.mcbtrfs.core.PinOutcome>()
		coordinator.submitSetPinned(s2.meta.id, false) {
			unpinRef.set(it)
			unpinLatch.countDown()
		}
		assertTrue(unpinLatch.await(15, TimeUnit.SECONDS))
		assertInstanceOf(org.lolicode.mcbtrfs.core.PinOutcome.Updated::class.java, unpinRef.get())

		waitForTrashEmpty(repo.trashDir)
		coordinator.shutdownAndDrain(0)
		assertEquals(0L, Files.list(repo.trashDir).use { it.count() })
		assertEquals(Path.of("entries", s2.meta.dirName, "subvol"), Files.readSymbolicLink(repo.latestLink))
	}

	private fun waitForTrashEmpty(trashDir: Path) {
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
		while (System.nanoTime() < deadline) {
			if (Files.list(trashDir).use { it.count() } == 0L) return
			Thread.sleep(25)
		}
	}

	@Test
	fun `fast path BTRFS_IOC_SNAP_DESTROY_V2 succeeds directly when BTRFS_EXPECT_FAST_DELETE is set`() {
		assumeTrue(
			System.getenv("BTRFS_EXPECT_FAST_DELETE") == "1",
			"Skipping direct SNAP_DESTROY_V2 assertion (set BTRFS_EXPECT_FAST_DELETE=1 on user_subvol_rm_allowed mounts)",
		)
		NativeBtrfsOps.createSubvolume(testRoot, "src")
		Files.writeString(testRoot.resolve("src/file.txt"), "fast-delete-test")
		NativeBtrfsOps.createSnapshot(testRoot.resolve("src"), testRoot, "snap_ro", readOnly = true)
		val snapDir = testRoot.resolve("snap_ro")
		assertTrue(NativeBtrfsOps.isReadOnlySubvol(snapDir))

		NativeBtrfsOps.setReadOnlySubvol(snapDir, false)
		NativeBtrfsOps.destroySubvolume(testRoot, "snap_ro")
		assertFalse(Files.exists(snapDir, LinkOption.NOFOLLOW_LINKS), "Expected BTRFS_IOC_SNAP_DESTROY_V2 to delete subvolume directly")
	}

	@Test
	fun `SpaceMonitor reports HEALTHY on 2-device RAID1 past 50 percent allocation when BTRFS_EXPECT_RAID1_HEALTHY is set`() {
		assumeTrue(
			System.getenv("BTRFS_EXPECT_RAID1_HEALTHY") == "1",
			"Skipping live 2-device RAID1 SpaceMonitor assertion (set BTRFS_EXPECT_RAID1_HEALTHY=1 on RAID1 mount)",
		)
		val eval = org.lolicode.mcbtrfs.core.SpaceMonitor.evaluate(
			testRoot,
			StorageConfig(warnFreeSpaceGiB = 0.0, minFreeSpaceGiB = 0.0, minMetadataHeadroomMiB = 512L),
			NativeBtrfsOps,
		)
		assertEquals(
			org.lolicode.mcbtrfs.core.SpaceStatus.HEALTHY,
			eval.status,
			"Expected HEALTHY on >55% allocated 2-device RAID1 with >1 GiB unallocated, got ${eval.status}: ${eval.technicalReason}",
		)
	}

	private fun createSync(coordinator: SnapshotCoordinator, pinned: Boolean, note: String): CreateOutcome.Success {
		val latch = CountDownLatch(1)
		val ref = AtomicReference<CreateOutcome>()
		coordinator.submitCreate(
			trigger = SnapshotTrigger.MANUAL,
			pinned = pinned,
			note = note,
			initiatorUuid = null,
			initiatorName = "Test",
			onlinePlayersSupplier = { 1 },
		) { outcome ->
			ref.set(outcome)
			latch.countDown()
		}
		assertTrue(latch.await(15, TimeUnit.SECONDS), "Timed out waiting for createSnapshot")
		return assertInstanceOf(CreateOutcome.Success::class.java, ref.get())
	}

	private fun deleteSync(coordinator: SnapshotCoordinator, id: Long): DeleteOutcome {
		val latch = CountDownLatch(1)
		val ref = AtomicReference<DeleteOutcome>()
		coordinator.submitDelete(id) { outcome ->
			ref.set(outcome)
			latch.countDown()
		}
		assertTrue(latch.await(15, TimeUnit.SECONDS), "Timed out waiting for deleteSnapshot")
		return ref.get()
	}
}
