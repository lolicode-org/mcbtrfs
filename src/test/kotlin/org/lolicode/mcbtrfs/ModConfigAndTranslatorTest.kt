package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.i18n.ServerTranslator
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.TextColor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime

class ModConfigAndTranslatorTest {
	@Test
	fun `default JSONC parses cleanly with all expected defaults`() {
		val cfg = ModConfig.parseJsonc(ModConfig.DEFAULT_JSONC)
		assertEquals("en_us", cfg.language)
		assertEquals("snapshots", cfg.snapshotDir)
		assertTrue(cfg.schedule.enabled)
		assertEquals(30, cfg.schedule.intervalMinutes)
		assertTrue(cfg.schedule.pauseWhenEmpty)
		assertTrue(cfg.schedule.resetTimerOnManual)
		assertTrue(cfg.retention.pruneAfterCreate)
		assertEquals("04:00", cfg.retention.dailyPruneTime)
		assertEquals(false, cfg.retention.auto.unlimited)
		assertEquals(12, cfg.retention.auto.keepLast)
		assertEquals(6, cfg.retention.auto.keepMonthly)
		assertEquals(false, cfg.retention.preRestore.unlimited)
		assertEquals(10, cfg.retention.preRestore.keepLast)
		assertEquals(true, cfg.retention.manual.unlimited)
		assertEquals(20, cfg.retention.manual.keepLast)
		assertEquals(48, cfg.retention.manual.keepHourly)
		assertEquals(42, cfg.restore.restartExitCode)
	}

	@Test
	fun `per-category retention blocks override partial fields cleanly`() {
		val cfg = ModConfig.parseJsonc(
			"""
			{
			  "retention": {
			    "auto": { "unlimited": true },
			    "preRestore": { "unlimited": false, "keepLast": 5 },
			    "manual": { "unlimited": false, "keepLast": 3, "keepHourly": 0, "keepDaily": 7, "keepWeekly": 0, "keepMonthly": 0 }
			  }
			}
			""".trimIndent()
		)
		assertTrue(cfg.retention.auto.unlimited)
		assertEquals(12, cfg.retention.auto.keepLast)
		assertEquals(false, cfg.retention.preRestore.unlimited)
		assertEquals(5, cfg.retention.preRestore.keepLast)
		assertEquals(false, cfg.retention.manual.unlimited)
		assertEquals(3, cfg.retention.manual.keepLast)
		assertEquals(0, cfg.retention.manual.keepHourly)
		assertEquals(7, cfg.retention.manual.keepDaily)
	}

	@Test
	fun `nullable and zero restartExitCode disable override while omission keeps default 42`() {
		val omitted = ModConfig.parseJsonc("""{ "restore": { "countdownSeconds": 15 } }""")
		assertEquals(42, omitted.restore.restartExitCode)

		val explicitNull = ModConfig.parseJsonc("""{ "restore": { "restartExitCode": null } }""")
		assertNull(explicitNull.restore.restartExitCode)

		val explicitZero = ModConfig.parseJsonc("""{ "restore": { "restartExitCode": 0 } }""")
		assertNull(explicitZero.restore.restartExitCode)

		val explicitCustom = ModConfig.parseJsonc("""{ "restore": { "restartExitCode": 75 } }""")
		assertEquals(75, explicitCustom.restore.restartExitCode)
	}

	@Test
	fun `dailyPruneTime handles null empty and invalid strings gracefully`() {
		val disabledNull = ModConfig.parseJsonc("""{ "retention": { "dailyPruneTime": null } }""")
		assertNull(disabledNull.retention.dailyPruneTime)
		assertNull(disabledNull.retention.parseDailyPruneTime())

		val disabledEmpty = ModConfig.parseJsonc("""{ "retention": { "dailyPruneTime": "" } }""")
		assertNull(disabledEmpty.retention.dailyPruneTime)

		val invalid = ModConfig.parseJsonc("""{ "retention": { "dailyPruneTime": "99:99" } }""")
		assertNull(invalid.retention.dailyPruneTime)
		assertNull(invalid.retention.parseDailyPruneTime())
	}

