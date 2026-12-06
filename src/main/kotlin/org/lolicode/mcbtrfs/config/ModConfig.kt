package org.lolicode.mcbtrfs.config

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

@Serializable
data class ScheduleConfig(
	val enabled: Boolean = true,
	val intervalMinutes: Int = 30,
	val pauseWhenEmpty: Boolean = true,
	val resetTimerOnManual: Boolean = true,
	val snapshotOnStartup: Boolean = false,
	val snapshotOnShutdown: Boolean = true,
)

@Serializable
data class GfsRetentionRule(
	val unlimited: Boolean = false,
	val keepLast: Int = 12,
	val keepHourly: Int = 24,
	val keepDaily: Int = 7,
	val keepWeekly: Int = 4,
	val keepMonthly: Int = 6,
)

@Serializable
data class CountRetentionRule(
	val unlimited: Boolean = false,
	val keepLast: Int = 10,
) {
	fun toGfsRule(): GfsRetentionRule = GfsRetentionRule(
		unlimited = unlimited,
		keepLast = keepLast,
		keepHourly = 0,
		keepDaily = 0,
		keepWeekly = 0,
		keepMonthly = 0,
	)
}

@Serializable
data class RetentionConfig(
	val pruneAfterCreate: Boolean = true,
	val dailyPruneTime: String? = "04:00",
	val bucketTimeZone: String = "SYSTEM",
	/** Applies to automatic snapshots (`SCHEDULED`, `STARTUP`, `SHUTDOWN`). */
	val auto: GfsRetentionRule = DEFAULT_AUTO,
	/** Applies to `PRE_RESTORE` safety snapshots. */
	val preRestore: CountRetentionRule = DEFAULT_PRE_RESTORE,
	/** Applies to `MANUAL` snapshots. */
	val manual: GfsRetentionRule = DEFAULT_MANUAL,
) {
	fun resolveZoneId(): ZoneId {
		val raw = bucketTimeZone.trim()
		if (raw.isEmpty() || raw.equals("SYSTEM", ignoreCase = true)) {
			return ZoneId.systemDefault()
		}
		return try {
			ZoneId.of(raw)
		} catch (_: Exception) {
			ZoneId.systemDefault()
		}
	}

	fun parseDailyPruneTime(): LocalTime? {
		val raw = dailyPruneTime?.trim().orEmpty()
		if (raw.isEmpty()) return null
		return try {
			LocalTime.parse(raw, TIME_FORMATTER)
		} catch (_: DateTimeParseException) {
			null
		}
	}

	companion object {
		private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("H:mm")

		val DEFAULT_AUTO: GfsRetentionRule = GfsRetentionRule(
			unlimited = false,
			keepLast = 12,
			keepHourly = 24,
			keepDaily = 7,
			keepWeekly = 4,
			keepMonthly = 6,
		)

		val DEFAULT_PRE_RESTORE: CountRetentionRule = CountRetentionRule(
			unlimited = false,
			keepLast = 10,
		)

		val DEFAULT_MANUAL: GfsRetentionRule = GfsRetentionRule(
			unlimited = true,
			keepLast = 20,
			keepHourly = 48,
			keepDaily = 14,
			keepWeekly = 8,
			keepMonthly = 12,
		)
	}
}

@Serializable
data class StorageConfig(
	val warnFreeSpaceGiB: Double = 10.0,
	val minFreeSpaceGiB: Double = 5.0,
	val minMetadataHeadroomMiB: Long = 512L,
	val slowIoctlWarnMs: Long = 500L,
) {
	val warnFreeSpaceBytes: Long
		get() = (warnFreeSpaceGiB * 1024.0 * 1024.0 * 1024.0).toLong()

	val minFreeSpaceBytes: Long
		get() = (minFreeSpaceGiB * 1024.0 * 1024.0 * 1024.0).toLong()

	val minMetadataHeadroomBytes: Long
		get() = minMetadataHeadroomMiB * 1024L * 1024L
}

@Serializable
data class RestoreConfig(
	val countdownSeconds: Int = 10,
	val confirmationTimeoutSeconds: Int = 30,
	val keepPreRestoreSnapshots: Boolean = true,
	/** Exit code on clean restore halt for systemd (`null` or `0` leaves JVM exit code unchanged for wrappers). */
	val restartExitCode: Int? = 42,
)

@Serializable
data class WorkerConfig(
	val unlinkBatchSize: Int = 128,
	val shutdownDrainTimeoutSeconds: Int = 60,
)

