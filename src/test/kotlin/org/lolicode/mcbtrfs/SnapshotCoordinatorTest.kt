package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.GfsRetentionRule
import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.config.RestoreConfig
import org.lolicode.mcbtrfs.config.RetentionConfig
import org.lolicode.mcbtrfs.config.ScheduleConfig
import org.lolicode.mcbtrfs.config.StorageConfig
import org.lolicode.mcbtrfs.config.WorkerConfig
import org.lolicode.mcbtrfs.core.CreateOutcome
import org.lolicode.mcbtrfs.core.DeleteOutcome
import org.lolicode.mcbtrfs.core.NoteOutcome
import org.lolicode.mcbtrfs.core.PruneOutcome
import org.lolicode.mcbtrfs.core.QuiesceSnapshotTimings
import org.lolicode.mcbtrfs.core.RestoreCancelOutcome
import org.lolicode.mcbtrfs.core.RestoreConfirmOutcome
import org.lolicode.mcbtrfs.core.RestoreShutdownController
import org.lolicode.mcbtrfs.core.RestoreStageOutcome
import org.lolicode.mcbtrfs.core.SnapshotCoordinator
import org.lolicode.mcbtrfs.core.SpaceEvaluation
import org.lolicode.mcbtrfs.core.SpaceStatus
import org.lolicode.mcbtrfs.core.WorkerState
import org.lolicode.mcbtrfs.core.WorldQuiescer
import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.FsInfo
import org.lolicode.mcbtrfs.nativefs.SpaceReport
import org.lolicode.mcbtrfs.nativefs.SubvolInfo
import org.lolicode.mcbtrfs.nativefs.UnlinkHelper
import org.lolicode.mcbtrfs.storage.RestoreJournal
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SnapshotCoordinatorTest {
	@AfterEach
	fun resetController() {
		RestoreShutdownController.reset()
	}

	private class StubBtrfsOps(
		var spaceReport: SpaceReport = SpaceReport(100L shl 30, 200L shl 30, emptyList()),
		var onFsyncDirectory: ((Path) -> Unit)? = null,
	) : BtrfsOps {
		private val fsid = UUID.randomUUID()
		val snapshotsCreated = AtomicInteger(0)
		val spaceQueries = AtomicInteger(0)

		override fun isBtrfs(path: Path) = true
		override fun getFsInfo(dir: Path) = FsInfo(fsid, 1L, 16384, 4096)
		override fun getSubvolInfo(subvolDir: Path) =
			SubvolInfo(257L, subvolDir.fileName.toString(), 5L, 256L, 1L, 0L, UUID.randomUUID(), null, null)

		override fun getInodeNumber(path: Path) = BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID
		override fun getInodeFlags(path: Path) = 0
		override fun isReadOnlySubvol(subvolDir: Path) = false
		override fun setReadOnlySubvol(subvolDir: Path, readOnly: Boolean) {}
		override fun createSubvolume(parentDir: Path, name: String) {
			Files.createDirectories(parentDir.resolve(name))
		}

		override fun createSnapshot(sourceSubvol: Path, destParentDir: Path, destName: String, readOnly: Boolean) {
			snapshotsCreated.incrementAndGet()
			Files.createDirectories(destParentDir.resolve(destName))
		}

		override fun destroySubvolume(parentDir: Path, subvolName: String) {
			UnlinkHelper.deleteDirectoryContentsSafely(parentDir.resolve(subvolName), 64, { false }, {})
			Files.deleteIfExists(parentDir.resolve(subvolName))
		}

		override fun querySpaceReport(path: Path): SpaceReport {
			spaceQueries.incrementAndGet()
			return spaceReport
		}
		override fun fsyncDirectory(dir: Path) {
			onFsyncDirectory?.invoke(dir)
		}

		override fun renameReplace(oldPath: Path, newPath: Path) {
			Files.move(oldPath, newPath, StandardCopyOption.REPLACE_EXISTING)
		}

		override fun renameExchange(pathA: Path, pathB: Path) {}
		override fun rmdir(dir: Path) {
			Files.deleteIfExists(dir)
		}

		override fun listMountRoots(): Set<Path> = emptySet()
		override fun deleteDirectoryContentsSafely(rootDir: Path, batchSize: Int, shouldYield: () -> Boolean, onYield: () -> Unit) {
			UnlinkHelper.deleteDirectoryContentsSafely(rootDir, batchSize, shouldYield, onYield)
		}
	}

	@Test
	fun `onServerStopping cancels blocked WorldQuiescer immediately instead of hanging 60s and onServerStopped takes clean shutdown snapshot`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		val enteredQuiescer = CountDownLatch(1)
		val cancelled = AtomicBoolean(false)
		val releaseLatch = CountDownLatch(1)
		val blockingQuiescer = object : WorldQuiescer {
			override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps): QuiesceSnapshotTimings {
				enteredQuiescer.countDown()
				releaseLatch.await(15, TimeUnit.SECONDS)
				if (cancelled.get()) {
					throw CancellationException("server stopping")
				}
				ops.createSnapshot(sourceWorld, destStagingDir, destName, readOnly = true)
				return QuiesceSnapshotTimings(1L, 1L)
			}

			override fun cancelForShutdown() {
				cancelled.set(true)
				releaseLatch.countDown()
			}
		}

		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false, snapshotOnShutdown = true),
				worker = WorkerConfig(shutdownDrainTimeoutSeconds = 60),
			),
			repo = repo,
			ops = ops,
			quiescer = blockingQuiescer,
		)
		coord.initializeOnStartup()

		val createOutcomeRef = AtomicReference<CreateOutcome>()
		val createDone = CountDownLatch(1)
		coord.submitCreate(
			trigger = SnapshotTrigger.MANUAL,
			pinned = false,
			note = "in-flight",
			initiatorUuid = null,
			initiatorName = "Test",
			onlinePlayersSupplier = { 0 },
		) { outcome ->
			createOutcomeRef.set(outcome)
			createDone.countDown()
		}

		assertTrue(enteredQuiescer.await(5, TimeUnit.SECONDS), "Worker did not enter quiescer")

		val t0 = System.nanoTime()
		coord.onServerStopping()
		val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
		assertTrue(elapsedMs < 3000L, "onServerStopping hung for ${elapsedMs}ms instead of cancelling quiescer immediately!")
		assertTrue(createDone.await(5, TimeUnit.SECONDS))
		assertEquals(CreateOutcome.Stopping, createOutcomeRef.get())

		// Phase 2 (SERVER_STOPPED) runs closed-world shutdown snapshot AFTER worker has terminated
		coord.onServerStopped()
		assertEquals(1, ops.snapshotsCreated.get(), "Expected exactly 1 closed-world shutdown snapshot")
		val committed = repo.sweepOnStartup().committedEntries
		assertEquals(1, committed.size)
		assertEquals(SnapshotTrigger.SHUTDOWN, committed.first().trigger)
	}

	@Test
	fun `onServerStopped skips shutdown snapshot when the server crashed`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(schedule = ScheduleConfig(enabled = false, snapshotOnShutdown = true)),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
		)
		coord.initializeOnStartup()
		RestoreShutdownController.markServerCrashed()

		coord.onServerStopping()
		coord.onServerStopped()
		assertEquals(0, ops.snapshotsCreated.get(), "Shutdown snapshot must be skipped after a server crash")
	}

	@Test
	fun `confirmRestore enforces same initiator uses unique staging name and external stop preserves journal without arming exit code`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T00:00:00Z"))

		val mono = AtomicLong(1_000_000L)
		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false),
				restore = RestoreConfig(countdownSeconds = 10, confirmationTimeoutSeconds = 30, restartExitCode = 42),
			),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
			clock = Clock.fixed(Instant.parse("2026-11-26T01:00:00Z"), ZoneOffset.UTC),
			nanoClock = { mono.get() },
		)
		coord.initializeOnStartup()

		val alice = UUID.randomUUID()
		val bob = UUID.randomUUID()

		// Alice requests restore -> Bob cannot confirm, wrong targetId is rejected, and Bob can cancel
		assertInstanceOf(RestoreStageOutcome.Prompted::class.java, coord.requestRestore(1L, alice, "Alice"))
		val already = assertInstanceOf(RestoreStageOutcome.AlreadyPending::class.java, coord.requestRestore(1L, bob, "Bob"))
		assertEquals(1L, already.pendingTargetId)
		assertEquals(alice, already.initiatorUuid)
		assertEquals("Alice", already.initiatorName)
		val mismatch = assertInstanceOf(
			RestoreConfirmOutcome.TargetMismatch::class.java,
			coord.confirmRestore(99L, alice, { _, _ -> }, {}),
		)
		assertEquals(1L, mismatch.expectedTargetId)
		val wrong = assertInstanceOf(
			RestoreConfirmOutcome.WrongInitiator::class.java,
			coord.confirmRestore(1L, bob, { _, _ -> }, {}),
		)
		assertEquals("Alice", wrong.expectedInitiatorName)
		assertInstanceOf(RestoreCancelOutcome.Cancelled::class.java, coord.cancelRestore())

		// Alice re-requests and confirms -> journal is written immediately with unique stagingSubvolName
		assertInstanceOf(RestoreStageOutcome.Prompted::class.java, coord.requestRestore(1L, alice, "Alice"))
		assertInstanceOf(
			RestoreConfirmOutcome.Confirmed::class.java,
			coord.confirmRestore(1L, alice, { _, _ -> }, {}),
		)
		val writtenJournal = repo.readRestoreJournal()
		assertNotNull(writtenJournal)
		assertEquals(RestoreJournal.stagingSubvolNameFor(writtenJournal!!.preRestoreId), writtenJournal.stagingSubvolName)

		// External SIGTERM / manual /stop arrives mid-countdown (countdown never reached 0)
		coord.onServerStopping()
		coord.onServerStopped()
		assertTrue(Files.exists(repo.restoreJournalFile), "External stop during countdown should keep restore-journal.json staged")
		assertFalse(RestoreShutdownController.isRestoreExitArmed(), "External stop during countdown MUST NOT arm restartExitCode")
	}

	@Test
	fun `cancelRestore keeps restore target protected if deleting restore-journal fails`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T00:00:00Z"))

		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false),
				restore = RestoreConfig(countdownSeconds = 10, confirmationTimeoutSeconds = 30),
			),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
		)
		try {
			coord.initializeOnStartup()
			assertInstanceOf(RestoreStageOutcome.Prompted::class.java, coord.requestRestore(1L, null, "Console"))
			assertInstanceOf(RestoreConfirmOutcome.Confirmed::class.java, coord.confirmRestore(1L, null, { _, _ -> }, {}))

			// Simulate deleteRestoreJournal failure by turning restore-journal.json into a non-empty directory
			// (Files.deleteIfExists throws DirectoryNotEmptyException even when running as root in a container!)
			Files.delete(repo.restoreJournalFile)
			Files.createDirectory(repo.restoreJournalFile)
			Files.writeString(repo.restoreJournalFile.resolve("blocker"), "x")

			val cancelOutcome = coord.cancelRestore()
			assertInstanceOf(RestoreCancelOutcome.Failed::class.java, cancelOutcome)
			assertEquals(WorkerState.DRAINING_RESTORE, coord.catalogView.workerState)

			// Clean up test blocker so deletion succeeds on retry
			Files.delete(repo.restoreJournalFile.resolve("blocker"))
			Files.delete(repo.restoreJournalFile)
			assertInstanceOf(RestoreCancelOutcome.Cancelled::class.java, coord.cancelRestore())
			assertEquals(WorkerState.IDLE, coord.catalogView.workerState)
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `countdown reaching zero arms RestoreShutdownController in onServerStopped`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T00:00:00Z"))

		val mono = AtomicLong(1_000_000L)
		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false),
				restore = RestoreConfig(countdownSeconds = 1, confirmationTimeoutSeconds = 30, restartExitCode = 42),
			),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
			clock = Clock.fixed(Instant.parse("2026-11-26T01:00:00Z"), ZoneOffset.UTC),
			nanoClock = { mono.get() },
		)
		coord.initializeOnStartup()
		coord.requestRestore(1L, null, "Console")
		val halted = AtomicBoolean(false)
		assertInstanceOf(RestoreConfirmOutcome.Confirmed::class.java, coord.confirmRestore(1L, null, { _, _ -> }, { halted.set(true) }))

		coord.tickServer(0) // broadcasts 1
		mono.addAndGet(TimeUnit.SECONDS.toNanos(1))
		coord.tickServer(0) // triggers halt
		assertTrue(halted.get())

		coord.onServerStopping()
		assertFalse(RestoreShutdownController.isRestoreExitArmed(), "Must not arm in SERVER_STOPPING before stopServer saves")
		coord.onServerStopped()
		assertTrue(RestoreShutdownController.isRestoreExitArmed(), "Must arm in late SERVER_STOPPED after clean countdown halt")
	}

	@Test
	fun `active prune re-checks restore target and cancelRestore never clobbers active WorkerOp`(@TempDir tmp: Path) {
		val firstTrashEntered = CountDownLatch(1)
		val allowPruneContinue = CountDownLatch(1)
		val ops = StubBtrfsOps()

		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		// Seed 3 SCHEDULED snapshots; policy keeps only keepLast=1 (#3), so prune wants to delete #1 and #2
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.SCHEDULED, Instant.parse("2026-11-20T00:00:00Z"))
		seedCommittedSnapshot(repo, 2L, SnapshotTrigger.SCHEDULED, Instant.parse("2026-11-21T00:00:00Z"))
		seedCommittedSnapshot(repo, 3L, SnapshotTrigger.SCHEDULED, Instant.parse("2026-11-22T00:00:00Z"))

		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false),
				retention = RetentionConfig(
					dailyPruneTime = null,
					auto = GfsRetentionRule(unlimited = false, keepLast = 1, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
				),
				restore = RestoreConfig(countdownSeconds = 10),
			),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
		)
		try {
			coord.initializeOnStartup()
			ops.onFsyncDirectory = { dir ->
				if (dir.fileName?.toString() == ".trash" && firstTrashEntered.count > 0) {
					firstTrashEntered.countDown()
					allowPruneContinue.await(10, TimeUnit.SECONDS)
				}
			}

			val pruneDone = CountDownLatch(1)
			val pruneOutcome = AtomicReference<PruneOutcome>()
			coord.submitManualPrune {
				pruneOutcome.set(it)
				pruneDone.countDown()
			}

			// Wait until prune has started moving snapshot #1 (first candidate) into .trash/
			assertTrue(firstTrashEntered.await(5, TimeUnit.SECONDS))

			// While prune is paused mid-loop, confirm restore to #2 (the next candidate in toPrune)
			assertInstanceOf(RestoreStageOutcome.Prompted::class.java, coord.requestRestore(2L, null, "Admin"))
			assertInstanceOf(RestoreConfirmOutcome.Confirmed::class.java, coord.confirmRestore(2L, null, { _, _ -> }, {}))

			// Cancel restore WHILE worker is still inside prune -> workerState must reflect PRUNING (not IDLE)
			assertInstanceOf(RestoreCancelOutcome.Cancelled::class.java, coord.cancelRestore())
			assertEquals(WorkerState.PRUNING, coord.catalogView.workerState)

			// A concurrent delete while PRUNING is still active MUST fail-fast as Busy
			val delLatch = CountDownLatch(1)
			val delOutcome = AtomicReference<DeleteOutcome>()
			coord.submitDelete(3L) {
				delOutcome.set(it)
				delLatch.countDown()
			}
			assertTrue(delLatch.await(5, TimeUnit.SECONDS))
			assertEquals(DeleteOutcome.Busy, delOutcome.get())

			// Re-confirm restore to #2 before releasing prune so prune MUST abort before trashing #2
			assertInstanceOf(RestoreStageOutcome.Prompted::class.java, coord.requestRestore(2L, null, "Admin"))
			assertInstanceOf(RestoreConfirmOutcome.Confirmed::class.java, coord.confirmRestore(2L, null, { _, _ -> }, {}))

			allowPruneContinue.countDown()
			assertTrue(pruneDone.await(5, TimeUnit.SECONDS))
			val res = assertInstanceOf(PruneOutcome.Success::class.java, pruneOutcome.get())
			assertFalse(res.removedIds.contains(2L), "Active prune MUST NEVER trash confirmed restore target #2!")
			assertNotNull(coord.catalogView.entriesById[2L], "Snapshot #2 must still be present in catalog")
		} finally {
			allowPruneContinue.countDown()
			coord.onServerStopping()
		}
	}

	@Test
	fun `startup low-space fires immediate alert and notifies joining admins once while sanitizeNote strips section and control chars`(@TempDir tmp: Path) {
		val giB = 1024L * 1024L * 1024L
		val ops = StubBtrfsOps(spaceReport = SpaceReport(usableBytes = 2L * giB, totalBytes = 100L * giB, groups = emptyList()))
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		val alertReceived = AtomicReference<SpaceEvaluation>()
		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false),
				storage = StorageConfig(warnFreeSpaceGiB = 10.0, minFreeSpaceGiB = 5.0),
			),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
		)
		coord.onSpaceStatusAlert = { alertReceived.set(it) }
		try {
			coord.initializeOnStartup()
			assertNotNull(alertReceived.get(), "Expected immediate low-space alert on startup")
			assertEquals(SpaceStatus.CRITICAL, alertReceived.get().status)

			val adminUuid = UUID.randomUUID()
			val normalUuid = UUID.randomUUID()
			assertNull(coord.consumeCriticalSpaceAlertForJoiningAdmin(normalUuid, hasAlertPermission = false))
			assertEquals(SpaceStatus.CRITICAL, coord.consumeCriticalSpaceAlertForJoiningAdmin(adminUuid, hasAlertPermission = true)?.status)
			assertNull(coord.consumeCriticalSpaceAlertForJoiningAdmin(adminUuid, hasAlertPermission = true))

			// Note sanitization: strips § formatting codes, stray §, control chars, collapses CRLF, caps at 128 chars
			val dirtyNote = "§4§khello\r\n§lworld\u0000\u001B[31m§" + "a".repeat(200)
			val cleaned = SnapshotMeta.sanitizeNote(dirtyNote)
			assertEquals(128, cleaned.length)
			assertFalse(cleaned.contains('§'))
			assertFalse(cleaned.any { it.isISOControl() })
			assertTrue(cleaned.startsWith("hello world[31ma"), "Unexpected sanitized note: '$cleaned'")
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `in-flight DELETE Phase A blocks concurrent requestRestore on that ID and makes manual prune fail-fast Busy`(@TempDir tmp: Path) {
		val enteredTrashFsync = CountDownLatch(1)
		val allowDeleteFinish = CountDownLatch(1)
		val ops = StubBtrfsOps()

		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T00:00:00Z"))
		seedCommittedSnapshot(repo, 2L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T01:00:00Z"))

		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(schedule = ScheduleConfig(enabled = false)),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
		)
		try {
			coord.initializeOnStartup()
			ops.onFsyncDirectory = { dir ->
				if (dir.fileName?.toString() == ".trash" && enteredTrashFsync.count > 0) {
					enteredTrashFsync.countDown()
					allowDeleteFinish.await(10, TimeUnit.SECONDS)
				}
			}

			val delDone = CountDownLatch(1)
			val delOutcome = AtomicReference<DeleteOutcome>()
			coord.submitDelete(1L) {
				delOutcome.set(it)
				delDone.countDown()
			}
			assertTrue(enteredTrashFsync.await(5, TimeUnit.SECONDS))

			// While snapshot #1 is mid-trashEnvelopePhaseA (still in entriesList), requestRestore(1) MUST return NotFound!
			assertEquals(RestoreStageOutcome.NotFound, coord.requestRestore(1L, null, "Admin"))

			// And submitManualPrune MUST fail-fast Busy while DELETE Phase A is active!
			val pruneLatch = CountDownLatch(1)
			val pruneOutcome = AtomicReference<PruneOutcome>()
			coord.submitManualPrune {
				pruneOutcome.set(it)
				pruneLatch.countDown()
			}
			assertTrue(pruneLatch.await(5, TimeUnit.SECONDS))
			assertEquals(PruneOutcome.Busy, pruneOutcome.get())

			allowDeleteFinish.countDown()
			assertTrue(delDone.await(5, TimeUnit.SECONDS))
			assertInstanceOf(DeleteOutcome.Success::class.java, delOutcome.get())
		} finally {
			allowDeleteFinish.countDown()
			coord.onServerStopping()
		}
	}

	@Test
	fun `closed-world shutdown snapshot updates catalog and runs Phase A retention pruning when pruneAfterCreate is enabled`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		// Seed 2 existing SHUTDOWN snapshots (#1, #2); keepLast=2 -> #3 on shutdown must prune #1 into .trash/!
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.SHUTDOWN, Instant.parse("2026-11-20T00:00:00Z"))
		seedCommittedSnapshot(repo, 2L, SnapshotTrigger.SHUTDOWN, Instant.parse("2026-11-21T00:00:00Z"))

		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false, snapshotOnShutdown = true),
				retention = RetentionConfig(
					pruneAfterCreate = true,
					dailyPruneTime = null,
					auto = GfsRetentionRule(unlimited = false, keepLast = 2, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
				),
			),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
			clock = Clock.fixed(Instant.parse("2026-11-22T00:00:00Z"), ZoneOffset.UTC),
		)
		coord.initializeOnStartup()
		coord.onServerStopping()
		coord.onServerStopped()

		assertEquals(setOf(2L, 3L), coord.catalogView.entriesById.keys)
		assertEquals(1, coord.catalogView.pendingTrashCount)
		val nextBootSweep = repo.sweepOnStartup()
		assertEquals(listOf(3L, 2L), nextBootSweep.committedEntries.map { it.id })
		assertEquals(1, nextBootSweep.pendingTrashDirs.size)
	}

	@Test
	fun `submitSetNote updates clears sanitizes and persists note with previousNote tracking`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T00:00:00Z"))

		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(schedule = ScheduleConfig(enabled = false)),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
		)
		try {
			coord.initializeOnStartup()

			// 1. Set initial note (with legacy section codes & whitespace stripped)
			val setRef = AtomicReference<NoteOutcome>()
			val setLatch = CountDownLatch(1)
			coord.submitSetNote(1L, "  \u00A7cbefore dragon\nfight  ") {
				setRef.set(it)
				setLatch.countDown()
			}
			assertTrue(setLatch.await(5, TimeUnit.SECONDS))
			val updated1 = assertInstanceOf(NoteOutcome.Updated::class.java, setRef.get())
			assertEquals("", updated1.previousNote)
			assertEquals("before dragon fight", updated1.meta.note)
			assertEquals("before dragon fight", coord.catalogView.entriesById[1L]?.note)

			// 2. Setting identical note returns Unchanged
			val sameRef = AtomicReference<NoteOutcome>()
			val sameLatch = CountDownLatch(1)
			coord.submitSetNote(1L, "before dragon fight") {
				sameRef.set(it)
				sameLatch.countDown()
			}
			assertTrue(sameLatch.await(5, TimeUnit.SECONDS))
			assertInstanceOf(NoteOutcome.Unchanged::class.java, sameRef.get())

			// 3. Clearing note returns Updated with previousNote preserved
			val clearRef = AtomicReference<NoteOutcome>()
			val clearLatch = CountDownLatch(1)
			coord.submitSetNote(1L, "") {
				clearRef.set(it)
				clearLatch.countDown()
			}
			assertTrue(clearLatch.await(5, TimeUnit.SECONDS))
			val cleared = assertInstanceOf(NoteOutcome.Updated::class.java, clearRef.get())
			assertEquals("before dragon fight", cleared.previousNote)
			assertEquals("", cleared.meta.note)
			assertEquals("", repo.sweepOnStartup().committedEntries.first().note)
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `currentPendingRestore tracks unconfirmed window expiry and confirmed countdown state`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()
		seedCommittedSnapshot(repo, 5L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T00:00:00Z"))

		val mono = AtomicLong(1_000_000_000L)
		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(
				schedule = ScheduleConfig(enabled = false),
				restore = RestoreConfig(countdownSeconds = 10, confirmationTimeoutSeconds = 30),
			),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
			nanoClock = { mono.get() },
		)
		try {
			coord.initializeOnStartup()
			assertNull(coord.currentPendingRestore())

			val alice = UUID.randomUUID()
			coord.requestRestore(5L, alice, "Alice")
			val unconfirmed = coord.currentPendingRestore()
			assertNotNull(unconfirmed)
			assertEquals(5L, unconfirmed!!.targetId)
			assertEquals(alice, unconfirmed.initiatorUuid)
			assertEquals("Alice", unconfirmed.initiatorName)
			assertFalse(unconfirmed.isConfirmedCountdown)
			assertEquals(30, unconfirmed.remainingSeconds)

			// Advance past 30s timeout -> expires cleanly
			mono.addAndGet(TimeUnit.SECONDS.toNanos(31L))
			assertNull(coord.currentPendingRestore())

			// Re-request and confirm -> transitions to confirmed countdown
			coord.requestRestore(5L, alice, "Alice")
			coord.confirmRestore(5L, alice, { _, _ -> }, {})
			val confirmed = coord.currentPendingRestore()
			assertNotNull(confirmed)
			assertTrue(confirmed!!.isConfirmedCountdown)
			assertEquals(10, confirmed.remainingSeconds)
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `refreshSpaceEvaluation uses monotonic TTL cache and catalogView tracks counts latestSnapshotId and note sanitization`(@TempDir tmp: Path) {
		val ops = StubBtrfsOps()
		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		// Seed #1 (MANUAL, with dirty hand-edited note), #2 (SCHEDULED), #3 (PRE_RESTORE), #4 (STARTUP)
		seedCommittedSnapshot(repo, 1L, SnapshotTrigger.MANUAL, Instant.parse("2026-11-26T00:00:00Z"))
		val dir1 = SnapshotRepository.formatEnvelopeDirName(1L, Instant.parse("2026-11-26T00:00:00Z"), SnapshotTrigger.MANUAL)
		val dirtyMeta = repo.readEnvelopeMeta(repo.entriesDir.resolve(dir1))!!.copy(note = "\u00A7cmanual\nedit\t", pinned = true)
		repo.writeEnvelopeMeta(repo.entriesDir.resolve(dir1), dirtyMeta)

		seedCommittedSnapshot(repo, 2L, SnapshotTrigger.SCHEDULED, Instant.parse("2026-11-26T01:00:00Z"))
		seedCommittedSnapshot(repo, 3L, SnapshotTrigger.PRE_RESTORE, Instant.parse("2026-11-26T02:00:00Z"))
		seedCommittedSnapshot(repo, 4L, SnapshotTrigger.STARTUP, Instant.parse("2026-11-26T03:00:00Z"))

		// Point latest symlink to #1 (simulating post-restore state where world was restored to #1)
		repo.updateLatestSymlinkTo(dir1)

		val mono = AtomicLong(10_000_000_000L)
		val coord = SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(schedule = ScheduleConfig(enabled = false)),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
			nanoClock = { mono.get() },
		)
		try {
			coord.initializeOnStartup()
			val view = coord.catalogView
			assertEquals(4, view.entries.size)
			assertEquals(1, view.scheduledCount)
			assertEquals(1, view.lifecycleCount)
			assertEquals(1, view.manualCount)
			assertEquals(1, view.preRestoreCount)
			assertEquals(1, view.pinnedCount)
			assertEquals(1L, view.latestSnapshotId, "latestSnapshotId must honor restored target symlink #1")
			assertEquals("manual edit", view.entriesById[1L]?.note, "readEnvelopeMeta must sanitize hand-edited notes")

			// Startup ran 1 space query; repeated refreshSpaceEvaluation() within 5s TTL must reuse cache (0 syscalls)
			assertEquals(1, ops.spaceQueries.get())
			coord.refreshSpaceEvaluation()
			mono.addAndGet(TimeUnit.SECONDS.toNanos(4L))
			coord.refreshSpaceEvaluation()
			assertEquals(1, ops.spaceQueries.get(), "Space evaluation within 5s TTL should not invoke querySpaceReport")

			// Advancing past 5s TTL triggers a fresh query while preserving immutable entries reference
			val entriesBefore = coord.catalogView.entries
			mono.addAndGet(TimeUnit.SECONDS.toNanos(2L))
			val freshHealthy = coord.refreshSpaceEvaluation()
			assertEquals(SpaceStatus.HEALTHY, freshHealthy?.status)
			assertEquals(2, ops.spaceQueries.get())
			assertTrue(entriesBefore === coord.catalogView.entries, "Light catalog publish must reuse entries list without O(N) copy")

			// Reloading config via updateConfig() must immediately invalidate the 5s TTL cache AND re-evaluate lastSpaceEval!
			// (ops.spaceReport has usableBytes = 100 GiB; raising warnFreeSpaceGiB to 150.0 flips status to WARN immediately)
			coord.updateConfig(ModConfig(schedule = ScheduleConfig(enabled = false), storage = StorageConfig(warnFreeSpaceGiB = 150.0, minFreeSpaceGiB = 5.0)))
			assertEquals(SpaceStatus.WARN, coord.catalogView.lastSpaceEval?.status, "updateConfig must re-evaluate cached report against new thresholds")
			val afterReload = coord.refreshSpaceEvaluation()
			assertEquals(SpaceStatus.WARN, afterReload?.status, "refreshSpaceEvaluation right after updateConfig must NOT return stale HEALTHY cache")
			assertEquals(3, ops.spaceQueries.get(), "updateConfig must invalidate space TTL so next refresh queries ops")

			// Surrogate pair & section-sign safety:
			// 1. "§\uD83D\uDC09" must NOT slice high surrogate '\uD83D' and leave an isolated low surrogate '\uDC09'
			assertEquals("\uD83D\uDC09", SnapshotMeta.sanitizeNote("§\uD83D\uDC09"))
			// 2. Pre-existing isolated high or low surrogates are dropped cleanly
			assertEquals("ok", SnapshotMeta.sanitizeNote("o\uD83Dk\uDC09"))
			// 3. Emoji "\uD83D\uDC09" spanning index 127..128 must not leave an unpaired high surrogate
			val emojiBoundary = "a".repeat(127) + "\uD83D\uDC09"
			val sanitizedEmoji = SnapshotMeta.sanitizeNote(emojiBoundary)
			assertEquals(127, sanitizedEmoji.length)
			assertFalse(Character.isHighSurrogate(sanitizedEmoji.last()))
		} finally {
			coord.onServerStopping()
		}
	}

	private fun seedCommittedSnapshot(repo: SnapshotRepository, id: Long, trigger: SnapshotTrigger, createdAt: Instant) {
		val dirName = SnapshotRepository.formatEnvelopeDirName(id, createdAt, trigger)
		val envDir = repo.entriesDir.resolve(dirName)
		Files.createDirectories(envDir.resolve("subvol"))
		repo.writeEnvelopeMeta(
			envDir,
			SnapshotMeta(
				id = id,
				dirName = dirName,
				createdAtEpochMs = createdAt.toEpochMilli(),
				trigger = trigger,
				pinned = false,
				note = "",
				mcVersion = "26.3",
				levelName = "world",
				subvolId = 256L + id,
				subvolUuid = UUID.randomUUID().toString(),
				parentSubvolUuid = null,
				initiatorUuid = null,
				initiatorName = "Test",
				saveDurationMs = 1L,
				ioctlDurationMs = 1L,
			),
		)
	}
}
