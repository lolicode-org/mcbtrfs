package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.CountRetentionRule
import org.lolicode.mcbtrfs.config.GfsRetentionRule
import org.lolicode.mcbtrfs.config.RetentionConfig
import org.lolicode.mcbtrfs.core.RetentionPolicy
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZonedDateTime
import java.time.ZoneOffset
import java.util.UUID

class RetentionPolicyTest {
	private fun snap(
		id: Long,
		instant: Instant,
		trigger: SnapshotTrigger = SnapshotTrigger.SCHEDULED,
		pinned: Boolean = false,
	): SnapshotMeta = SnapshotMeta(
		id = id,
		dirName = "${id.toString().padStart(6, '0')}_test_${trigger.dirSlug}",
		createdAtEpochMs = instant.toEpochMilli(),
		trigger = trigger,
		pinned = pinned,
		note = "",
		mcVersion = "26.3",
		levelName = "world",
		subvolId = 256L + id,
		subvolUuid = UUID.randomUUID().toString(),
		parentSubvolUuid = null,
		initiatorUuid = null,
		initiatorName = "Test",
		saveDurationMs = 10L,
		ioctlDurationMs = 2L,
	)

	@Test
	fun `keepLast only degrades cleanly into ring buffer for auto pool including startup and shutdown`() {
		val base = ZonedDateTime.of(2026, 11, 1, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val entries = listOf(
			snap(1, base.plusSeconds(600), SnapshotTrigger.SCHEDULED),
			snap(2, base.plusSeconds(1200), SnapshotTrigger.STARTUP),
			snap(3, base.plusSeconds(1800), SnapshotTrigger.SHUTDOWN),
			snap(4, base.plusSeconds(2400), SnapshotTrigger.SCHEDULED),
			snap(5, base.plusSeconds(3000), SnapshotTrigger.SCHEDULED),
		)
		val cfg = RetentionConfig(
			bucketTimeZone = "UTC",
			auto = GfsRetentionRule(unlimited = false, keepLast = 2, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
		)

		val pruned = RetentionPolicy.selectToPrune(entries, cfg)
		assertEquals(listOf(1L, 2L, 3L), pruned.map { it.id })
	}

	@Test
	fun `GFS keeps hourly daily weekly and monthly buckets in auto pool`() {
		val entries = listOf(
			snap(1, ZonedDateTime.of(2026, 1, 10, 10, 0, 0, 0, ZoneOffset.UTC).toInstant()),
			snap(2, ZonedDateTime.of(2026, 1, 10, 11, 0, 0, 0, ZoneOffset.UTC).toInstant()),
			snap(3, ZonedDateTime.of(2026, 2, 10, 10, 0, 0, 0, ZoneOffset.UTC).toInstant()),
			snap(4, ZonedDateTime.of(2026, 2, 10, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()),
			snap(5, ZonedDateTime.of(2026, 3, 1, 10, 0, 0, 0, ZoneOffset.UTC).toInstant()),
			snap(6, ZonedDateTime.of(2026, 3, 15, 10, 0, 0, 0, ZoneOffset.UTC).toInstant()),
			snap(7, ZonedDateTime.of(2026, 3, 15, 10, 30, 0, 0, ZoneOffset.UTC).toInstant()),
		)

		val cfg = RetentionConfig(
			bucketTimeZone = "UTC",
			auto = GfsRetentionRule(
				unlimited = false,
				keepLast = 1,
				keepHourly = 1,
				keepDaily = 1,
				keepWeekly = 1,
				keepMonthly = 2, // Mar (#7) and Feb (#4)
			),
		)

		val prunedIds = RetentionPolicy.selectToPrune(entries, cfg).map { it.id }.toSet()
		assertFalse(7L in prunedIds)
		assertFalse(4L in prunedIds)
		assertTrue(1L in prunedIds)
		assertTrue(2L in prunedIds)
		assertTrue(3L in prunedIds)
		assertTrue(5L in prunedIds)
		assertTrue(6L in prunedIds)
	}

	@Test
	fun `auto manual and preRestore categories evaluate independently with unlimited switches and pinned immunity`() {
		val base = ZonedDateTime.of(2026, 11, 1, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val entries = listOf(
			// Auto pool (3 unpinned)
			snap(1, base.plusSeconds(60), SnapshotTrigger.SCHEDULED),
			snap(2, base.plusSeconds(120), SnapshotTrigger.SCHEDULED),
			snap(3, base.plusSeconds(180), SnapshotTrigger.SCHEDULED),
			// Pre-restore pool (3 unpinned)
			snap(4, base.plusSeconds(240), SnapshotTrigger.PRE_RESTORE),
			snap(5, base.plusSeconds(300), SnapshotTrigger.PRE_RESTORE),
			snap(6, base.plusSeconds(360), SnapshotTrigger.PRE_RESTORE),
			// Manual pool (2 unpinned + 1 pinned; pinned must not consume keepLast=1 quota!)
			snap(7, base.plusSeconds(420), SnapshotTrigger.MANUAL, pinned = false),
			snap(8, base.plusSeconds(480), SnapshotTrigger.MANUAL, pinned = false),
			snap(9, base.plusSeconds(540), SnapshotTrigger.MANUAL, pinned = true),
		)

		// Unlimited bypasses auto-prune for manual & preRestore by default; auto keeps 1 (#3)
		val defaultUnlimitedCfg = RetentionConfig(
			bucketTimeZone = "UTC",
			auto = GfsRetentionRule(unlimited = false, keepLast = 1, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
			preRestore = CountRetentionRule(unlimited = true, keepLast = 1),
			manual = GfsRetentionRule(unlimited = true, keepLast = 1, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
		)
		assertEquals(listOf(1L, 2L), RetentionPolicy.selectToPrune(entries, defaultUnlimitedCfg).map { it.id })

		// Enabling independent caps on all 3 pools:
		// - auto keepLast=1 -> prunes #1, #2 (keeps #3)
		// - preRestore keepLast=2 -> prunes #4 (keeps #5, #6)
		// - manual keepLast=1 -> prunes #7 (keeps #8; #9 is pinned and does not consume #8's slot!)
		val boundedAllCfg = RetentionConfig(
			bucketTimeZone = "UTC",
			auto = GfsRetentionRule(unlimited = false, keepLast = 1, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
			preRestore = CountRetentionRule(unlimited = false, keepLast = 2),
			manual = GfsRetentionRule(unlimited = false, keepLast = 1, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
		)
		assertEquals(listOf(1L, 2L, 4L, 7L), RetentionPolicy.selectToPrune(entries, boundedAllCfg).map { it.id })

		// Setting auto.unlimited = true bypasses auto pruning completely
		val autoUnlimitedCfg = boundedAllCfg.copy(auto = boundedAllCfg.auto.copy(unlimited = true))
		assertEquals(listOf(4L, 7L), RetentionPolicy.selectToPrune(entries, autoUnlimitedCfg).map { it.id })
	}

	@Test
	fun `protectedIds such as staged restore target are never pruned`() {
		val base = ZonedDateTime.of(2026, 11, 1, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()
		val entries = (1L..4L).map { i -> snap(i, base.plusSeconds(i * 60)) }
		val cfg = RetentionConfig(
			auto = GfsRetentionRule(unlimited = false, keepLast = 1, keepHourly = 0, keepDaily = 0, keepWeekly = 0, keepMonthly = 0),
		)

		val pruned = RetentionPolicy.selectToPrune(entries, cfg, protectedIds = setOf(2L)).map { it.id }
		assertEquals(listOf(1L, 3L), pruned)
	}
}