	@Test
	fun `ServerTranslator renders en_us and zh_cn with placeholder substitution and fallback`() {
		val en = ServerTranslator.load("en_us")
		assertEquals("en_us", en.activeLocale)
		assertEquals("Snapshot #42 created (15 ms).", en.raw("cmd.create.success", 42, 15))

		val zh = ServerTranslator.load("zh-CN")
		assertEquals("zh_cn", zh.activeLocale)
		assertEquals("已创建快照 #42（耗时 15 ms）。", zh.raw("cmd.create.success", 42, 15))

		val fallback = ServerTranslator.load("fr_FR")
		assertEquals("en_us", fallback.activeLocale)
		assertEquals("Snapshot #7 deleted.", fallback.raw("cmd.delete.success", 7))

		// Single-pass placeholder substitution: user args containing {1}, {0}, $0, \1 must NOT be re-expanded!
		val singlePass = ServerTranslator.substitute(
			"#{0} [{1}] {2} - {3}",
			arrayOf("{1} {3}", "Manual", "\$0\\1", "note {0}"),
		)
		assertEquals("#{1} {3} [Manual] \$0\\1 - note {0}", singlePass)
	}

	@Test
	fun `JSONC supports line comments block comments and trailing commas via kotlinx serialization`() {
		val cfg = ModConfig.parseJsonc(
			"""
			{
			  // Line comment
			  "language": "zh_cn",
			  /* Block comment
			     spanning multiple lines */
			  "schedule": {
			    "intervalMinutes": 15,
			    "snapshotOnShutdown": true,
			  },
			}
			""".trimIndent()
		)
		assertEquals("zh_cn", cfg.language)
		assertEquals(15, cfg.schedule.intervalMinutes)
		assertTrue(cfg.schedule.snapshotOnShutdown)
	}

	@Test
	fun `en_us and zh_cn language tables have exact key parity and match production references`() {
		val cl = ServerTranslator::class.java.classLoader
		val enKeys = ServerTranslator.loadTable("en_us", cl)?.keys
		val zhKeys = ServerTranslator.loadTable("zh_cn", cl)?.keys
		assertNotNull(enKeys)
		assertNotNull(zhKeys)
		assertEquals(enKeys, zhKeys, "en_us.json and zh_cn.json translation keys must match exactly")

		val kotlinRoot = Path.of("src/main/kotlin")
		assertTrue(Files.isDirectory(kotlinRoot), "Expected production Kotlin source directory at $kotlinRoot")
		val keyRegex = Regex("\"((?:prefix|(?:trigger|creator|state|time|badge|hint|btn|cmd|info|status|alert)\\.[a-z0-9_.]+))\"")
		val referencedKeys = linkedSetOf<String>()
		Files.walk(kotlinRoot).use { stream ->
			stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { file ->
				val text = Files.readString(file)
				for (m in keyRegex.findAll(text)) {
					referencedKeys.add(m.groupValues[1])
				}
			}
		}
		val missingFromLang = referencedKeys - enKeys!!
		val unusedInCode = enKeys - referencedKeys
		assertEquals(emptySet<String>(), missingFromLang, "Production code references missing translation keys")
		assertEquals(emptySet<String>(), unusedInCode, "Translation tables contain unused orphan keys")
	}

