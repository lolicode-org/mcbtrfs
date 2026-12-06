package org.lolicode.mcbtrfs.core

import org.lolicode.mcbtrfs.config.GfsRetentionRule
import org.lolicode.mcbtrfs.config.RetentionConfig
import org.lolicode.mcbtrfs.storage.RetentionCategory
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields

/**
 * Pure per-category GFS (Grandfather-Father-Son) retention evaluator.
 *
 * Each category (`auto` = SCHEDULED/STARTUP/SHUTDOWN, `preRestore` = PRE_RESTORE, `manual` = MANUAL)
 * is evaluated independently against its own unpinned, unprotected snapshots.
 * Pinned snapshots and `protectedIds` (such as a staged restore target) are always exempt and
 * never consume quota slots in their category's retention rule.
 */
object RetentionPolicy {
	fun selectToPrune(
		entries: List<SnapshotMeta>,
		config: RetentionConfig,
		protectedIds: Set<Long> = emptySet(),
	): List<SnapshotMeta> {
		val zone = config.resolveZoneId()
		val unpinnedByCategory = entries
			.filter { !it.pinned && it.id !in protectedIds }
			.groupBy { it.trigger.retentionCategory }

		val pruned = ArrayList<SnapshotMeta>()
		for (category in RetentionCategory.entries) {
			val categoryEntries = unpinnedByCategory[category] ?: continue
			val rule = when (category) {
				RetentionCategory.AUTO -> config.auto
				RetentionCategory.PRE_RESTORE -> config.preRestore.toGfsRule()
				RetentionCategory.MANUAL -> config.manual
			}
			pruned.addAll(selectCategoryToPrune(categoryEntries, rule, zone))
		}

		// Return oldest-first across all categories so oldest expired snapshots are trashed first
		return pruned.sortedWith(compareBy<SnapshotMeta> { it.createdAtEpochMs }.thenBy { it.id })
	}

	private fun selectCategoryToPrune(
		categoryEntries: List<SnapshotMeta>,
		rule: GfsRetentionRule,
		zone: ZoneId,
	): List<SnapshotMeta> {
		if (rule.unlimited || categoryEntries.isEmpty()) return emptyList()

		val sorted = categoryEntries.sortedWith(
			compareByDescending<SnapshotMeta> { it.createdAtEpochMs }
				.thenByDescending { it.id }
		)

		val keepIds = HashSet<Long>()

		// 1. keepLast: newest N eligible snapshots in this category
		for (i in 0 until minOf(rule.keepLast, sorted.size)) {
			keepIds.add(sorted[i].id)
		}

		// 2. Hourly / Daily / Weekly / Monthly buckets (newest snapshot per bucket wins)
		val hourlyBuckets = HashSet<ZonedDateTime>()
		val dailyBuckets = HashSet<LocalDate>()
		val weeklyBuckets = HashSet<Pair<Int, Int>>()
		val monthlyBuckets = HashSet<YearMonth>()

		for (entry in sorted) {
			val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(entry.createdAtEpochMs), zone)

			if (rule.keepHourly > 0 && hourlyBuckets.size < rule.keepHourly) {
				val hourKey = zdt.truncatedTo(ChronoUnit.HOURS)
				if (hourlyBuckets.add(hourKey)) {
					keepIds.add(entry.id)
				}
			}

			if (rule.keepDaily > 0 && dailyBuckets.size < rule.keepDaily) {
				val dayKey = zdt.toLocalDate()
				if (dailyBuckets.add(dayKey)) {
					keepIds.add(entry.id)
				}
			}

			if (rule.keepWeekly > 0 && weeklyBuckets.size < rule.keepWeekly) {
				val weekKey = zdt.get(IsoFields.WEEK_BASED_YEAR) to zdt.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
				if (weeklyBuckets.add(weekKey)) {
					keepIds.add(entry.id)
				}
			}

			if (rule.keepMonthly > 0 && monthlyBuckets.size < rule.keepMonthly) {
				val monthKey = YearMonth.from(zdt)
				if (monthlyBuckets.add(monthKey)) {
					keepIds.add(entry.id)
				}
			}
		}

		return sorted.filter { it.id !in keepIds }
	}
}
