package org.lolicode.mcbtrfs.storage

import kotlinx.serialization.Serializable
import java.util.UUID

enum class RetentionCategory {
	AUTO,
	PRE_RESTORE,
	MANUAL,
}

@Serializable
enum class SnapshotTrigger(
	val dirSlug: String,
	val langKey: String,
	val retentionCategory: RetentionCategory,
) {
	SCHEDULED("auto", "trigger.scheduled", RetentionCategory.AUTO),
	MANUAL("manual", "trigger.manual", RetentionCategory.MANUAL),
	PRE_RESTORE("pre-restore", "trigger.pre_restore", RetentionCategory.PRE_RESTORE),
	STARTUP("startup", "trigger.startup", RetentionCategory.AUTO),
	SHUTDOWN("shutdown", "trigger.shutdown", RetentionCategory.AUTO),
	;

	val hasUserCreator: Boolean
		get() = this == MANUAL || this == PRE_RESTORE
}

@Serializable
data class SnapshotMeta(
	val schemaVersion: Int = 1,
	val id: Long,
	val dirName: String,
	val createdAtEpochMs: Long,
	val trigger: SnapshotTrigger,
	val pinned: Boolean,
	val note: String = "",
	val restoreTargetId: Long? = null,
	val mcVersion: String,
	val levelName: String,
	val subvolId: Long,
	val subvolUuid: String,
	val parentSubvolUuid: String? = null,
	val initiatorUuid: String? = null,
	val initiatorName: String,
	val saveDurationMs: Long = 0L,
	val ioctlDurationMs: Long = 0L,
) {
	val totalDurationMs: Long
		get() = saveDurationMs + ioctlDurationMs

	companion object {
		private val LEGACY_SECTION_REGEX = Regex("\u00A7[0-9a-fk-orA-FK-OR]")
		const val MAX_NOTE_LENGTH: Int = 128
		const val MAX_CREATOR_QUERY_LENGTH: Int = 64

		/**
		 * Strips valid Minecraft legacy formatting codes (`§[0-9a-fk-or]`), removes stray `§`,
		 * collapses newlines/tabs (and optionally consecutive spaces) into single spaces, drops
		 * control characters and any unpaired UTF-16 surrogates, and trims outer whitespace.
		 * When [maxLength] is specified, truncates without splitting UTF-16 surrogate pairs.
		 */
		fun sanitizeInlineText(raw: String, maxLength: Int? = null, collapseSpaces: Boolean = false): String {
			val withoutSectionCodes = LEGACY_SECTION_REGEX.replace(raw, "").replace("\u00A7", "")
			val initialCap = if (maxLength != null && maxLength > 0) {
				minOf(withoutSectionCodes.length, maxLength)
			} else {
				withoutSectionCodes.length
			}
			val cleaned = buildString(initialCap) {
				var i = 0
				while (i < withoutSectionCodes.length) {
					val ch = withoutSectionCodes[i]
					if (ch.isHighSurrogate()) {
						if (i + 1 < withoutSectionCodes.length && withoutSectionCodes[i + 1].isLowSurrogate()) {
							append(ch)
							append(withoutSectionCodes[i + 1])
							i += 2
						} else {
							i++
						}
					} else if (ch.isLowSurrogate()) {
						i++
					} else if (ch == '\t' || ch == '\n' || ch == '\r' || (collapseSpaces && ch == ' ')) {
						if (isNotEmpty() && last() != ' ') {
							append(' ')
						}
						i++
					} else if (ch.code >= 0x20 && ch.code != 0x7F) {
						append(ch)
						i++
					} else {
						i++
					}
				}
			}.trim()
			if (maxLength == null || maxLength <= 0 || cleaned.length <= maxLength) return cleaned
			val end = if (cleaned[maxLength - 1].isHighSurrogate()) {
				maxLength - 1
			} else {
				maxLength
			}
			return cleaned.substring(0, end).trimEnd()
		}

		/**
		 * Strips valid Minecraft legacy formatting codes (`§[0-9a-fk-or]`), removes stray `§`,
		 * collapses newlines/tabs into single spaces, drops control characters and any unpaired
		 * UTF-16 surrogates, and truncates to [MAX_NOTE_LENGTH] without splitting surrogate pairs.
		 */
		fun sanitizeNote(raw: String): String =
			sanitizeInlineText(raw, maxLength = MAX_NOTE_LENGTH, collapseSpaces = false)
	}
}

@Serializable
data class IdCounterState(
	val schemaVersion: Int = 1,
	val lastId: Long = 0L,
)

@Serializable
enum class RestorePhase {
	STAGED,
	PREPARING,
	READY_TO_SWAP,
	SWAPPED_PENDING_ARCHIVE,
}

@Serializable
data class RestoreJournal(
	val schemaVersion: Int = 1,
	val phase: RestorePhase,
	val targetId: Long,
	val targetDirName: String,
	val targetSubvolUuid: String,
	val preRestoreId: Long,
	val preRestoreDirName: String,
	val originalWorldUuid: String? = null,
	val newWorldUuid: String? = null,
	val stagingSubvolName: String = DEFAULT_STAGING_SUBVOL_NAME,
	val initiatorUuid: String? = null,
	val initiatorName: String,
	val requestedAtEpochMs: Long,
) {
	companion object {
		const val DEFAULT_STAGING_SUBVOL_NAME: String = ".world.restore_staging"

		/** Unique per-restore staging subvolume name so a future restore can never collide with an unarchived world. */
		fun stagingSubvolNameFor(preRestoreId: Long): String = "${DEFAULT_STAGING_SUBVOL_NAME}_$preRestoreId"
	}
}

enum class SessionAlertKind {
	RESTORE_ABORTED_FAIL_OPEN,
	PRE_RESTORE_ARCHIVE_FAILED,
}

/**
 * Session-scoped in-memory alert emitted once per eligible operator or restore initiator
 * when an early-boot restore fails open before swap OR when post-swap `PRE_RESTORE` archival fails.
 */
data class RestoreFailureAlert(
	val targetId: Long,
	val initiatorUuid: UUID?,
	val initiatorName: String,
	val occurredAtEpochMs: Long,
	val technicalReason: String,
	val kind: SessionAlertKind = SessionAlertKind.RESTORE_ABORTED_FAIL_OPEN,
	val recoveryPath: String? = null,
)