	@Test
	fun `ServerTranslator formats relative ages and durations cleanly in en_us and zh_cn`() {
		val en = ServerTranslator.load("en_us")
		val zh = ServerTranslator.load("zh_cn")
		val baseMs = 1_700_000_000_000L

		assertEquals("just now", en.formatRelativeAge(baseMs + 15_000L, baseMs))
		assertEquals("刚刚", zh.formatRelativeAge(baseMs + 15_000L, baseMs))

		assertEquals("5m ago", en.formatRelativeAge(baseMs + 300_000L, baseMs))
		assertEquals("5分钟前", zh.formatRelativeAge(baseMs + 300_000L, baseMs))

		assertEquals("2h ago", en.formatRelativeAge(baseMs + 7_200_000L, baseMs))
		assertEquals("2小时前", zh.formatRelativeAge(baseMs + 7_200_000L, baseMs))

		assertEquals("1h 30m ago", en.formatRelativeAge(baseMs + 5_400_000L, baseMs))
		assertEquals("1小时30分前", zh.formatRelativeAge(baseMs + 5_400_000L, baseMs))

		assertEquals("3d ago", en.formatRelativeAge(baseMs + 3 * 86_400_000L, baseMs))
		assertEquals("3天前", zh.formatRelativeAge(baseMs + 3 * 86_400_000L, baseMs))

		// Adaptive list timestamps across all calendar tiers
		val zone = ZoneId.of("Asia/Shanghai")
		fun epochMs(y: Int, m: Int, d: Int, h: Int, min: Int, sec: Int = 0): Long =
			ZonedDateTime.of(y, m, d, h, min, sec, 0, zone).toInstant().toEpochMilli()

		val now = epochMs(2026, 12, 2, 21, 47, 30)
		assertEquals("21:47", zh.formatClockTime(now, zone))
		assertEquals("刚刚", zh.formatListTimestamp(now, epochMs(2026, 12, 2, 21, 47, 0), zone))
		assertEquals("just now", en.formatListTimestamp(now, epochMs(2026, 12, 2, 21, 47, 0), zone))
		assertEquals("12分钟前", zh.formatListTimestamp(now, epochMs(2026, 12, 2, 21, 35, 30), zone))
		assertEquals("12m ago", en.formatListTimestamp(now, epochMs(2026, 12, 2, 21, 35, 30), zone))
		assertEquals("今天 20:15", zh.formatListTimestamp(now, epochMs(2026, 12, 2, 20, 15, 0), zone))
		assertEquals("Today 20:15", en.formatListTimestamp(now, epochMs(2026, 12, 2, 20, 15, 0), zone))
		assertEquals("昨天 15:00", zh.formatListTimestamp(now, epochMs(2026, 12, 1, 15, 0, 0), zone))
		assertEquals("Yesterday 15:00", en.formatListTimestamp(now, epochMs(2026, 12, 1, 15, 0, 0), zone))
		assertEquals("11-28 09:05", zh.formatListTimestamp(now, epochMs(2026, 11, 28, 9, 5, 0), zone))
		assertEquals("11-28 09:05", en.formatListTimestamp(now, epochMs(2026, 11, 28, 9, 5, 0), zone))
		assertEquals("2026-03-01", zh.formatListTimestamp(now, epochMs(2026, 3, 1, 10, 0, 0), zone))
		assertEquals("2025-12-31", zh.formatListTimestamp(now, epochMs(2025, 12, 31, 23, 59, 0), zone))
		assertEquals("2025-12-31", en.formatListTimestamp(now, epochMs(2025, 12, 31, 23, 59, 0), zone))

		// Midnight, New Year, and 180-day rolling window boundary edge cases
		val afterMidnight = epochMs(2026, 1, 1, 0, 20, 0)
		assertEquals("30分钟前", zh.formatListTimestamp(afterMidnight, epochMs(2025, 12, 31, 23, 50, 0), zone))
		assertEquals("昨天 22:30", zh.formatListTimestamp(afterMidnight, epochMs(2025, 12, 31, 22, 30, 0), zone))
		assertEquals("Yesterday 22:30", en.formatListTimestamp(afterMidnight, epochMs(2025, 12, 31, 22, 30, 0), zone))
		assertEquals("12-30 15:00", zh.formatListTimestamp(afterMidnight, epochMs(2025, 12, 30, 15, 0, 0), zone))
		assertEquals("12-30 15:00", en.formatListTimestamp(afterMidnight, epochMs(2025, 12, 30, 15, 0, 0), zone))
		assertEquals("07-05 15:00", zh.formatListTimestamp(afterMidnight, epochMs(2025, 7, 5, 15, 0, 0), zone))
		assertEquals("2025-07-04", zh.formatListTimestamp(afterMidnight, epochMs(2025, 7, 4, 15, 0, 0), zone))
		// Clock skew backwards (target slightly in the future) falls back cleanly to calendar time
		assertEquals("今天 22:10", zh.formatListTimestamp(now, epochMs(2026, 12, 2, 22, 10, 0), zone))
		assertEquals("12-05 10:00", zh.formatListTimestamp(now, epochMs(2026, 12, 5, 10, 0, 0), zone))
		assertEquals("2027-01-02", zh.formatListTimestamp(now, epochMs(2027, 1, 2, 10, 0, 0), zone))

		assertEquals("45s", en.formatDurationSeconds(45L))
		assertEquals("45秒", zh.formatDurationSeconds(45L))
		assertEquals("12m 30s", en.formatDurationSeconds(750L))
		assertEquals("12分 30秒", zh.formatDurationSeconds(750L))
		assertEquals("2h 15m", en.formatDurationSeconds(8100L))
		assertEquals("2小时 15分", zh.formatDurationSeconds(8100L))
	}

