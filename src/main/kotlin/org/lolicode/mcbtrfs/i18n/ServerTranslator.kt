package org.lolicode.mcbtrfs.i18n

import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import kotlinx.serialization.json.Json
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Server-side message translator rendering bundled language JSON tables into styled
 * [Component.literal] messages so unmodified Vanilla clients never see raw translation keys.
 */
class ServerTranslator private constructor(
	val activeLocale: String,
	private val fallbackTable: Map<String, String>,
	private val activeTable: Map<String, String>,
) {
	fun raw(key: String, vararg args: Any?): String {
		val template = activeTable[key] ?: fallbackTable[key] ?: key
		return substitute(template, args)
	}

	fun literal(key: String, vararg args: Any?): MutableComponent =
		Component.literal(raw(key, *args))

	fun prefixed(key: String, color: ChatFormatting = ChatFormatting.WHITE, vararg args: Any?): MutableComponent =
		Component.literal(raw("prefix")).withStyle(ChatFormatting.AQUA)
			.append(Component.literal(raw(key, *args)).withStyle(color))

	/** Primary informational response rendered in crisp [ChatFormatting.WHITE]. */
	fun notice(key: String, vararg args: Any?): MutableComponent =
		prefixed(key, ChatFormatting.WHITE, *args)

	/** Secondary transitional/background notice rendered in [ChatFormatting.GRAY]. */
	fun info(key: String, vararg args: Any?): MutableComponent =
		prefixed(key, ChatFormatting.GRAY, *args)

	fun success(key: String, vararg args: Any?): MutableComponent =
		prefixed(key, ChatFormatting.GREEN, *args)

	fun warn(key: String, vararg args: Any?): MutableComponent =
		prefixed(key, ChatFormatting.YELLOW, *args)

	fun error(key: String, vararg args: Any?): MutableComponent =
		prefixed(key, ChatFormatting.RED, *args)

	fun labeled(labelKey: String, value: Component): MutableComponent =
		literal(labelKey).withStyle(ChatFormatting.GRAY).append(value)

	fun twoLineHover(primaryKey: String, secondaryKey: String, vararg primaryArgs: Any?): MutableComponent =
		literal(primaryKey, *primaryArgs).withStyle(ChatFormatting.WHITE)
			.append(Component.literal("\n"))
			.append(literal(secondaryKey).withStyle(ChatFormatting.GRAY))

	fun formatCreator(meta: SnapshotMeta): String = when (meta.trigger) {
		SnapshotTrigger.SCHEDULED -> raw("creator.scheduled")
		SnapshotTrigger.STARTUP -> raw("creator.startup")
		SnapshotTrigger.SHUTDOWN -> raw("creator.shutdown")
		SnapshotTrigger.MANUAL, SnapshotTrigger.PRE_RESTORE -> meta.initiatorName
	}

	fun formatListTriggerTag(meta: SnapshotMeta): String =
		if (meta.trigger == SnapshotTrigger.PRE_RESTORE) {
			raw("trigger.pre_restore_short")
		} else {
			raw(meta.trigger.langKey)
		}

	fun formatHoverTriggerTag(meta: SnapshotMeta): String =
		if (meta.trigger == SnapshotTrigger.PRE_RESTORE && meta.restoreTargetId != null) {
			raw("trigger.pre_restore_hover", meta.restoreTargetId)
		} else {
			raw(meta.trigger.langKey)
		}

	fun formatInfoTriggerValue(meta: SnapshotMeta): MutableComponent {
		val main = literal(meta.trigger.langKey).withStyle(ChatFormatting.WHITE)
		if (meta.trigger == SnapshotTrigger.PRE_RESTORE && meta.restoreTargetId != null) {
			main.append(literal("info.value.restore_target_suffix", meta.restoreTargetId).withStyle(ChatFormatting.GRAY))
		}
		return main
	}

	fun formatClockTime(epochMs: Long, zoneId: ZoneId): String =
		TIME_HM_FORMAT.format(Instant.ofEpochMilli(epochMs).atZone(zoneId))

	fun formatListTimestamp(nowEpochMs: Long, targetEpochMs: Long, zoneId: ZoneId): String {
		if (nowEpochMs >= targetEpochMs) {
			val deltaSeconds = (nowEpochMs - targetEpochMs) / 1000L
			when {
				deltaSeconds < 60L -> return raw("time.just_now")
				deltaSeconds < 3600L -> return raw("time.minutes_ago", deltaSeconds / 60L)
			}
		}
		val nowZdt = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
		val targetZdt = Instant.ofEpochMilli(targetEpochMs).atZone(zoneId)
		val nowDate = nowZdt.toLocalDate()
		val targetDate = targetZdt.toLocalDate()
		val daysAgo = ChronoUnit.DAYS.between(targetDate, nowDate)
		return when {
			targetDate == nowDate -> raw("time.today_hm", TIME_HM_FORMAT.format(targetZdt))
			targetDate == nowDate.minusDays(1) -> raw("time.yesterday_hm", TIME_HM_FORMAT.format(targetZdt))
			daysAgo in 2L..LIST_MONTH_DAY_WINDOW_DAYS -> MONTH_DAY_HM_FORMAT.format(targetZdt)
			daysAgo < 0L && targetDate.year == nowDate.year -> MONTH_DAY_HM_FORMAT.format(targetZdt)
			else -> YEAR_MONTH_DAY_FORMAT.format(targetZdt)
		}
	}

	fun formatRelativeAge(nowEpochMs: Long, targetEpochMs: Long): String {
		val deltaSeconds = ((nowEpochMs - targetEpochMs) / 1000L).coerceAtLeast(0L)
		return when {
			deltaSeconds < 60L -> raw("time.just_now")
			deltaSeconds < 3600L -> raw("time.minutes_ago", deltaSeconds / 60L)
			deltaSeconds < 86400L -> {
				val hours = deltaSeconds / 3600L
				val minutes = (deltaSeconds % 3600L) / 60L
				if (minutes == 0L) raw("time.hours_ago", hours)
				else raw("time.hours_minutes_ago", hours, minutes)
			}
			else -> raw("time.days_ago", deltaSeconds / 86400L)
		}
	}

	fun formatDurationSeconds(seconds: Long): String {
		val s = seconds.coerceAtLeast(0L)
		return when {
			s >= 3600L -> raw("time.duration_hm", s / 3600L, (s % 3600L) / 60L)
			s >= 60L -> raw("time.duration_ms", s / 60L, s % 60L)
			else -> raw("time.duration_s", s)
		}
	}

	fun runButton(
		labelKey: String,
		command: String,
		color: ChatFormatting,
		hover: Component? = null,
		bold: Boolean = false,
	): MutableComponent {
		var style = Style.EMPTY
			.withColor(color)
			.withClickEvent(ClickEvent.RunCommand(command))
		if (bold) {
			style = style.withBold(true)
		}
		if (hover != null) {
			style = style.withHoverEvent(HoverEvent.ShowText(hover))
		}
		return literal(labelKey).withStyle(style)
	}

	fun suggestButton(
		labelKey: String,
		command: String,
		color: ChatFormatting,
		hover: Component? = null,
		bold: Boolean = false,
	): MutableComponent {
		var style = Style.EMPTY
			.withColor(color)
			.withClickEvent(ClickEvent.SuggestCommand(command))
		if (bold) {
			style = style.withBold(true)
		}
		if (hover != null) {
			style = style.withHoverEvent(HoverEvent.ShowText(hover))
		}
		return literal(labelKey).withStyle(style)
	}

	fun disabledButton(
		labelKey: String,
		hover: Component,
	): MutableComponent =
		literal(labelKey).withStyle(
			Style.EMPTY
				.withColor(ChatFormatting.DARK_GRAY)
				.withHoverEvent(HoverEvent.ShowText(hover))
		)

	companion object {
		private val LOGGER = LoggerFactory.getLogger("mcbtrfs")
		private val JSON = Json { ignoreUnknownKeys = true }
		private val PLACEHOLDER_REGEX = Regex("\\{(\\d+)\\}")
		private val TIME_HM_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
		private val MONTH_DAY_HM_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
		private val YEAR_MONTH_DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
		private const val LIST_MONTH_DAY_WINDOW_DAYS: Long = 180L
		const val DEFAULT_LOCALE: String = "en_us"
		val SUPPORTED_LOCALES: Set<String> = setOf("en_us", "zh_cn")

		fun normalizeLocale(raw: String): String =
			raw.trim().lowercase().replace('-', '_')

		fun load(requestedLocale: String, classLoader: ClassLoader = ServerTranslator::class.java.classLoader): ServerTranslator {
			val fallback = loadTable(DEFAULT_LOCALE, classLoader)
				?: error("Missing bundled default language resource: $DEFAULT_LOCALE")

			val normalized = normalizeLocale(requestedLocale)
			if (normalized == DEFAULT_LOCALE) {
				return ServerTranslator(DEFAULT_LOCALE, fallback, fallback)
			}

			val loaded = loadTable(normalized, classLoader)
			if (loaded == null) {
				LOGGER.warn(
					"Unsupported or missing language '{}' (normalized '{}'); falling back to '{}'",
					requestedLocale,
					normalized,
					DEFAULT_LOCALE,
				)
				return ServerTranslator(DEFAULT_LOCALE, fallback, fallback)
			}
			return ServerTranslator(normalized, fallback, loaded)
		}

		internal fun loadTable(locale: String, classLoader: ClassLoader): Map<String, String>? {
			val resourcePath = "assets/mcbtrfs/lang/$locale.json"
			val stream = classLoader.getResourceAsStream(resourcePath) ?: return null
			return stream.use { input ->
				val content = String(input.readAllBytes(), StandardCharsets.UTF_8)
				JSON.decodeFromString<Map<String, String>>(content)
			}
		}

		internal fun substitute(template: String, args: Array<out Any?>): String {
			if (args.isEmpty() || !template.contains('{')) return template
			return PLACEHOLDER_REGEX.replace(template) { match ->
				val idx = match.groupValues[1].toIntOrNull()
				if (idx != null && idx in args.indices) {
					args[idx]?.toString() ?: ""
				} else {
					match.value
				}
			}
		}
	}
}
