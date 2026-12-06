package org.lolicode.mcbtrfs.core

import org.lolicode.mcbtrfs.config.ModConfig
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

data class SchedulerAction(
	val shouldCreateScheduled: Boolean = false,
	val shouldRunDailyPrune: Boolean = false,
	val activityGeneration: Long = 0L,
)

/**
 * Pure, clock-driven scheduler supporting:
 * - Fixed-interval snapshots tracked via **monotonic nanoseconds** (`System.nanoTime`, immune to NTP clock jumps
 *   and Minecraft `/tick` / idle-pause changes), gated by `dirtySinceLastScheduledSnapshot`.
 * - `dirtySinceLastScheduledSnapshot` is only cleared when a scheduled or manual snapshot actually **succeeds**,
 *   so transient failures (`Busy`, `SpaceInsufficient`, I/O error) retry on the next interval rather than losing
 *   the post-session backup.
 * - Optional timer delay when a manual snapshot succeeds (`resetTimerOnManual`).
 * - Optional once-per-day off-peak pruning at wall-clock `retention.dailyPruneTime` (re-evaluated cleanly on reload).
 */
class SnapshotScheduler {
	@Volatile
	var dirtySinceLastScheduledSnapshot: Boolean = false
		private set

	@Volatile
	var nextScheduledMonoNanos: Long? = null
		private set

	private var lastDailyPruneDate: LocalDate? = null
	private var configuredDailyTime: LocalTime? = null
	private var configuredZoneId: ZoneId? = null
	private var activityGeneration: Long = 0L

	@Synchronized
	fun onServerStarted(config: ModConfig, wallNow: Instant, monoNowNanos: Long) {
		dirtySinceLastScheduledSnapshot = false
		activityGeneration = 0L
		nextScheduledMonoNanos = if (config.schedule.enabled) {
			monoNowNanos + intervalNanos(config)
		} else {
			null
		}
		lastDailyPruneDate = null
		configuredDailyTime = null
		configuredZoneId = null
		syncDailyPruneSchedule(config, wallNow, forceReset = true)
	}

	@Synchronized
	fun currentActivityGeneration(): Long = activityGeneration

	@Synchronized
	fun onPlayerJoin() {
		dirtySinceLastScheduledSnapshot = true
		activityGeneration++
	}

	@Synchronized
	fun onScheduledSnapshotSucceeded(onlinePlayers: Int, capturedGeneration: Long = activityGeneration) {
		dirtySinceLastScheduledSnapshot = onlinePlayers > 0 || activityGeneration != capturedGeneration
	}

	@Synchronized
	fun onManualSnapshotCompleted(
		config: ModConfig,
		onlinePlayers: Int,
		monoNowNanos: Long,
		capturedGeneration: Long = activityGeneration,
	) {
		if (config.schedule.enabled && config.schedule.resetTimerOnManual) {
			nextScheduledMonoNanos = monoNowNanos + intervalNanos(config)
		}
		// Manual snapshot captured world state at capturedGeneration; preserve dirty if players are active
		// or if new player activity occurred while this snapshot was in flight.
		dirtySinceLastScheduledSnapshot = onlinePlayers > 0 || activityGeneration != capturedGeneration
	}

	@Synchronized
	fun onConfigReloaded(config: ModConfig, wallNow: Instant, monoNowNanos: Long) {
		nextScheduledMonoNanos = if (config.schedule.enabled) {
			val interval = intervalNanos(config)
			val existing = nextScheduledMonoNanos
			if (existing != null) {
				val remaining = existing - monoNowNanos
				if (remaining <= interval) existing else monoNowNanos + interval
			} else {
				monoNowNanos + interval
			}
		} else {
			null
		}
		syncDailyPruneSchedule(config, wallNow, forceReset = false)
	}

	fun secondsUntilNextScheduled(monoNowNanos: Long): Long? {
		val due = nextScheduledMonoNanos ?: return null
		val remaining = (due - monoNowNanos).coerceAtLeast(0L)
		return TimeUnit.NANOSECONDS.toSeconds(remaining)
	}

	@Synchronized
	fun poll(config: ModConfig, onlinePlayers: Int, wallNow: Instant, monoNowNanos: Long): SchedulerAction {
		if (onlinePlayers > 0) {
			dirtySinceLastScheduledSnapshot = true
			activityGeneration++
		}

		var triggerScheduled = false
		val nextDue = nextScheduledMonoNanos
		if (config.schedule.enabled && nextDue != null && (monoNowNanos - nextDue) >= 0L) {
			nextScheduledMonoNanos = monoNowNanos + intervalNanos(config)
			if (!config.schedule.pauseWhenEmpty || onlinePlayers > 0 || dirtySinceLastScheduledSnapshot) {
				// Note: dirtySinceLastScheduledSnapshot stays true until onScheduledSnapshotSucceeded(...) confirms commit.
				triggerScheduled = true
			}
		}

		var triggerDailyPrune = false
		val dailyTime = config.retention.parseDailyPruneTime()
		if (dailyTime != null) {
			val zone = config.retention.resolveZoneId()
			val zdt = ZonedDateTime.ofInstant(wallNow, zone)
			val today = zdt.toLocalDate()
			if (lastDailyPruneDate != today && !zdt.toLocalTime().isBefore(dailyTime)) {
				lastDailyPruneDate = today
				triggerDailyPrune = true
			}
		}

		return SchedulerAction(
			shouldCreateScheduled = triggerScheduled,
			shouldRunDailyPrune = triggerDailyPrune,
			activityGeneration = activityGeneration,
		)
	}

	private fun intervalNanos(config: ModConfig): Long =
		TimeUnit.MINUTES.toNanos(config.schedule.intervalMinutes.toLong())

	private fun syncDailyPruneSchedule(config: ModConfig, wallNow: Instant, forceReset: Boolean) {
		val dailyTime = config.retention.parseDailyPruneTime()
		val zone = config.retention.resolveZoneId()
		if (dailyTime == null) {
			lastDailyPruneDate = null
			configuredDailyTime = null
			configuredZoneId = null
			return
		}

		val changed = forceReset || lastDailyPruneDate == null || dailyTime != configuredDailyTime || zone != configuredZoneId
		configuredDailyTime = dailyTime
		configuredZoneId = zone
		if (changed) {
			val zdt = ZonedDateTime.ofInstant(wallNow, zone)
			val today = zdt.toLocalDate()
			// If current time is already at/past the configured dailyTime, wait until tomorrow;
			// if configured dailyTime is later today (e.g. reloaded at 15:00 to 16:00), arm for today!
			lastDailyPruneDate = if (!zdt.toLocalTime().isBefore(dailyTime)) today else today.minusDays(1)
		}
	}
}
