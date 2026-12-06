package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.config.RestoreConfig
import org.lolicode.mcbtrfs.config.RetentionConfig
import org.lolicode.mcbtrfs.config.ScheduleConfig
import org.lolicode.mcbtrfs.core.QuiesceSnapshotTimings
import org.lolicode.mcbtrfs.core.RestoreConfirmOutcome
import org.lolicode.mcbtrfs.core.RestoreStageOutcome
import org.lolicode.mcbtrfs.core.SnapshotCoordinator
import org.lolicode.mcbtrfs.core.SnapshotScheduler
import org.lolicode.mcbtrfs.core.WorldQuiescer
import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.FsInfo
import org.lolicode.mcbtrfs.nativefs.SpaceReport
import org.lolicode.mcbtrfs.nativefs.SubvolInfo
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SnapshotSchedulerTest {
	private fun minNanos(m: Long): Long = TimeUnit.MINUTES.toNanos(m)

	@Test
	fun `empty server pauses overnight while player session produces single post-session snapshot on interval`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = true, intervalMinutes = 30, pauseWhenEmpty = true),
			retention = RetentionConfig(dailyPruneTime = null),
		)

		val wall0 = ZonedDateTime.of(2026, 11, 25, 22, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val mono0 = 1_000_000_000_000L
		scheduler.onServerStarted(config, wall0, mono0)

		// 30m passes with 0 players ever joining -> skip
		assertFalse(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(30)), mono0 + minNanos(30)).shouldCreateScheduled)

		// Player joins and leaves repeatedly during next 30m -> never fires early on disconnect!
		repeat(20) { scheduler.onPlayerJoin() }
		assertFalse(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(45)), mono0 + minNanos(45)).shouldCreateScheduled)

		// At the regular 60m interval tick (now 0 players online, dirty=true) -> takes ONE final post-session snapshot
		assertTrue(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(60)), mono0 + minNanos(60)).shouldCreateScheduled)
		// Dirty stays true until commit success is confirmed
		assertTrue(scheduler.dirtySinceLastScheduledSnapshot)
		scheduler.onScheduledSnapshotSucceeded(onlinePlayers = 0)
		assertFalse(scheduler.dirtySinceLastScheduledSnapshot)

		// Subsequent overnight ticks with 0 players -> skipped, preserving pre-grief history
		assertFalse(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(90)), mono0 + minNanos(90)).shouldCreateScheduled)
		assertFalse(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(120)), mono0 + minNanos(120)).shouldCreateScheduled)
	}

	@Test
	fun `failed scheduled snapshot keeps dirty flag so next interval retries`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = true, intervalMinutes = 30, pauseWhenEmpty = true),
			retention = RetentionConfig(dailyPruneTime = null),
		)

		val wall0 = ZonedDateTime.of(2026, 11, 25, 22, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val mono0 = 1_000_000_000_000L
		scheduler.onServerStarted(config, wall0, mono0)
		scheduler.onPlayerJoin()

		// Interval 1 fires, but snapshot fails (onScheduledSnapshotSucceeded is NOT called)
		assertTrue(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(30)), mono0 + minNanos(30)).shouldCreateScheduled)
		assertTrue(scheduler.dirtySinceLastScheduledSnapshot)

		// Interval 2 retries because dirty remained true!
		assertTrue(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(60)), mono0 + minNanos(60)).shouldCreateScheduled)
		scheduler.onScheduledSnapshotSucceeded(onlinePlayers = 0)
		assertFalse(scheduler.dirtySinceLastScheduledSnapshot)

		// Interval 3 skips now that post-session snapshot succeeded
		assertFalse(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(90)), mono0 + minNanos(90)).shouldCreateScheduled)
	}

	@Test
	fun `player joining and leaving while scheduled snapshot is in flight preserves dirty flag via activityGeneration`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = true, intervalMinutes = 30, pauseWhenEmpty = true),
			retention = RetentionConfig(dailyPruneTime = null),
		)

		val wall0 = ZonedDateTime.of(2026, 11, 25, 22, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val mono0 = 1_000_000_000_000L
		scheduler.onServerStarted(config, wall0, mono0)
		scheduler.onPlayerJoin()

		// Poll triggers post-session snapshot at 0 players
		val action = scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(30)), mono0 + minNanos(30))
		assertTrue(action.shouldCreateScheduled)

		// Another player joins and disconnects while the snapshot worker is still committing
		scheduler.onPlayerJoin()
		scheduler.onScheduledSnapshotSucceeded(onlinePlayers = 0, capturedGeneration = action.activityGeneration)

		// Dirty MUST remain true so the next interval backs up the new player's changes!
		assertTrue(scheduler.dirtySinceLastScheduledSnapshot)
		assertTrue(scheduler.poll(config, 0, wall0.plus(Duration.ofMinutes(60)), mono0 + minNanos(60)).shouldCreateScheduled)
	}

	@Test
	fun `player joining and leaving while manual snapshot is in flight preserves dirty flag via activityGeneration`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = true, intervalMinutes = 30, pauseWhenEmpty = true, resetTimerOnManual = true),
			retention = RetentionConfig(dailyPruneTime = null),
		)

		val wall0 = ZonedDateTime.of(2026, 11, 25, 22, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val mono0 = 1_000_000_000_000L
		scheduler.onServerStarted(config, wall0, mono0)

		// Console starts manual snapshot at 0 players, capturing activityGeneration before a visit
		val capturedGen = scheduler.currentActivityGeneration()
		scheduler.onPlayerJoin()
		scheduler.onManualSnapshotCompleted(config, onlinePlayers = 0, monoNowNanos = mono0 + minNanos(10), capturedGeneration = capturedGen)

		assertTrue(scheduler.dirtySinceLastScheduledSnapshot, "Manual snapshot must not clear dirty when player joined while it was in flight")
	}

	@Test
	fun `reloading dailyPruneTime to a later time today fires same day instead of waiting until tomorrow`() {
		val scheduler = SnapshotScheduler()
		val initial = ModConfig(
			schedule = ScheduleConfig(enabled = false),
			retention = RetentionConfig(dailyPruneTime = "04:00", bucketTimeZone = "UTC"),
		)
		val start = ZonedDateTime.of(2026, 11, 25, 15, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val mono0 = 1_000L
		scheduler.onServerStarted(initial, start, mono0)

		// Reload dailyPruneTime from 04:00 -> 16:00 at 15:10
		val reloaded = ModConfig(
			schedule = ScheduleConfig(enabled = false),
			retention = RetentionConfig(dailyPruneTime = "16:00", bucketTimeZone = "UTC"),
		)
		scheduler.onConfigReloaded(reloaded, ZonedDateTime.of(2026, 11, 25, 15, 10, 0, 0, ZoneOffset.UTC).toInstant(), mono0 + 10L)

		assertFalse(scheduler.poll(reloaded, 0, ZonedDateTime.of(2026, 11, 25, 15, 59, 0, 0, ZoneOffset.UTC).toInstant(), mono0 + 20L).shouldRunDailyPrune)
		assertTrue(scheduler.poll(reloaded, 0, ZonedDateTime.of(2026, 11, 25, 16, 0, 0, 0, ZoneOffset.UTC).toInstant(), mono0 + 30L).shouldRunDailyPrune)
		assertFalse(scheduler.poll(reloaded, 0, ZonedDateTime.of(2026, 11, 25, 16, 5, 0, 0, ZoneOffset.UTC).toInstant(), mono0 + 40L).shouldRunDailyPrune)
	}

	@Test
	fun `onConfigReloaded preserves an already-overdue scheduled run instead of skipping it`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = true, intervalMinutes = 30, pauseWhenEmpty = false),
			retention = RetentionConfig(dailyPruneTime = null),
		)
		val wall0 = ZonedDateTime.of(2026, 11, 25, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val mono0 = 1_000_000_000_000L
		scheduler.onServerStarted(config, wall0, mono0)

		// At +31m (overdue by 1m before next poll), reload config -> overdue run MUST NOT be pushed to +61m!
		val overdueMono = mono0 + minNanos(31)
		scheduler.onConfigReloaded(config, wall0.plus(Duration.ofMinutes(31)), overdueMono)
		assertEquals(0L, scheduler.secondsUntilNextScheduled(overdueMono))
		assertTrue(scheduler.poll(config, 1, wall0.plus(Duration.ofMinutes(31)), overdueMono).shouldCreateScheduled)
	}

	@Test
	fun `manual snapshot delays scheduled interval when resetTimerOnManual is true`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = true, intervalMinutes = 30, pauseWhenEmpty = true, resetTimerOnManual = true),
			retention = RetentionConfig(dailyPruneTime = null),
		)

		val wall0 = ZonedDateTime.of(2026, 11, 25, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val mono0 = 5_000_000_000_000L
		scheduler.onServerStarted(config, wall0, mono0)
		scheduler.onPlayerJoin()

		// Manual snapshot at 12:28 pushes next scheduled run to 12:58 (monotonic)
		val monoManual = mono0 + minNanos(28)
		scheduler.onManualSnapshotCompleted(config, onlinePlayers = 1, monoNowNanos = monoManual)
		assertEquals(monoManual + minNanos(30), scheduler.nextScheduledMonoNanos)

		// At 12:30 (old schedule), should NOT fire
		assertFalse(scheduler.poll(config, 1, wall0.plus(Duration.ofMinutes(30)), mono0 + minNanos(30)).shouldCreateScheduled)
		// At 12:58 (delayed schedule), fires!
		assertTrue(scheduler.poll(config, 1, wall0.plus(Duration.ofMinutes(58)), monoManual + minNanos(30)).shouldCreateScheduled)
	}

	@Test
	fun `interval schedule is immune to backward and forward wall-clock NTP steps`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = true, intervalMinutes = 30, pauseWhenEmpty = false),
			retention = RetentionConfig(dailyPruneTime = null),
		)

		val wall0 = ZonedDateTime.of(2026, 11, 25, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()
		// Exercise signed wrap-around near Long.MAX_VALUE too!
		val mono0 = Long.MAX_VALUE - minNanos(10)
		scheduler.onServerStarted(config, wall0, mono0)

		// Wall clock jumps BACKWARDS by 5 hours via NTP while monotonic time reaches +30m (wrapping past Long.MAX_VALUE)
		val jumpedBackWall = wall0.minus(Duration.ofHours(5))
		assertEquals(600L, scheduler.secondsUntilNextScheduled(mono0 + minNanos(20)))
		assertFalse(scheduler.poll(config, 1, jumpedBackWall, mono0 + minNanos(29)).shouldCreateScheduled)
		assertTrue(scheduler.poll(config, 1, jumpedBackWall, mono0 + minNanos(30)).shouldCreateScheduled)
	}

	@Test
	fun `dailyPruneTime fires once per day and skips immediate trigger when server starts later in the day`() {
		val scheduler = SnapshotScheduler()
		val config = ModConfig(
			schedule = ScheduleConfig(enabled = false),
			retention = RetentionConfig(dailyPruneTime = "04:00", bucketTimeZone = "UTC"),
		)

		val start = ZonedDateTime.of(2026, 11, 25, 15, 0, 0, 0, ZoneOffset.UTC).toInstant()
		var mono = 1000L
		scheduler.onServerStarted(config, start, mono)
		mono += TimeUnit.SECONDS.toNanos(10)
		assertFalse(scheduler.poll(config, 0, start.plusSeconds(10), mono).shouldRunDailyPrune)

		val prePrune = ZonedDateTime.of(2026, 11, 26, 3, 59, 0, 0, ZoneOffset.UTC).toInstant()
		mono += TimeUnit.HOURS.toNanos(13)
		assertFalse(scheduler.poll(config, 0, prePrune, mono).shouldRunDailyPrune)

		val atPrune = ZonedDateTime.of(2026, 11, 26, 4, 0, 0, 0, ZoneOffset.UTC).toInstant()
		mono += minNanos(1)
		assertTrue(scheduler.poll(config, 0, atPrune, mono).shouldRunDailyPrune)

		mono += minNanos(5)
		assertFalse(scheduler.poll(config, 0, atPrune.plus(Duration.ofMinutes(5)), mono).shouldRunDailyPrune)

		val nextDay = ZonedDateTime.of(2026, 11, 27, 4, 1, 0, 0, ZoneOffset.UTC).toInstant()
		mono += TimeUnit.HOURS.toNanos(24)
		assertTrue(scheduler.poll(config, 0, nextDay, mono).shouldRunDailyPrune)
	}

	@Test
	fun `coordinator restore confirmation expiry and countdown ignore backward wall-clock NTP jumps`(@TempDir tmp: Path) {
		val wallRef = AtomicReference(Instant.parse("2026-11-26T00:00:00Z"))
		val mutableWallClock = object : Clock() {
			override fun getZone(): ZoneId = ZoneOffset.UTC
			override fun withZone(zone: ZoneId): Clock = this
			override fun instant(): Instant = wallRef.get()
		}
		val monoNanos = AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(10))

		val minimalOps = object : BtrfsOps {
			private val fsid = UUID.randomUUID()
			override fun isBtrfs(path: Path) = true
			override fun getFsInfo(dir: Path) = FsInfo(fsid, 1L, 16384, 4096)
			override fun getSubvolInfo(subvolDir: Path) = SubvolInfo(257L, "subvol", 5L, 256L, 1L, 0L, UUID.randomUUID(), null, null)
			override fun getInodeNumber(path: Path) = BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID
			override fun getInodeFlags(path: Path) = 0
			override fun isReadOnlySubvol(subvolDir: Path) = false
			override fun setReadOnlySubvol(subvolDir: Path, readOnly: Boolean) {}
			override fun createSubvolume(parentDir: Path, name: String) { Files.createDirectories(parentDir.resolve(name)) }
			override fun createSnapshot(sourceSubvol: Path, destParentDir: Path, destName: String, readOnly: Boolean) {
				Files.createDirectories(destParentDir.resolve(destName))
			}
			override fun destroySubvolume(parentDir: Path, subvolName: String) {}
			override fun querySpaceReport(path: Path) = SpaceReport(100L shl 30, 200L shl 30, emptyList())
			override fun fsyncDirectory(dir: Path) {}
			override fun renameReplace(oldPath: Path, newPath: Path) { Files.move(oldPath, newPath, StandardCopyOption.REPLACE_EXISTING) }
			override fun renameExchange(pathA: Path, pathB: Path) {}
			override fun rmdir(dir: Path) { Files.deleteIfExists(dir) }
			override fun listMountRoots(): Set<Path> = emptySet()
			override fun deleteDirectoryContentsSafely(rootDir: Path, batchSize: Int, shouldYield: () -> Boolean, onYield: () -> Unit) {}
		}

		val snapDir = tmp.resolve("snapshots/world")
		val repo = SnapshotRepository(snapDir, minimalOps)
		repo.ensureLayout()
		val dirName = "000001_20261126-000000_manual"
		val envDir = repo.entriesDir.resolve(dirName)
		Files.createDirectories(envDir.resolve("subvol"))
		repo.writeEnvelopeMeta(
			envDir,
			SnapshotMeta(
				id = 1L,
				dirName = dirName,
				createdAtEpochMs = wallRef.get().toEpochMilli(),
				trigger = SnapshotTrigger.MANUAL,
				pinned = false,
				note = "",
				mcVersion = "26.3",
				levelName = "world",
				subvolId = 257L,
				subvolUuid = UUID.randomUUID().toString(),
				parentSubvolUuid = null,
				initiatorUuid = null,
				initiatorName = "Admin",
				saveDurationMs = 1L,
				ioctlDurationMs = 1L,
			),
		)

		val coord = SnapshotCoordinator(
			worldDir = tmp.resolve("world"),
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(restore = RestoreConfig(countdownSeconds = 2, confirmationTimeoutSeconds = 10)),
			repo = repo,
			ops = minimalOps,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
			clock = mutableWallClock,
			nanoClock = { monoNanos.get() },
		)
		try {
			coord.initializeOnStartup()
			assertInstanceOf(RestoreStageOutcome.Prompted::class.java, coord.requestRestore(1L, null, "Admin"))

			// Jump wall clock BACKWARDS by 2 hours while monotonic clock advances 11s -> prompt MUST still expire!
			wallRef.set(wallRef.get().minus(Duration.ofHours(2)))
			monoNanos.addAndGet(TimeUnit.SECONDS.toNanos(11))
			assertEquals(RestoreConfirmOutcome.Expired, coord.confirmRestore(1L, null, { _, _ -> }, {}))

			// Re-request & confirm, then jump wall clock BACKWARDS by 2 hours again during 2s countdown!
			assertInstanceOf(RestoreStageOutcome.Prompted::class.java, coord.requestRestore(1L, null, "Admin"))
			val broadcasts = ArrayList<Int>()
			val halted = AtomicBoolean(false)
			assertInstanceOf(
				RestoreConfirmOutcome.Confirmed::class.java,
				coord.confirmRestore(
					targetId = 1L,
					callerUuid = null,
					onCountdownBroadcast = { sec, _ -> broadcasts.add(sec) },
					onExecuteHalt = { halted.set(true) },
				),
			)

			wallRef.set(wallRef.get().minus(Duration.ofHours(2)))
			coord.tickServer(0) // broadcasts 2
			monoNanos.addAndGet(TimeUnit.SECONDS.toNanos(1))
			coord.tickServer(0) // broadcasts 1
			assertFalse(halted.get())
			monoNanos.addAndGet(TimeUnit.SECONDS.toNanos(1))
			coord.tickServer(0) // reaches 0 -> triggers halt!
			assertEquals(listOf(2, 1), broadcasts)
			assertTrue(halted.get())
		} finally {
			coord.shutdownAndDrain(0)
		}
	}
}