	@Test
	fun `ServerTranslator formats creators trigger tags styled helpers and button serialization cleanly`() {
		val en = ServerTranslator.load("en_us")
		val zh = ServerTranslator.load("zh_cn")

		fun meta(trigger: SnapshotTrigger, initiatorName: String, restoreTargetId: Long? = null) = SnapshotMeta(
			id = 10L,
			dirName = "000010_20261201-000000_${trigger.dirSlug}",
			createdAtEpochMs = 1_700_000_000_000L,
			trigger = trigger,
			pinned = false,
			note = "",
			restoreTargetId = restoreTargetId,
			mcVersion = "26.3",
			levelName = "world",
			subvolId = 266L,
			subvolUuid = "00000000-0000-0000-0000-000000000001",
			initiatorName = initiatorName,
		)

		// Enum-based creator formatting for automatic triggers vs verbatim initiatorName for manual/pre-restore
		assertEquals("Scheduler", en.formatCreator(meta(SnapshotTrigger.SCHEDULED, "Scheduler")))
		assertEquals("定时任务", zh.formatCreator(meta(SnapshotTrigger.SCHEDULED, "Scheduler")))
		assertEquals("开服自动", zh.formatCreator(meta(SnapshotTrigger.STARTUP, "Startup")))
		assertEquals("关服自动", zh.formatCreator(meta(SnapshotTrigger.SHUTDOWN, "Shutdown")))
		assertEquals("Server", zh.formatCreator(meta(SnapshotTrigger.MANUAL, "Server")))
		assertEquals("Rcon", en.formatCreator(meta(SnapshotTrigger.MANUAL, "Rcon")))
		assertEquals("Alice", zh.formatCreator(meta(SnapshotTrigger.PRE_RESTORE, "Alice", restoreTargetId = 5L)))

		// Compact list trigger tag vs rich hover trigger tag & info trigger value
		val preWithTarget = meta(SnapshotTrigger.PRE_RESTORE, "Alice", restoreTargetId = 12L)
		val preNoTarget = meta(SnapshotTrigger.PRE_RESTORE, "Alice", restoreTargetId = null)
		assertEquals("回档", zh.formatListTriggerTag(preWithTarget))
		assertEquals("Pre-Restore", en.formatListTriggerTag(preWithTarget))
		assertEquals("回档", zh.formatListTriggerTag(preNoTarget))
		assertEquals("定时", zh.formatListTriggerTag(meta(SnapshotTrigger.SCHEDULED, "Scheduler")))

		assertEquals("回档保护 → #12", zh.formatHoverTriggerTag(preWithTarget))
		assertEquals("Pre-Restore → #12", en.formatHoverTriggerTag(preWithTarget))
		assertEquals("回档保护", zh.formatHoverTriggerTag(preNoTarget))
		assertEquals("Pre-Restore", en.formatHoverTriggerTag(preNoTarget))
		assertEquals("定时", zh.formatHoverTriggerTag(meta(SnapshotTrigger.SCHEDULED, "Scheduler")))

		val zhInfoTrigger = zh.formatInfoTriggerValue(preWithTarget)
		assertEquals("回档保护（目标 #12）", zhInfoTrigger.string)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.WHITE), zhInfoTrigger.style.color)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.GRAY), zhInfoTrigger.siblings.single().style.color)
		assertEquals("Pre-Restore (target #12)", en.formatInfoTriggerValue(preWithTarget).string)
		assertEquals("回档保护", zh.formatInfoTriggerValue(preNoTarget).string)

		// notice / labeled / twoLineHover color hierarchy
		val noticeComp = zh.notice("cmd.list.empty")
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.AQUA), noticeComp.style.color)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.WHITE), noticeComp.siblings.single().style.color)

		val labeledComp = zh.labeled("info.label.creator", Component.literal("Alice").withStyle(ChatFormatting.WHITE))
		assertEquals("  创建来源：Alice", labeledComp.string)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.GRAY), labeledComp.style.color)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.WHITE), labeledComp.siblings.single().style.color)

		val hoverComp = zh.twoLineHover("btn.create_hover", "btn.create_hover_sub")
		assertEquals("点击将命令填入聊天栏，按回车创建\n如需备注可以直接在命令后面输入", hoverComp.string)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.WHITE), hoverComp.style.color)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.GRAY), hoverComp.siblings.last().style.color)

		// Optional hovers & unset (null) `bold` field on non-bold buttons (avoids serializing `bold: 0b`)
		val noHoverBtn = zh.runButton("btn.info", "/snap info 1", ChatFormatting.AQUA)
		assertNull(noHoverBtn.style.hoverEvent)
		assertNotNull(noHoverBtn.style.clickEvent)
		assertFalse(noHoverBtn.style.isBold)
		assertTrue(
			noHoverBtn.style.applyTo(Style.EMPTY.withBold(true)).isBold,
			"Non-bold buttons must leave Style.bold null rather than Boolean.FALSE",
		)
		assertEquals(
			Style.EMPTY.withColor(ChatFormatting.AQUA).withClickEvent(ClickEvent.RunCommand("/snap info 1")),
			noHoverBtn.style,
		)

		val boldBtn = zh.runButton("cmd.restore.confirm_button", "/snap restore confirm 1", ChatFormatting.RED, bold = true)
		assertTrue(boldBtn.style.isBold)

		val suggestNoHover = zh.suggestButton("btn.prune", "/snap prune", ChatFormatting.YELLOW)
		assertNull(suggestNoHover.style.hoverEvent)
		assertNotNull(suggestNoHover.style.clickEvent)
		assertTrue(
			suggestNoHover.style.applyTo(Style.EMPTY.withBold(true)).isBold,
			"Non-bold suggestButton must leave Style.bold null rather than Boolean.FALSE",
		)

		val suggestWithHover = zh.suggestButton("btn.prune", "/snap prune", ChatFormatting.YELLOW, hover = zh.literal("hint.suggest_enter"))
		assertNotNull(suggestWithHover.style.hoverEvent)

		val disabledBtn = zh.disabledButton("btn.icon.delete", zh.literal("btn.icon.delete_pinned_hover"))
		assertNull(disabledBtn.style.clickEvent)
		assertNotNull(disabledBtn.style.hoverEvent)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.DARK_GRAY), disabledBtn.style.color)
	}
}