@Serializable
data class NotificationsConfig(
	val broadcastManualSnapshots: Boolean = true,
	val broadcastScheduledSnapshots: Boolean = false,
)

@Serializable
data class ModConfig(
	val language: String = "en_us",
	val snapshotDir: String = "snapshots",
	val schedule: ScheduleConfig = ScheduleConfig(),
	val retention: RetentionConfig = RetentionConfig(),
	val storage: StorageConfig = StorageConfig(),
	val restore: RestoreConfig = RestoreConfig(),
	val worker: WorkerConfig = WorkerConfig(),
	val notifications: NotificationsConfig = NotificationsConfig(),
) {
	fun resolveSnapshotRoot(gameDir: Path): Path {
		val configured = Path.of(snapshotDir)
		return if (configured.isAbsolute) configured.normalize() else gameDir.resolve(configured).normalize()
	}

	companion object {
		private val LOGGER = LoggerFactory.getLogger("mcbtrfs")

		@OptIn(ExperimentalSerializationApi::class)
		private val JSONC: Json = Json {
			allowComments = true
			allowTrailingComma = true
			ignoreUnknownKeys = true
			coerceInputValues = true
			isLenient = true
			explicitNulls = true
		}

		const val CONFIG_FILE_NAME: String = "mcbtrfs.jsonc"

		fun defaultConfigPath(gameDir: Path): Path = gameDir.resolve("config").resolve(CONFIG_FILE_NAME)

		fun loadOrCreate(configPath: Path): ModConfig {
			if (!Files.exists(configPath)) {
				Files.createDirectories(configPath.parent)
				Files.writeString(configPath, DEFAULT_JSONC, StandardCharsets.UTF_8)
				LOGGER.info("Created default configuration at {}", configPath)
				return ModConfig()
			}
			val content = Files.readString(configPath, StandardCharsets.UTF_8)
			return parseJsonc(content)
		}

		fun parseJsonc(jsonc: String): ModConfig {
			val decoded = JSONC.decodeFromString<ModConfig>(jsonc)
			return sanitize(decoded)
		}

		private fun sanitizeGfsRule(rule: GfsRetentionRule): GfsRetentionRule = rule.copy(
			keepLast = rule.keepLast.coerceAtLeast(0),
			keepHourly = rule.keepHourly.coerceAtLeast(0),
			keepDaily = rule.keepDaily.coerceAtLeast(0),
			keepWeekly = rule.keepWeekly.coerceAtLeast(0),
			keepMonthly = rule.keepMonthly.coerceAtLeast(0),
		)

		private fun sanitize(decoded: ModConfig): ModConfig {
			val interval = decoded.schedule.intervalMinutes.let {
				if (it < 1) {
					LOGGER.warn("schedule.intervalMinutes ({}) must be >= 1; clamping to 1", it)
					1
				} else {
					it
				}
			}
			val schedule = decoded.schedule.copy(intervalMinutes = interval)

			val rawTz = decoded.retention.bucketTimeZone.trim().ifEmpty { "SYSTEM" }
			val validTz = if (rawTz.equals("SYSTEM", ignoreCase = true)) {
				"SYSTEM"
			} else {
				try {
					ZoneId.of(rawTz)
					rawTz
				} catch (_: Exception) {
					LOGGER.warn("Invalid retention.bucketTimeZone '{}'; falling back to SYSTEM", rawTz)
					"SYSTEM"
				}
			}

			val dailyTime = decoded.retention.dailyPruneTime?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
				try {
					LocalTime.parse(value, DateTimeFormatter.ofPattern("H:mm"))
					value
				} catch (_: DateTimeParseException) {
					LOGGER.warn("Invalid retention.dailyPruneTime '{}'; expected HH:mm. Daily prune disabled.", value)
					null
				}
			}

			val retention = decoded.retention.copy(
				dailyPruneTime = dailyTime,
				bucketTimeZone = validTz,
				auto = sanitizeGfsRule(decoded.retention.auto),
				preRestore = decoded.retention.preRestore.copy(
					keepLast = decoded.retention.preRestore.keepLast.coerceAtLeast(0),
				),
				manual = sanitizeGfsRule(decoded.retention.manual),
			)

			val minFree = decoded.storage.minFreeSpaceGiB.coerceAtLeast(0.0)
			val warnFree = decoded.storage.warnFreeSpaceGiB.coerceAtLeast(minFree)
			val storage = StorageConfig(
				warnFreeSpaceGiB = warnFree,
				minFreeSpaceGiB = minFree,
				minMetadataHeadroomMiB = decoded.storage.minMetadataHeadroomMiB.coerceAtLeast(0L),
				slowIoctlWarnMs = decoded.storage.slowIoctlWarnMs.coerceAtLeast(1L),
			)

			val rawExitCode = decoded.restore.restartExitCode
			val restartExitCode = rawExitCode?.takeIf { it in 1..255 }
			if (rawExitCode != null && rawExitCode !in 0..255) {
				LOGGER.warn("Invalid restore.restartExitCode ({}); expected 0..255 or null. Disabling exit code override.", rawExitCode)
			}
			val restore = RestoreConfig(
				countdownSeconds = decoded.restore.countdownSeconds.coerceIn(0, 600),
				confirmationTimeoutSeconds = decoded.restore.confirmationTimeoutSeconds.coerceIn(5, 600),
				keepPreRestoreSnapshots = decoded.restore.keepPreRestoreSnapshots,
				restartExitCode = restartExitCode,
			)

			val worker = WorkerConfig(
				unlinkBatchSize = decoded.worker.unlinkBatchSize.coerceIn(1, 10_000),
				shutdownDrainTimeoutSeconds = decoded.worker.shutdownDrainTimeoutSeconds.coerceIn(1, 3600),
			)

			return ModConfig(
				language = decoded.language.trim().ifEmpty { "en_us" },
				snapshotDir = decoded.snapshotDir.trim().ifEmpty { "snapshots" },
				schedule = schedule,
				retention = retention,
				storage = storage,
				restore = restore,
				worker = worker,
				notifications = decoded.notifications,
			)
		}

		val DEFAULT_JSONC: String = """
			{
			  // Server-side message language: "en_us" or "zh_cn" (falls back to "en_us")
			  "language": "en_us",

			  // Snapshot root directory (MUST be on the same Btrfs filesystem as world/, and outside world/)
			  "snapshotDir": "snapshots",

			  "schedule": {
			    "enabled": true,
			    "intervalMinutes": 30,
			    // Skip scheduled snapshots when 0 players have been online since the previous snapshot
			    "pauseWhenEmpty": true,
			    // Push the next scheduled snapshot to now + intervalMinutes after a manual snapshot completes
			    "resetTimerOnManual": true,
			    "snapshotOnStartup": false,
			    "snapshotOnShutdown": true
			  },

			  "retention": {
			    // Set to false to avoid daytime deletion I/O and rely on dailyPruneTime or /snap prune instead
			    "pruneAfterCreate": true,
			    // Optional daily cleanup time in 24h "HH:mm" format (set to null or "" to disable)
			    "dailyPruneTime": "04:00",
			    "bucketTimeZone": "SYSTEM",
			    // Applies independently to automatic snapshots (SCHEDULED, STARTUP, SHUTDOWN)
			    "auto": {
			      "unlimited": false,
			      "keepLast": 12,
			      "keepHourly": 24,
			      "keepDaily": 7,
			      "keepWeekly": 4,
			      "keepMonthly": 6
			    },
			    // Applies independently to PRE_RESTORE safety snapshots
			    "preRestore": {
			      "unlimited": false,
			      "keepLast": 10
			    },
			    // Applies independently to unpinned MANUAL snapshots
			    "manual": {
			      "unlimited": true,
			      "keepLast": 20,
			      "keepHourly": 48,
			      "keepDaily": 14,
			      "keepWeekly": 8,
			      "keepMonthly": 12
			    }
			  },

			  "storage": {
			    "warnFreeSpaceGiB": 10.0,
			    "minFreeSpaceGiB": 5.0,
			    "minMetadataHeadroomMiB": 512,
			    "slowIoctlWarnMs": 500
			  },

			  "restore": {
			    "countdownSeconds": 10,
			    "confirmationTimeoutSeconds": 30,
			    "keepPreRestoreSnapshots": true,
			    // Exit code returned on clean restore shutdown for systemd (set to null or 0 for external wrapper scripts)
			    "restartExitCode": 42
			  },

			  "worker": {
			    "unlinkBatchSize": 128,
			    "shutdownDrainTimeoutSeconds": 60
			  },

			  "notifications": {
			    "broadcastManualSnapshots": true,
			    "broadcastScheduledSnapshots": false
			  }
			}
		""".trimIndent() + "\n"
	}
}
