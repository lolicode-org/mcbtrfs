package org.lolicode.mcbtrfs

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.ParseResults
import com.mojang.brigadier.builder.ArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.builder.RequiredArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.exceptions.CommandSyntaxException
import com.mojang.brigadier.suggestion.SuggestionProvider
import com.mojang.brigadier.suggestion.Suggestions
import com.mojang.brigadier.suggestion.SuggestionsBuilder
import com.mojang.brigadier.tree.ArgumentCommandNode
import com.mojang.brigadier.tree.CommandNode
import com.mojang.brigadier.tree.LiteralCommandNode
import com.mojang.brigadier.tree.RootCommandNode
import org.lolicode.mcbtrfs.command.CreatorQueryParseResult
import org.lolicode.mcbtrfs.command.SearchQueryParseResult
import org.lolicode.mcbtrfs.command.SnapshotCommandAdapter
import org.lolicode.mcbtrfs.command.SnapshotCommandNodeInspector
import org.lolicode.mcbtrfs.command.SnapshotCommands
import org.lolicode.mcbtrfs.command.SnapshotListFilter
import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.config.ScheduleConfig
import org.lolicode.mcbtrfs.config.StorageConfig
import org.lolicode.mcbtrfs.core.QuiesceSnapshotTimings
import org.lolicode.mcbtrfs.core.SnapshotCoordinator
import org.lolicode.mcbtrfs.core.SpaceMonitor
import org.lolicode.mcbtrfs.core.WorldQuiescer
import org.lolicode.mcbtrfs.i18n.ServerTranslator
import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.FsInfo
import org.lolicode.mcbtrfs.nativefs.SpaceGroupInfo
import org.lolicode.mcbtrfs.nativefs.SpaceReport
import org.lolicode.mcbtrfs.nativefs.SubvolInfo
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.arguments.SerializableArgument
import net.minecraft.commands.suggestions.AskServer
import net.minecraft.commands.suggestions.CustomSuggestion
import net.minecraft.commands.suggestions.SuggestionContext
import net.minecraft.core.HolderLookup
import net.minecraft.core.Registry
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.TextColor
import net.minecraft.network.protocol.game.ClientboundCommandsPacket
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.permissions.PermissionProviderCheck
import net.minecraft.server.permissions.PermissionSet
import net.minecraft.server.permissions.PermissionSetSupplier
import net.minecraft.world.entity.Entity
import net.minecraft.world.flag.FeatureFlagSet
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.Predicate
import java.util.stream.Stream

/**
 * Exercises the real production Brigadier tree built by [SnapshotCommands.buildRootNode],
 * verifying syntax, 7-node permission gates, mandatory `restore confirm <id>`, explicit `note clear <id>`,
 * `/snap dismiss`, and prefix/context-filtered `<id>` tab completion.
 */
class SnapshotCommandsBrigadierTest {
	private data class FakeSource(
		val view: Boolean = true,
		val create: Boolean = true,
		val note: Boolean = true,
		val pin: Boolean = true,
		val delete: Boolean = true,
		val restore: Boolean = true,
		val admin: Boolean = true,
		val name: String? = null,
	) : SuggestionContext {
		val any: Boolean get() = view || create || note || pin || delete || restore || admin

		override fun permissions(): PermissionSet = PermissionSet.NO_PERMISSIONS
		override fun enabledFeatures(): FeatureFlagSet = FeatureFlagSet.of()
		override fun onlinePlayerNames(): Collection<String> = emptyList()
		override fun allTeams(): Collection<String> = emptyList()
		override fun availableSounds(): Stream<Identifier> = Stream.empty()
		override fun availablePostEffects(): Stream<Identifier> = Stream.empty()
		override fun server(): MinecraftServer? = null
		override fun level(): Level? = null
		override fun levels(): Set<ResourceKey<Level>> = emptySet()
		override fun entity(): Entity? = null
		override fun position(): Vec3 = Vec3.ZERO
		override fun holderLookups(): HolderLookup.Provider = HolderLookup.Provider.create(Stream.empty())
		override fun suggestObjectiveNames(context: CommandContext<*>, builder: SuggestionsBuilder): CompletableFuture<Suggestions> =
			builder.buildFuture()
		override fun customSuggestion(context: CommandContext<*>): CompletableFuture<Suggestions> = Suggestions.empty()
		override fun <E : Any> suggestRegistryElements(
			context: CommandContext<*>,
			key: ResourceKey<out Registry<out E>>,
			elements: SuggestionContext.ElementSuggestionType,
			builder: SuggestionsBuilder,
			filter: Predicate<E>,
		): CompletableFuture<Suggestions> = builder.buildFuture()
	}

	private data class ParsedCreate(val pinned: Boolean, val note: String)
	private data class ParsedNoteSet(val id: Long, val note: String)
	private data class ParsedList(val filter: SnapshotListFilter, val page: Int)
	private data class ParsedSearch(val query: String, val page: Int)

	private open class BaseFakeAdapter(
		private val coord: SnapshotCoordinator? = null,
	) : SnapshotCommandAdapter<FakeSource> {
		override fun requireUseAny(): Predicate<FakeSource> = Predicate { it.any }
		override fun requireView(): Predicate<FakeSource> = Predicate { it.view }
		override fun requireCreate(): Predicate<FakeSource> = Predicate { it.create }
		override fun requireNote(): Predicate<FakeSource> = Predicate { it.note }
		override fun requirePin(): Predicate<FakeSource> = Predicate { it.pin }
		override fun requireDelete(): Predicate<FakeSource> = Predicate { it.delete }
		override fun requireRestore(): Predicate<FakeSource> = Predicate { it.restore }
		override fun requireAdmin(): Predicate<FakeSource> = Predicate { it.admin }

		override fun serverOnlySuggestion(
			provider: (callerName: String?, builder: SuggestionsBuilder) -> CompletableFuture<Suggestions>,
		): SuggestionProvider<FakeSource> = SuggestionProvider { ctx, builder ->
			provider(ctx.source.name, builder)
		}

		override fun coordinator(): SnapshotCoordinator? = coord

		override fun onHelp(source: FakeSource) = 1
		override fun onCreate(source: FakeSource, pinned: Boolean, note: String) = 1
		override fun onList(source: FakeSource, filter: SnapshotListFilter, page: Int) = 1
		override fun onSearch(source: FakeSource, rawQuery: String, page: Int) = 1
		override fun onInfo(source: FakeSource, id: Long) = 1
		override fun onDelete(source: FakeSource, id: Long) = 1
		override fun onPin(source: FakeSource, id: Long, pinned: Boolean) = 1
		override fun onNoteSet(source: FakeSource, id: Long, rawNote: String) = 1
		override fun onNoteClear(source: FakeSource, id: Long) = 1
		override fun onPrune(source: FakeSource) = 1
		override fun onRestoreRequest(source: FakeSource, id: Long) = 1
		override fun onRestoreConfirm(source: FakeSource, id: Long) = 1
		override fun onRestoreCancel(source: FakeSource) = 1
		override fun onStatus(source: FakeSource) = 1
		override fun onDismiss(source: FakeSource) = 1
		override fun onReload(source: FakeSource) = 1
	}

	@Test
	fun `production Brigadier tree enforces 7-node permissions note clear restore confirm id and dismiss`(@TempDir tmp: Path) {
		val coord = createSeededCoordinator(tmp)
		try {
			var helpCalls = 0
			var lastCreate: ParsedCreate? = null
			var lastNoteSet: ParsedNoteSet? = null
			var lastNoteClearId: Long? = null
			var lastDeleteId: Long? = null
			var lastPin: Pair<Long, Boolean>? = null
			var lastRestoreRequestId: Long? = null
			var lastRestoreConfirmId: Long? = null
			var cancelCalls = 0
			var dismissCalls = 0
			var pruneCalls = 0
			var reloadCalls = 0

			val adapter = object : BaseFakeAdapter(coord) {
				override fun onHelp(source: FakeSource) = 1.also { helpCalls++ }
				override fun onCreate(source: FakeSource, pinned: Boolean, note: String) =
					1.also { lastCreate = ParsedCreate(pinned, note) }
				override fun onDelete(source: FakeSource, id: Long) = 1.also { lastDeleteId = id }
				override fun onPin(source: FakeSource, id: Long, pinned: Boolean) = 1.also { lastPin = id to pinned }
				override fun onNoteSet(source: FakeSource, id: Long, rawNote: String) =
					1.also { lastNoteSet = ParsedNoteSet(id, rawNote) }
				override fun onNoteClear(source: FakeSource, id: Long) = 1.also { lastNoteClearId = id }
				override fun onPrune(source: FakeSource) = 1.also { pruneCalls++ }
				override fun onRestoreRequest(source: FakeSource, id: Long) = 1.also { lastRestoreRequestId = id }
				override fun onRestoreConfirm(source: FakeSource, id: Long) = 1.also { lastRestoreConfirmId = id }
				override fun onRestoreCancel(source: FakeSource) = 1.also { cancelCalls++ }
				override fun onDismiss(source: FakeSource) = 1.also { dismissCalls++ }
				override fun onReload(source: FakeSource) = 1.also { reloadCalls++ }
			}

			val dispatcher = CommandDispatcher<FakeSource>()
			dispatcher.register(SnapshotCommands.buildRootNode("snap", adapter))

			val fullAdmin = FakeSource()
			val regularPlayerWithCreate = FakeSource(
				view = true,
				create = true,
				note = false,
				pin = false,
				delete = false,
				restore = false,
				admin = false,
			)

			// 1. /snap and /snap help
			dispatcher.execute("snap", fullAdmin)
			dispatcher.execute("snap help", fullAdmin)
			assertEquals(2, helpCalls)

			// 2. /snap create [--pinned] [note] and `--pinned` gated by `pin` permission
			dispatcher.execute("snap create", regularPlayerWithCreate)
			assertEquals(ParsedCreate(false, ""), lastCreate)

			dispatcher.execute("snap create before dragon fight", regularPlayerWithCreate)
			assertEquals(ParsedCreate(false, "before dragon fight"), lastCreate)

			// Regular player WITHOUT `pin`:
			// - `canUse` on `--pinned` node is false (so Minecraft's SuggestionBox.toPacket strips it from client tab-completion)
			// - Executing `/snap create --pinned` is rejected outright by Brigadier (since getRelevantNodes matches literal `--pinned` and fails `canUse`)
			// - Privileged subcommands (`pin`, `note`, `delete`, `restore`, `prune`, `dismiss`, `reload`) are all blocked
			val createNode = dispatcher.root.getChild("snap").getChild("create")
			val pinnedNode = createNode.getChild("--pinned")
			assertFalse(pinnedNode.canUse(regularPlayerWithCreate), "Players without pin permission must fail canUse on --pinned")
			assertTrue(pinnedNode.canUse(fullAdmin), "Admins with pin permission must pass canUse on --pinned")

			for (forbidden in listOf(
				"snap create --pinned",
				"snap create --pinned sneaky",
				"snap pin 2",
				"snap unpin 1",
				"snap note 2 hi",
				"snap note clear 1",
				"snap delete 2",
				"snap restore 2",
				"snap prune",
				"snap dismiss",
				"snap reload",
			)) {
				assertThrows(CommandSyntaxException::class.java, { dispatcher.execute(forbidden, regularPlayerWithCreate) }, "Expected '$forbidden' to be rejected")
			}

			val adminCreateSuggest = suggest(dispatcher, "snap create ", fullAdmin)
			assertTrue("--pinned" in adminCreateSuggest, "Admins with pin permission must see --pinned suggestion")

			dispatcher.execute("snap create --pinned", fullAdmin)
			assertEquals(ParsedCreate(true, ""), lastCreate)

			dispatcher.execute("snap create --pinned milestone archive", fullAdmin)
			assertEquals(ParsedCreate(true, "milestone archive"), lastCreate)

			// 3. /snap note <id> <note> & /snap note clear <id> (parameterless `/snap note 12` MUST NOT clear!)
			assertThrows(CommandSyntaxException::class.java) {
				dispatcher.execute("snap note 12", fullAdmin)
			}
			dispatcher.execute("snap note 12 updated multi word note", fullAdmin)
			assertEquals(ParsedNoteSet(12L, "updated multi word note"), lastNoteSet)

			dispatcher.execute("snap note clear 12", fullAdmin)
			assertEquals(12L, lastNoteClearId)

			// 4. /snap restore <id> | confirm <id> (mandatory!) | cancel
			assertThrows(CommandSyntaxException::class.java) {
				dispatcher.execute("snap restore confirm", fullAdmin)
			}
			dispatcher.execute("snap restore 2", fullAdmin)
			assertEquals(2L, lastRestoreRequestId)

			dispatcher.execute("snap restore confirm 2", fullAdmin)
			assertEquals(2L, lastRestoreConfirmId)

			dispatcher.execute("snap restore cancel", fullAdmin)
			assertEquals(1, cancelCalls)

			// 5. /snap dismiss, /snap prune, /snap reload (and legacy `/snap alert dismiss` no longer exists)
			assertThrows(CommandSyntaxException::class.java) {
				dispatcher.execute("snap alert dismiss", fullAdmin)
			}
			dispatcher.execute("snap dismiss", fullAdmin)
			assertEquals(1, dismissCalls)
			dispatcher.execute("snap prune", fullAdmin)
			assertEquals(1, pruneCalls)
			dispatcher.execute("snap reload", fullAdmin)
			assertEquals(1, reloadCalls)

			// 6. Strict numeric ID parsing rejects 0, negative, and path traversal
			dispatcher.execute("snap delete 2", fullAdmin)
			assertEquals(2L, lastDeleteId)
			dispatcher.execute("snap pin 2", fullAdmin)
			assertEquals(2L to true, lastPin)
			assertThrows(CommandSyntaxException::class.java) { dispatcher.execute("snap delete 0", fullAdmin) }
			assertThrows(CommandSyntaxException::class.java) { dispatcher.execute("snap delete -5", fullAdmin) }
			assertThrows(CommandSyntaxException::class.java) { dispatcher.execute("snap delete ../etc/passwd", fullAdmin) }

			// 7. Prefix-filtered and context-filtered `<id>` tab completion:
			// Seeded catalog has: #1 (pinned, with note), #2 (unpinned, no note), #12 (unpinned, with note)
			// Stage a pending restore on #2 to verify `delete` and `restore confirm` suggestions!
			coord.requestRestore(2L, UUID.randomUUID(), "Alice")

			assertEquals(listOf("1", "2", "12"), suggest(dispatcher, "snap info ", fullAdmin))
			assertEquals(listOf("12"), suggest(dispatcher, "snap info 1", fullAdmin), "Prefix '1' must filter out non-matching IDs and exact match '1'")
			assertEquals(listOf("2", "12"), suggest(dispatcher, "snap pin ", fullAdmin), "pin must only suggest unpinned IDs")
			assertEquals(listOf("1"), suggest(dispatcher, "snap unpin ", fullAdmin), "unpin must only suggest pinned IDs")
			assertEquals(listOf("12"), suggest(dispatcher, "snap delete ", fullAdmin), "delete must exclude pinned (#1) and pending-restore (#2) IDs")
			assertEquals(listOf("1", "12"), suggest(dispatcher, "snap note clear ", fullAdmin), "note clear must only suggest IDs with non-empty notes")
			assertEquals(listOf("2"), suggest(dispatcher, "snap restore confirm ", fullAdmin), "restore confirm must suggest only the pending restore target ID")
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `formatIdList and truncateNotePreview handle boundaries and surrogate pairs cleanly`() {
		assertEquals("#1, #2, #3", SnapshotCommands.formatIdList(listOf(1L, 2L, 3L)))
		assertEquals(
			"#1, #2, #3, #4, #5, #6, #7, #8, ...",
			SnapshotCommands.formatIdList(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L)),
		)

		assertEquals("short note", SnapshotCommands.truncateNotePreview("short note", maxChars = 20))
		assertEquals("123456789…", SnapshotCommands.truncateNotePreview("1234567890123", maxChars = 10))

		// Emoji "\uD83D\uDC09" spanning cut boundary must not leave an unpaired high surrogate before '…'
		val withEmoji = "12345678\uD83D\uDC09end"
		val truncated = SnapshotCommands.truncateNotePreview(withEmoji, maxChars = 10)
		assertEquals("12345678…", truncated)
		assertFalse(truncated.any { Character.isHighSurrogate(it) })
	}

	@Test
	fun `buildSpaceHover adapts cleanly when totalBytes is zero or metadata block groups are mixed or absent`() {
		val en = ServerTranslator.load("en_us")
		val zh = ServerTranslator.load("zh_cn")
		val cfg = StorageConfig(warnFreeSpaceGiB = 10.0, minFreeSpaceGiB = 5.0)
		val giB = 1024L * 1024L * 1024L
		val miB = 1024L * 1024L

		// 1. Standard Btrfs with dedicated metadata chunks
		val dedicatedReport = SpaceReport(
			usableBytes = 80L * giB,
			totalBytes = 100L * giB,
			groups = listOf(
				SpaceGroupInfo(BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA, 40L * giB, 20L * giB),
				SpaceGroupInfo(BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA, 2048L * miB, 512L * miB),
			),
		)
		val dedicatedEval = SpaceMonitor.evaluateReport(dedicatedReport, cfg)
		val enFull = SnapshotCommands.buildSpaceHover(en, dedicatedEval, cfg).string
		assertTrue(enFull.contains("80.0 GiB / 100.0 GiB total"))
		assertTrue(enFull.contains("Metadata free: 1536 MiB / 2048 MiB"))
		assertTrue(enFull.contains("Thresholds: warn < 10.0 GiB, critical < 5.0 GiB"))

		// 2. totalBytes == 0L and empty groups -> must omit "0.0 GiB total" and "0 MiB / 0 MiB"
		val minimalEval = SpaceMonitor.evaluateReport(SpaceReport(usableBytes = 50L * giB, totalBytes = 0L, groups = emptyList()), cfg)
		val enMinimal = SnapshotCommands.buildSpaceHover(en, minimalEval, cfg).string
		val zhMinimal = SnapshotCommands.buildSpaceHover(zh, minimalEval, cfg).string
		assertFalse(enMinimal.contains("total"), "Should omit total GiB when totalBytes == 0: $enMinimal")
		assertFalse(enMinimal.contains("Metadata"), "Should omit metadata line when metadataTotalBytes == 0: $enMinimal")
		assertFalse(zhMinimal.contains("总容量"), "Should omit total GiB in zh_cn when totalBytes == 0: $zhMinimal")
		assertFalse(zhMinimal.contains("元数据"), "Should omit metadata line in zh_cn when metadataTotalBytes == 0: $zhMinimal")

		// 3. Mixed data+metadata block group (--mixed) -> must omit misleading separate metadata line
		val mixedReport = SpaceReport(
			usableBytes = 12L * giB,
			totalBytes = 16L * giB,
			groups = listOf(
				SpaceGroupInfo(BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA or BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA, 16L * giB, 4L * giB),
			),
		)
		val mixedEval = SpaceMonitor.evaluateReport(mixedReport, cfg)
		val enMixed = SnapshotCommands.buildSpaceHover(en, mixedEval, cfg).string
		assertTrue(enMixed.contains("12.0 GiB / 16.0 GiB total"))
		assertFalse(enMixed.contains("Metadata"), "Should omit separate metadata line on mixed-bg Btrfs: $enMixed")
	}

	@Test
	fun `buildListHoverCard renders aligned labels styles and pre-restore target details cleanly`() {
		val en = ServerTranslator.load("en_us")
		val zh = ServerTranslator.load("zh_cn")
		val scheduledMeta = SnapshotMeta(
			id = 12L,
			dirName = "000012_20261201-113000_auto",
			createdAtEpochMs = 1_700_000_000_000L,
			trigger = SnapshotTrigger.SCHEDULED,
			pinned = true,
			note = "",
			mcVersion = "26.3",
			levelName = "world",
			subvolId = 268L,
			subvolUuid = UUID.randomUUID().toString(),
			initiatorUuid = null,
			initiatorName = "Scheduler",
			saveDurationMs = 38L,
			ioctlDurationMs = 4L,
		)

		val zhCardComp = SnapshotCommands.buildListHoverCard(
			tr = zh,
			entry = scheduledMeta,
			triggerTag = zh.formatHoverTriggerTag(scheduledMeta),
			exactTs = "2026-12-01 19:30:00",
			relTs = "5分钟前",
		)
		val zhCard = zhCardComp.string
		assertTrue(zhCard.contains("快照 #12 [定时]"))
		assertTrue(zhCard.contains("创建时间：2026-12-01 19:30:00（5分钟前）"))
		assertTrue(zhCard.contains("创建来源：定时任务"))
		assertTrue(zhCard.contains("保护状态：已固定"))
		assertTrue(zhCard.contains("快照耗时：42 ms（保存存档 38 ms + 创建快照 4 ms）"))
		assertTrue(zhCard.contains("快照备注：（无）"))
		assertTrue(zhCard.contains("点击查看详情"))

		// Verify compact node layout (no standalone "\n" siblings) and color hierarchy
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.GOLD), zhCardComp.style.color)
		assertFalse(zhCardComp.siblings.any { it.string == "\n" }, "Newlines must be merged into label nodes to minimize DFU serialization")
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.GRAY), zhCardComp.siblings[0].style.color)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.WHITE), zhCardComp.siblings[1].style.color)
		assertTrue(zhCardComp.siblings.any { it.string == "已固定" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.YELLOW) })
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.AQUA), zhCardComp.siblings.last().style.color)

		val enCard = SnapshotCommands.buildListHoverCard(
			tr = en,
			entry = scheduledMeta,
			triggerTag = en.formatHoverTriggerTag(scheduledMeta),
			exactTs = "2026-12-01 19:30:00",
			relTs = "5m ago",
		).string
		assertTrue(enCard.contains("Snapshot #12 [Scheduled]"))
		assertTrue(enCard.contains("Creator: Scheduler"))
		assertTrue(enCard.contains("Protection: Pinned"))
		assertTrue(enCard.contains("Click to view details"))

		// Unpinned PRE_RESTORE snapshot with structured restoreTargetId and custom user note
		val preRestoreMeta = SnapshotMeta(
			id = 10L,
			dirName = "000010_20261201-110000_pre-restore",
			createdAtEpochMs = 1_700_000_000_000L,
			trigger = SnapshotTrigger.PRE_RESTORE,
			pinned = false,
			note = "坏档留存",
			restoreTargetId = 5L,
			mcVersion = "26.3",
			levelName = "world",
			subvolId = 266L,
			subvolUuid = UUID.randomUUID().toString(),
			initiatorUuid = UUID.randomUUID().toString(),
			initiatorName = "Alice",
			saveDurationMs = 0L,
			ioctlDurationMs = 0L,
		)
		val preZhComp = SnapshotCommands.buildListHoverCard(
			tr = zh,
			entry = preRestoreMeta,
			triggerTag = zh.formatHoverTriggerTag(preRestoreMeta),
			exactTs = "2026-12-01 19:00:00",
			relTs = "1小时30分前",
		)
		val preZh = preZhComp.string
		assertTrue(preZh.contains("快照 #10 [回档保护 → #5]"))
		assertTrue(preZh.contains("创建时间：2026-12-01 19:00:00（1小时30分前）"))
		assertTrue(preZh.contains("创建来源：Alice"))
		assertTrue(preZh.contains("保护状态：未固定"))
		assertTrue(preZh.contains("快照备注：坏档留存"))
		assertTrue(preZhComp.siblings.any { it.string == "未固定" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.WHITE) })
		assertTrue(preZhComp.siblings.any { it.string == "坏档留存" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.WHITE) })

		val preEn = SnapshotCommands.buildListHoverCard(
			tr = en,
			entry = preRestoreMeta,
			triggerTag = en.formatHoverTriggerTag(preRestoreMeta),
			exactTs = "2026-12-01 19:00:00",
			relTs = "1h 30m ago",
		).string
		assertTrue(preEn.contains("Snapshot #10 [Pre-Restore → #5]"))
		assertTrue(preEn.contains("Protection: Unpinned"))

		// Verify list entry body keeps compact trigger tag, crisp white timestamp & note, and gray middle-dot separator
		val rowBody = SnapshotCommands.buildListEntryBody(
			tr = zh,
			entry = preRestoreMeta.copy(pinned = true),
			triggerTag = zh.formatListTriggerTag(preRestoreMeta),
			listTs = "昨天 19:00",
			pendingRestoreId = null,
			notePreview = "坏档留存",
			badgePinned = zh.literal("badge.pinned").withStyle(ChatFormatting.YELLOW),
			badgeRestore = zh.literal("badge.staged_restore").withStyle(ChatFormatting.RED),
		)
		assertEquals("#10 [回档] 昨天 19:00 [已固定] · 坏档留存", rowBody.string)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.AQUA), rowBody.style.color)
		assertTrue(rowBody.siblings.any { it.string == " [回档]" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.GRAY) })
		assertTrue(rowBody.siblings.any { it.string == " 昨天 19:00" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.WHITE) })
		assertTrue(rowBody.siblings.any { it.string == " · " && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.GRAY) })
		assertTrue(rowBody.siblings.any { it.string == "坏档留存" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.WHITE) })

		// Verify /snap status latest snapshot value retains full restore target tag and uses gray middle-dot separator
		val statusLatestZh = SnapshotCommands.buildStatusLatestValue(
			tr = zh,
			latest = preRestoreMeta,
			relTs = "1小时30分前",
			notePreview = "坏档留存",
		)
		assertEquals("#10 [回档保护 → #5] 1小时30分前 · 坏档留存", statusLatestZh.string)
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.AQUA), statusLatestZh.style.color)
		assertTrue(statusLatestZh.siblings.any { it.string == " [回档保护 → #5]" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.GRAY) })
		assertTrue(statusLatestZh.siblings.any { it.string == " 1小时30分前" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.WHITE) })
		assertTrue(statusLatestZh.siblings.any { it.string == " · " && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.GRAY) })
		assertTrue(statusLatestZh.siblings.any { it.string == "坏档留存" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.WHITE) })

		val statusLatestEn = SnapshotCommands.buildStatusLatestValue(
			tr = en,
			latest = preRestoreMeta,
			relTs = "1h 30m ago",
			notePreview = "before boss",
		)
		assertEquals("#10 [Pre-Restore → #5] 1h 30m ago · before boss", statusLatestEn.string)

		val statusLatestNoNote = SnapshotCommands.buildStatusLatestValue(
			tr = zh,
			latest = scheduledMeta,
			relTs = "5分钟前",
			notePreview = "",
		)
		assertEquals("#12 [定时] 5分钟前", statusLatestNoNote.string)
	}

	@Test
	fun `node inspector selectively clears restricted flags for safe button paths while keeping sensitive subcommands restricted`() {
		val adapter = BaseFakeAdapter()

		val serverDispatcher = CommandDispatcher<FakeSource>()
		serverDispatcher.register(SnapshotCommands.buildRootNode("snapshot", adapter))
		serverDispatcher.register(SnapshotCommands.buildRootNode("snap", adapter))
		serverDispatcher.register(
			LiteralArgumentBuilder.literal<FakeSource>("op")
				.requires { it.admin }
				.executes { 1 },
		)

		val noPermSource = FakeSource(
			view = false,
			create = false,
			note = false,
			pin = false,
			delete = false,
			restore = false,
			admin = false,
		)
		val vanillaInspector = object : ClientboundCommandsPacket.NodeInspector<FakeSource> {
			override fun isExecutable(node: CommandNode<out FakeSource>): Boolean = node.command != null

			@Suppress("UNCHECKED_CAST")
			override fun isRestricted(node: CommandNode<out FakeSource>): Boolean =
				!(node as CommandNode<FakeSource>).requirement.test(noPermSource)
		}

		// 1. Fast path: a player tree without `snap`/`snapshot` returns the original inspector untouched
		val nonSnapRoot = RootCommandNode<FakeSource>()
		nonSnapRoot.addChild(serverDispatcher.root.getChild("op"))
		assertSame(vanillaInspector, SnapshotCommandNodeInspector.wrap(nonSnapRoot, vanillaInspector))

		// 2. Full-admin tree: simulate Vanilla client's dual-source `verifyCommand` check
		val fullAdminRoot = pruneUsableCommands(serverDispatcher.root, FakeSource())
		val wrappedInspector = SnapshotCommandNodeInspector.wrap(fullAdminRoot, vanillaInspector)
		val clientDispatcher = buildSimulatedClientDispatcher(fullAdminRoot, wrappedInspector)

		// Safe/interactive button commands (both `/snap` and `/snapshot`) MUST NOT trigger confirmation popup
		for (unrestrictedCmd in listOf(
			"snap",
			"snap help",
			"snap list",
			"snap list 2",
			"snap list auto",
			"snap list auto 2",
			"snap list scheduled",
			"snap list startup",
			"snap list shutdown",
			"snap list manual 2",
			"snap list pre-restore",
			"snap list pinned",
			"snap list by Alice",
			"snap list by Alice 2",
			"snap search dragon fight",
			"snap search --page 2 dragon fight",
			"snap info 1",
			"snap status",
			"snap pin 2",
			"snap unpin 1",
			"snap note 1 restored note text",
			"snap note clear 1",
			"snap dismiss",
			"snap reload",
			"snap restore cancel",
			"snap restore confirm 2",
			"snapshot",
			"snapshot list",
			"snapshot list manual 2",
			"snapshot list by Alice",
			"snapshot search dragon",
			"snapshot search --page 2 dragon",
			"snapshot info 1",
			"snapshot status",
			"snapshot restore cancel",
			"snapshot restore confirm 2",
		)) {
			assertTrue(
				passesClientUnattendedCheck(clientDispatcher, unrestrictedCmd),
				"Expected '$unrestrictedCmd' to pass client unattended verification without popup",
			)
		}

		// Sensitive/suggest-only subcommands and unrelated admin commands MUST remain restricted (trigger popup)
		for (restrictedCmd in listOf(
			"snap create",
			"snap create before dragon",
			"snap create --pinned",
			"snap create --pinned archive",
			"snap delete 2",
			"snap prune",
			"snap restore 2",
			"snapshot create",
			"snapshot delete 2",
			"snapshot prune",
			"snapshot restore 2",
			"op",
		)) {
			assertTrue(
				isValidParse(clientDispatcher.parse(restrictedCmd, true)),
				"Expected '$restrictedCmd' to be syntactically valid for an authorized operator",
			)
			assertFalse(
				passesClientUnattendedCheck(clientDispatcher, restrictedCmd),
				"Expected '$restrictedCmd' to remain FLAG_RESTRICTED and require client confirmation",
			)
		}

		// 3. View-only player pruned tree (no restore/create/delete/admin children present)
		val viewOnlyRoot = pruneUsableCommands(
			serverDispatcher.root,
			FakeSource(view = true, create = false, note = false, pin = false, delete = false, restore = false, admin = false),
		)
		val viewClientDispatcher = buildSimulatedClientDispatcher(
			viewOnlyRoot,
			SnapshotCommandNodeInspector.wrap(viewOnlyRoot, vanillaInspector),
		)
		for (allowed in listOf(
			"snap",
			"snap help",
			"snap list",
			"snap list 1",
			"snap list manual",
			"snap list by Alice 2",
			"snap search boss",
			"snap search --page 2 boss",
			"snap info 1",
			"snap status",
		)) {
			assertTrue(passesClientUnattendedCheck(viewClientDispatcher, allowed), "Expected '$allowed' allowed for view-only player")
		}
		assertFalse(isValidParse(viewClientDispatcher.parse("snap restore confirm 1", true)))
		assertFalse(isValidParse(viewClientDispatcher.parse("snap pin 1", true)))
	}

	@Test
	fun `production SnapshotCommands register emits 26_4 serializable arguments server-only suggestions Fabric permission predicates and commands packet`() {
		val dispatcher = CommandDispatcher<CommandSourceStack>()
		SnapshotCommands.register(
			dispatcher = dispatcher,
			coordinatorProvider = { null },
			translatorProvider = { ServerTranslator.load("en_us") },
			reloadAction = { true },
		)

		val defaultRequirement = LiteralArgumentBuilder.literal<CommandSourceStack>("default_probe").requirement
		val noPermissionSource = PermissionSetSupplier { PermissionSet.NO_PERMISSIONS }
		var argumentCount = 0
		var suggestionCount = 0
		var customRequirementCount = 0

		fun inspectNode(node: CommandNode<CommandSourceStack>) {
			if (node !== dispatcher.root) {
				val req = node.requirement
				if (req !== defaultRequirement) {
					customRequirementCount++
					val isSupported = req is PermissionProviderCheck<*> ||
						req::class.java.name == "net.fabricmc.fabric.impl.permission.FabricPermissionCommandCheck"
					assertTrue(
						isSupported,
						"Node '${node.name}' uses unsupported 26.4 requirement predicate: ${req::class.java.name}",
					)
					// Mirror SuggestionBox.COMMAND_NODE_INSPECTOR testing against a non-PermissionContextOwner NO_PERMISSIONS source
					@Suppress("UNCHECKED_CAST")
					assertFalse(
						(req as Predicate<Any>).test(noPermissionSource),
						"Restricted node '${node.name}' must reject NO_PERMISSIONS fallback source",
					)
				}
			}
			if (node is ArgumentCommandNode<CommandSourceStack, *>) {
				argumentCount++
				SerializableArgument.unwrapOrThrow(node.type)
				val suggestions = node.customSuggestions
				if (suggestions != null) {
					suggestionCount++
					assertSame(
						AskServer.INSTANCE,
						CustomSuggestion.unwrapOrThrow(suggestions).serializable(),
						"Server-only suggestion on '${node.name}' must serialize to AskServer.INSTANCE",
					)
				}
			}
			for (child in node.children) {
				inspectNode(child)
			}
		}

		inspectNode(dispatcher.root)
		assertTrue(argumentCount >= 36, "Expected all argument nodes across /snap and /snapshot, found $argumentCount")
		assertTrue(suggestionCount >= 18, "Expected all server-only suggestion providers across /snap and /snapshot, found $suggestionCount")
		assertTrue(customRequirementCount >= 30, "Expected all Fabric permission predicates across /snap and /snapshot, found $customRequirementCount")

		// Mirror SuggestionBox.toPacket(ServerPlayer): distinct T (CommandSourceStack) : S (PermissionSetSupplier)
		val vanillaInspector = object : ClientboundCommandsPacket.NodeInspector<PermissionSetSupplier> {
			override fun isExecutable(node: CommandNode<out PermissionSetSupplier>): Boolean = node.command != null

			@Suppress("UNCHECKED_CAST")
			override fun isRestricted(node: CommandNode<out PermissionSetSupplier>): Boolean {
				val req = node.requirement
				return if (req === defaultRequirement) false else !(req as Predicate<Any>).test(noPermissionSource)
			}
		}
		val wrappedInspector = SnapshotCommandNodeInspector.wrap(dispatcher.root, vanillaInspector)

		for (rootName in listOf("snap", "snapshot")) {
			val rootNode = dispatcher.root.getChild(rootName)
			assertTrue(wrappedInspector.isExecutable(rootNode), "/$rootName root must remain executable")
			assertFalse(wrappedInspector.isRestricted(rootNode), "/$rootName root must be unrestricted")
			assertFalse(wrappedInspector.isRestricted(rootNode.getChild("list")), "/$rootName list must be unrestricted")
			assertFalse(wrappedInspector.isRestricted(rootNode.getChild("info").getChild("id")), "/$rootName info <id> must be unrestricted")
			assertFalse(wrappedInspector.isRestricted(rootNode.getChild("status")), "/$rootName status must be unrestricted")
			assertTrue(wrappedInspector.isRestricted(rootNode.getChild("create")), "/$rootName create must remain restricted")
			assertTrue(wrappedInspector.isRestricted(rootNode.getChild("delete")), "/$rootName delete must remain restricted")
			assertTrue(wrappedInspector.isRestricted(rootNode.getChild("prune")), "/$rootName prune must remain restricted")
			val restoreNode = rootNode.getChild("restore")
			assertFalse(wrappedInspector.isRestricted(restoreNode), "/$rootName restore literal must be unrestricted")
			assertFalse(wrappedInspector.isRestricted(restoreNode.getChild("cancel")), "/$rootName restore cancel must be unrestricted")
			assertFalse(wrappedInspector.isRestricted(restoreNode.getChild("confirm").getChild("id")), "/$rootName restore confirm <id> must be unrestricted")
			assertTrue(wrappedInspector.isRestricted(restoreNode.getChild("id")), "/$rootName restore <id> must remain restricted")
		}
	}

	@Test
	fun `list filters search parsing permissions pre-indexed catalog and bounded creator suggestions work cleanly`(@TempDir tmp: Path) {
		val coord = createDiverseSeededCoordinator(tmp)
		try {
			var lastList: ParsedList? = null
			var lastSearch: ParsedSearch? = null
			val adapter = object : BaseFakeAdapter(coord) {
				override fun onList(source: FakeSource, filter: SnapshotListFilter, page: Int) =
					1.also { lastList = ParsedList(filter, page) }
				override fun onSearch(source: FakeSource, rawQuery: String, page: Int) =
					1.also { lastSearch = ParsedSearch(rawQuery, page) }
			}

			val dispatcher = CommandDispatcher<FakeSource>()
			dispatcher.register(SnapshotCommands.buildRootNode("snap", adapter))

			val viewer = FakeSource(view = true, create = false, note = false, pin = false, delete = false, restore = false, admin = false, name = "Bob")
			val noView = FakeSource(view = false, create = true, note = false, pin = false, delete = false, restore = false, admin = false)

			// 1. All `/snap list` filter presets and optional trailing pages parse cleanly
			val listCases = listOf(
				"snap list" to ParsedList(SnapshotListFilter.All, 1),
				"snap list 3" to ParsedList(SnapshotListFilter.All, 3),
				"snap list auto" to ParsedList(SnapshotListFilter.Auto, 1),
				"snap list auto 2" to ParsedList(SnapshotListFilter.Auto, 2),
				"snap list scheduled 4" to ParsedList(SnapshotListFilter.Scheduled, 4),
				"snap list startup" to ParsedList(SnapshotListFilter.Startup, 1),
				"snap list shutdown 2" to ParsedList(SnapshotListFilter.Shutdown, 2),
				"snap list manual" to ParsedList(SnapshotListFilter.Manual, 1),
				"snap list manual 2" to ParsedList(SnapshotListFilter.Manual, 2),
				"snap list pre-restore 2" to ParsedList(SnapshotListFilter.PreRestore, 2),
				"snap list pinned 3" to ParsedList(SnapshotListFilter.Pinned, 3),
				"snap list by Alice" to ParsedList(SnapshotListFilter.ByCreator("Alice"), 1),
				"snap list by Alice 2" to ParsedList(SnapshotListFilter.ByCreator("Alice"), 2),
				"snap list by \"Cmd Block\" 3" to ParsedList(SnapshotListFilter.ByCreator("Cmd Block"), 3),
			)
			for ((cmd, expected) in listCases) {
				dispatcher.execute(cmd, viewer)
				assertEquals(expected, lastList, "Mismatch for '$cmd'")
			}

			// 2. `/snap search` supports multi-word queries and `--page <n>` pagination round-trip (even when query starts with `--page`)
			dispatcher.execute("snap search iron farm test", viewer)
			assertEquals(ParsedSearch("iron farm test", 1), lastSearch)

			dispatcher.execute("snap search --page 2 iron farm test", viewer)
			assertEquals(ParsedSearch("iron farm test", 2), lastSearch)

			dispatcher.execute(SnapshotCommands.buildSearchPageCommand("--page literal", 2).removePrefix("/"), viewer)
			assertEquals(ParsedSearch("--page literal", 2), lastSearch)

			assertThrows(CommandSyntaxException::class.java) { dispatcher.execute("snap search", viewer) }
			assertThrows(CommandSyntaxException::class.java) { dispatcher.execute("snap search --page 0 iron", viewer) }
			assertThrows(CommandSyntaxException::class.java) { dispatcher.execute("snap list manual 0", viewer) }

			// 3. `view` permission gates both `/snap list` filters and `/snap search`
			for (denied in listOf("snap list", "snap list manual", "snap list by Alice", "snap search iron")) {
				assertThrows(CommandSyntaxException::class.java, { dispatcher.execute(denied, noView) }, "Expected '$denied' rejected without view permission")
			}

			// 4. Pre-indexed SnapshotCatalogView partitions cleanly and excludes system trigger sentinels from creator index
			val view = coord.catalogView
			assertEquals(listOf(6L, 5L, 4L, 3L, 2L, 1L), view.entries.map { it.id })
			assertEquals(listOf(4L, 3L, 1L), view.autoEntries.map { it.id })
			assertEquals(listOf(1L), view.scheduledEntries.map { it.id })
			assertEquals(listOf(3L), view.startupEntries.map { it.id })
			assertEquals(listOf(4L), view.shutdownEntries.map { it.id })
			assertEquals(listOf(6L, 2L), view.manualEntries.map { it.id })
			assertEquals(listOf(5L), view.preRestoreEntries.map { it.id })
			assertEquals(listOf(6L, 1L), view.pinnedEntries.map { it.id })
			assertEquals(listOf(6L, 5L, 2L), view.notedEntries.map { it.id })
			assertEquals(listOf(6L, 2L), view.entriesByCreatorKey["alice"]?.map { it.id })
			assertEquals(listOf(5L), view.entriesByCreatorKey["cmd block"]?.map { it.id })
			assertEquals("Alice", view.creatorDisplayByKey["alice"])
			assertFalse("scheduler" in view.entriesByCreatorKey)
			assertFalse("startup" in view.entriesByCreatorKey)
			assertFalse("shutdown" in view.entriesByCreatorKey)

			// 5. Creator tab completion lists only real creators, escapes spaces/non-ASCII, handles both quote chars, and filters by prefix
			assertEquals(listOf("Alice", "Cmd Block"), view.creatorSuggestions)
			val allCreators = suggest(dispatcher, "snap list by ", viewer)
			assertEquals(listOf("\"Cmd Block\"", "Alice"), allCreators)
			assertEquals(listOf("Alice"), suggest(dispatcher, "snap list by al", viewer))
			assertEquals(emptyList<String>(), suggest(dispatcher, "snap list by Alice", viewer))
			assertEquals(listOf("\"Cmd Block\""), suggest(dispatcher, "snap list by cmd", viewer))
			assertEquals(listOf("\"Cmd Block\""), suggest(dispatcher, "snap list by \"cmd", viewer))
			assertEquals(listOf("'Cmd Block'"), suggest(dispatcher, "snap list by 'cmd", viewer))

			// 6. Pagination commands round-trip through Brigadier cleanly
			val bySpaceCmd = SnapshotCommands.buildListPageCommand(SnapshotListFilter.ByCreator("Cmd Block"), page = 2)
			assertEquals("/snap list by \"Cmd Block\" 2", bySpaceCmd)
			dispatcher.execute(bySpaceCmd.removePrefix("/"), viewer)
			assertEquals(ParsedList(SnapshotListFilter.ByCreator("Cmd Block"), 2), lastList)
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `creator suggestions exclude oversized names and still suggest quoted form for exact non-ASCII unquoted input`(@TempDir tmp: Path) {
		val oversizedName = "X".repeat(SnapshotCommands.MAX_CREATOR_QUERY_LENGTH + 5)
		val coord = createCoordinatorWithSeeds(
			tmp,
			listOf(
				SeedSpec(id = 1L, trigger = SnapshotTrigger.MANUAL, initiatorName = oversizedName),
				SeedSpec(id = 2L, trigger = SnapshotTrigger.MANUAL, initiatorName = "测试玩家"),
				SeedSpec(id = 3L, trigger = SnapshotTrigger.MANUAL, initiatorName = "O'Neil"),
			),
		)
		try {
			val view = coord.catalogView
			assertFalse(oversizedName in view.creatorSuggestions, "Oversized creator name (>64 chars) must not be indexed for suggestions")
			assertFalse(oversizedName.lowercase() in view.entriesByCreatorKey)
			assertEquals(listOf("O'Neil", "测试玩家"), view.creatorSuggestions)

			// Unquoted full Chinese name still receives quoted completion (since Brigadier string() requires quotes for non-ASCII)
			val zhBuilder = com.mojang.brigadier.suggestion.SuggestionsBuilder("snap list by 测试玩家", 13)
			val zhSuggestions = SnapshotCommands.suggestMatchingCreators(zhBuilder, view).get().list.map { it.text }
			assertEquals(listOf("\"测试玩家\""), zhSuggestions)

			// Single-quoted prefix escapes embedded apostrophes cleanly
			val sqBuilder = com.mojang.brigadier.suggestion.SuggestionsBuilder("snap list by 'O\\'N", 13)
			val sqSuggestions = SnapshotCommands.suggestMatchingCreators(sqBuilder, view).get().list.map { it.text }
			assertEquals(listOf("'O\\'Neil'"), sqSuggestions)

			// Defensive guard in suggestMatchingCreators skips >64-char names even if injected into a synthetic view
			val syntheticOversizedView = view.copy(creatorSuggestions = listOf(oversizedName, "O'Neil"))
			val defBuilder = com.mojang.brigadier.suggestion.SuggestionsBuilder("snap list by ", 13)
			val defSuggestions = SnapshotCommands.suggestMatchingCreators(defBuilder, syntheticOversizedView).get().list.map { it.text }
			assertFalse(oversizedName in defSuggestions)
			assertTrue("\"O'Neil\"" in defSuggestions)
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `creator suggestions enforce 50-item cap while promoting caller name in O(1)`(@TempDir tmp: Path) {
		val coord = createManyCreatorsCoordinator(tmp, creatorCount = 80)
		try {
			val view = coord.catalogView
			assertEquals(80, view.creatorSuggestions.size)

			// Caller is User001 (oldest, index 79 in creatorSuggestions) — must still appear inside the 50-item cap!
			val builder = com.mojang.brigadier.suggestion.SuggestionsBuilder("snap list by ", 13)
			val suggestions = SnapshotCommands.suggestMatchingCreators(builder, view, callerName = "user001").get().list.map { it.text }
			assertEquals(SnapshotCommands.MAX_CREATOR_SUGGESTIONS, suggestions.size)
			assertTrue("User001" in suggestions, "Caller's own name must be promoted into the bounded suggestion set")
		} finally {
			coord.onServerStopping()
		}
	}

	@Test
	fun `search query parsing security bounds note snippets highlighting and clickable status counts work cleanly`(@TempDir tmp: Path) {
		// 1. Creator query sanitization and bounds
		assertEquals(CreatorQueryParseResult.Empty, SnapshotCommands.parseCreatorQuery("  §a§l \t\n "))
		assertEquals(
			CreatorQueryParseResult.TooLong(SnapshotCommands.MAX_CREATOR_QUERY_LENGTH),
			SnapshotCommands.parseCreatorQuery("a".repeat(SnapshotCommands.MAX_CREATOR_QUERY_LENGTH + 1)),
		)
		assertEquals(
			CreatorQueryParseResult.Valid("Alice", "alice"),
			SnapshotCommands.parseCreatorQuery(" §bAlice "),
		)

		// 2. Search query sanitization, deduplication, length & term limits
		assertEquals(SearchQueryParseResult.Empty, SnapshotCommands.parseSearchQuery("§a   \t "))
		assertEquals(
			SearchQueryParseResult.TooLong(SnapshotCommands.MAX_SEARCH_QUERY_LENGTH),
			SnapshotCommands.parseSearchQuery("x".repeat(SnapshotCommands.MAX_SEARCH_QUERY_LENGTH + 1)),
		)
		assertEquals(
			SearchQueryParseResult.TooManyTerms(SnapshotCommands.MAX_SEARCH_TERMS),
			SnapshotCommands.parseSearchQuery("t1 t2 t3 t4 t5 t6 t7"),
		)
		// Duplicate terms collapse case-insensitively without counting against the 6-term cap
		val parsedDup = SnapshotCommands.parseSearchQuery("  §eIron   FARM  iron  farm ")
		assertEquals(SearchQueryParseResult.Valid("Iron FARM iron farm", listOf("iron", "farm")), parsedDup)

		// 3. Literal substring search (no regex ReDoS) and single-page slicing
		fun noteEntry(id: Long, note: String) = SnapshotMeta(
			id = id,
			dirName = "00000${id}_20261201-000000_manual",
			createdAtEpochMs = 1_700_000_000_000L + id,
			trigger = SnapshotTrigger.MANUAL,
			pinned = false,
			note = note,
			mcVersion = "26.3",
			levelName = "world",
			subvolId = 256L + id,
			subvolUuid = UUID.randomUUID().toString(),
			initiatorName = "Alice",
		)
		val noted = listOf(
			noteEntry(5L, "Before iron farm [v2.*]"),
			noteEntry(4L, "Iron farm upgrade"),
			noteEntry(3L, "Iron sword only"),
			noteEntry(2L, "Second FARM for IRON"),
			noteEntry(1L, "Regular [v2.*] test"),
		)
		val page1 = SnapshotCommands.searchNotedEntriesPage(noted, listOf("iron", "farm"), page = 1, pageSize = 2)
		assertEquals(3, page1.totalMatches)
		assertEquals(listOf(5L, 4L), page1.pageEntries.map { it.id })

		val page2 = SnapshotCommands.searchNotedEntriesPage(noted, listOf("iron", "farm"), page = 2, pageSize = 2)
		assertEquals(3, page2.totalMatches)
		assertEquals(listOf(2L), page2.pageEntries.map { it.id })

		// Regex metacharacters match literally, not as regex wildcards
		val regexLiteral = SnapshotCommands.searchNotedEntriesPage(noted, listOf("[v2.*]"), page = 1, pageSize = 8)
		assertEquals(2, regexLiteral.totalMatches)
		assertEquals(listOf(5L, 1L), regexLiteral.pageEntries.map { it.id })

		// Huge page numbers that would overflow 32-bit `(page - 1) * pageSize` back to 0 must return empty pageEntries
		val hugePage = SnapshotCommands.searchNotedEntriesPage(noted, listOf("iron"), page = 536_870_913, pageSize = 8)
		assertEquals(4, hugePage.totalMatches)
		assertTrue(hugePage.pageEntries.isEmpty(), "Overflowing Int page calculation must never wrap back to page 1")

		// 4. Search note preview snippets & yellow term highlighting
		val longLateMatch = "0123456789012345678901234567890123456789 before DRAGON fight in end"
		val lateSnippet = SnapshotCommands.buildSearchNotePreview(longLateMatch, listOf("dragon"), maxChars = 36)
		assertTrue(lateSnippet.length <= 36, "Snippet exceeded max length: '${lateSnippet}' (${lateSnippet.length})")
		assertTrue(lateSnippet.startsWith("…"))
		assertTrue(lateSnippet.contains("DRAGON"))

		// Long keyword (33 chars) in middle of note with maxChars = 36 must NOT lose its tail to forced leadContext, preserving highlight
		val longKeyword = "SUPER_LONG_SNAPSHOT_MILESTONE_KEY" // 33 chars (middleWindow = 34 -> maxLead = 1)
		val longKeywordNote = "prefix text before here $longKeyword trailing text after here"
		val longKeywordSnippet = SnapshotCommands.buildSearchNotePreview(longKeywordNote, listOf(longKeyword), maxChars = 36)
		assertTrue(longKeywordSnippet.length <= 36, "Snippet exceeded max length: '$longKeywordSnippet'")
		assertTrue(longKeywordSnippet.contains(longKeyword), "Long keyword must remain intact for highlighting: '$longKeywordSnippet'")
		val longKeywordComp = SnapshotCommands.buildHighlightedNoteComponent(longKeywordSnippet, listOf(longKeyword))
		assertTrue(
			longKeywordComp.siblings.any { it.string == longKeyword && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.YELLOW) },
			"Intact long keyword must be highlighted in yellow",
		)

		// Same-start terms: longer match ("dragon") must win tie-break over shorter prefix ("dr") so it is not truncated
		val tieBreakNote = "a".repeat(33) + "dragon" + "b".repeat(20)
		val tieBreakSnippet = SnapshotCommands.buildSearchNotePreview(tieBreakNote, listOf("dr", "dragon"), maxChars = 36)
		assertTrue(tieBreakSnippet.contains("dragon"), "Longer match at same start index must not be cut off: '$tieBreakSnippet'")

		val longStartMatch = "ABCDEFGHIJKLMNOPQRSTUVWXYZ01234567890123456789"
		val startSnippet = SnapshotCommands.buildSearchNotePreview(longStartMatch, listOf("ABCDEFGHIJKLMNOPQRSTUVWXYZ01234567890123"), maxChars = 20)
		assertTrue(startSnippet.startsWith("ABCDEF"), "Match starting at index 0 must not be clipped on the left: '$startSnippet'")
		assertTrue(startSnippet.endsWith("…"))

		// Surrogate pair safety when BOTH start and end boundaries cut directly through UTF-16 surrogate pairs
		val middleSurrogateNote = "a".repeat(15) + "\uD83D\uDC09" + "ccc" + "FIND" + "dddddd" + "\uD83D\uDC09" + "z".repeat(20)
		val middleEmojiSnippet = SnapshotCommands.buildSearchNotePreview(middleSurrogateNote, listOf("find"), maxChars = 16)
		assertTrue(middleEmojiSnippet.length <= 16, "Middle emoji snippet too long: '$middleEmojiSnippet'")
		assertTrue(middleEmojiSnippet.contains("FIND"))
		assertValidUtf16(middleEmojiSnippet)

		// Tail branch surrogate pair boundary (tailStart = 35 - 15 = 20 lands directly on low surrogate at index 20)
		val tailSurrogateNote = "a".repeat(19) + "\uD83D\uDC09" + "b".repeat(10) + "FIND"
		val tailEmojiSnippet = SnapshotCommands.buildSearchNotePreview(tailSurrogateNote, listOf("find"), maxChars = 16)
		assertTrue(tailEmojiSnippet.length <= 16, "Tail emoji snippet too long: '$tailEmojiSnippet'")
		assertTrue(tailEmojiSnippet.contains("FIND"))
		assertValidUtf16(tailEmojiSnippet)

		val highlighted = SnapshotCommands.buildHighlightedNoteComponent("Before IRON farm", listOf("iron", "farm"))
		assertEquals("Before IRON farm", highlighted.string)
		assertTrue(highlighted.siblings.any { it.string == "IRON" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.YELLOW) })
		assertTrue(highlighted.siblings.any { it.string == "farm" && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.YELLOW) })
		assertTrue(highlighted.siblings.any { it.string == "Before " && it.style.color == TextColor.fromLegacyFormat(ChatFormatting.WHITE) })

		// 5. Status count clickable segments (resolved style inheritance, zero-count items, pendingTrashCount, and console)
		val coord = createDiverseSeededCoordinator(tmp)
		try {
			val zh = ServerTranslator.load("zh_cn")
			val en = ServerTranslator.load("en_us")
			val playerCountZh = SnapshotCommands.buildStatusCountValue(zh, coord.catalogView, isPlayer = true)
			assertEquals("共 6 个（定时 1 / 启停 2 / 手动 2 / 回档保护 1，已固定 2）", playerCountZh.string)
			assertEquals(null, playerCountZh.style.clickEvent, "Container root must have no clickEvent to prevent style leakage")
			assertEquals(null, playerCountZh.style.hoverEvent, "Container root must have no hoverEvent to prevent style leakage")
			val resolvedClicks = playerCountZh.siblings.mapNotNull { sib ->
				(sib.style.applyTo(playerCountZh.style).clickEvent as? ClickEvent.RunCommand)?.command
			}
			assertEquals(
				listOf("/snap list", "/snap list scheduled", "/snap list auto", "/snap list manual", "/snap list pre-restore", "/snap list pinned"),
				resolvedClicks,
			)

			// Partial counts (zero manual/pre-restore/pinned) + pendingTrashCount > 0:
			// zero-count items, punctuation, separators, and trash suffix MUST NOT inherit `/snap list` or hover!
			val partialView = coord.catalogView.copy(
				entries = coord.catalogView.scheduledEntries,
				manualEntries = emptyList(),
				startupEntries = emptyList(),
				shutdownEntries = emptyList(),
				preRestoreEntries = emptyList(),
				pinnedEntries = emptyList(),
				pendingTrashCount = 3,
			)
			val partialCountZh = SnapshotCommands.buildStatusCountValue(zh, partialView, isPlayer = true)
			assertEquals("共 1 个（定时 1 / 手动 0 / 回档保护 0，已固定 0，3 个待清理）", partialCountZh.string)
			val clickableTexts = mutableListOf<Pair<String, String>>()
			for (sib in partialCountZh.siblings) {
				val resolved = sib.style.applyTo(partialCountZh.style)
				val cmd = (resolved.clickEvent as? ClickEvent.RunCommand)?.command
				if (cmd != null) {
					clickableTexts.add(sib.string to cmd)
				} else {
					assertEquals(null, resolved.hoverEvent, "Non-clickable status segment '${sib.string}' must not inherit a hoverEvent")
				}
			}
			assertEquals(
				listOf("共 1 个" to "/snap list", "定时 1" to "/snap list scheduled"),
				clickableTexts,
			)

			val consoleCountEn = SnapshotCommands.buildStatusCountValue(en, coord.catalogView, isPlayer = false)
			assertEquals("6 total (scheduled 1 / startup·shutdown 2 / manual 2 / pre-restore 1, 2 pinned)", consoleCountEn.string)
			assertEquals(null, consoleCountEn.style.clickEvent)
			assertTrue(consoleCountEn.siblings.all { it.style.applyTo(consoleCountEn.style).clickEvent == null })
		} finally {
			coord.onServerStopping()
		}
	}

	private fun assertValidUtf16(text: String) {
		var i = 0
		while (i < text.length) {
			val ch = text[i]
			if (ch.isHighSurrogate()) {
				assertTrue(i + 1 < text.length && text[i + 1].isLowSurrogate(), "Unpaired high surrogate at index $i in '$text'")
				i += 2
			} else {
				assertFalse(ch.isLowSurrogate(), "Unpaired low surrogate at index $i in '$text'")
				i++
			}
		}
	}

	private fun <S> pruneUsableCommands(sourceRoot: RootCommandNode<S>, source: S): RootCommandNode<S> {
		val destRoot = RootCommandNode<S>()
		fun copyChildren(src: CommandNode<S>, dst: CommandNode<S>) {
			for (child in src.children) {
				if (!child.canUse(source)) continue
				val copied = child.createBuilder().build()
				dst.addChild(copied)
				if (child.children.isNotEmpty()) {
					copyChildren(child, copied)
				}
			}
		}
		copyChildren(sourceRoot, destRoot)
		return destRoot
	}

	/**
	 * Mirrors Vanilla `ClientPacketListener$1.configure`: boolean source represents whether
	 * `RESTRICTED_COMMAND_CHECK` is granted (`true` = `suggestionsProvider`, `false` = `restrictedSuggestionsProvider`).
	 */
	private fun <S : Any> buildSimulatedClientDispatcher(
		root: RootCommandNode<S>,
		inspector: ClientboundCommandsPacket.NodeInspector<S>,
	): CommandDispatcher<Boolean> {
		val clientRoot = RootCommandNode<Boolean>()
		fun convert(src: CommandNode<S>, dst: CommandNode<Boolean>) {
			for (child in src.children) {
				val builder: ArgumentBuilder<Boolean, *> = when (child) {
					is LiteralCommandNode<S> -> LiteralArgumentBuilder.literal(child.literal)
					is ArgumentCommandNode<S, *> -> RequiredArgumentBuilder.argument(child.name, child.type)
					else -> error("Unexpected node type: ${child::class.java}")
				}
				if (inspector.isExecutable(child)) {
					builder.executes { 0 }
				}
				if (inspector.isRestricted(child)) {
					builder.requires { allowRestricted -> allowRestricted }
				}
				val built = builder.build()
				dst.addChild(built)
				convert(child, built)
			}
		}
		convert(root, clientRoot)
		return CommandDispatcher(clientRoot)
	}

	private fun isValidParse(results: ParseResults<Boolean>): Boolean =
		!results.reader.canRead() &&
			results.exceptions.isEmpty() &&
			results.context.lastChild.command != null

	private fun passesClientUnattendedCheck(clientDispatcher: CommandDispatcher<Boolean>, command: String): Boolean =
		isValidParse(clientDispatcher.parse(command, true)) &&
			isValidParse(clientDispatcher.parse(command, false))

	private fun suggest(dispatcher: CommandDispatcher<FakeSource>, input: String, source: FakeSource): List<String> {
		val parsed = dispatcher.parse(input, source)
		return dispatcher.getCompletionSuggestions(parsed).get().list.map { it.text }
	}

	private data class SeedSpec(
		val id: Long,
		val trigger: SnapshotTrigger = SnapshotTrigger.MANUAL,
		val pinned: Boolean = false,
		val note: String = "",
		val initiatorName: String = "Test",
		val restoreTargetId: Long? = null,
	)

	private fun createSeededCoordinator(tmp: Path): SnapshotCoordinator = createCoordinatorWithSeeds(
		tmp,
		listOf(
			SeedSpec(id = 1L, pinned = true, note = "initial archive"),
			SeedSpec(id = 2L, pinned = false, note = ""),
			SeedSpec(id = 12L, pinned = false, note = "before dragon"),
		),
	)

	private fun createDiverseSeededCoordinator(tmp: Path): SnapshotCoordinator = createCoordinatorWithSeeds(
		tmp,
		listOf(
			SeedSpec(id = 1L, trigger = SnapshotTrigger.SCHEDULED, pinned = true, note = "", initiatorName = "Scheduler"),
			SeedSpec(id = 2L, trigger = SnapshotTrigger.MANUAL, pinned = false, note = "iron farm build", initiatorName = "alice"),
			SeedSpec(id = 3L, trigger = SnapshotTrigger.STARTUP, pinned = false, note = "", initiatorName = "Startup"),
			SeedSpec(id = 4L, trigger = SnapshotTrigger.SHUTDOWN, pinned = false, note = "", initiatorName = "Shutdown"),
			SeedSpec(id = 5L, trigger = SnapshotTrigger.PRE_RESTORE, pinned = false, note = "pre rollback", initiatorName = "Cmd Block", restoreTargetId = 2L),
			SeedSpec(id = 6L, trigger = SnapshotTrigger.MANUAL, pinned = true, note = "before boss fight", initiatorName = "Alice"),
		),
	)

	private fun createManyCreatorsCoordinator(tmp: Path, creatorCount: Int): SnapshotCoordinator = createCoordinatorWithSeeds(
		tmp,
		(1..creatorCount).map { idx ->
			SeedSpec(
				id = idx.toLong(),
				trigger = SnapshotTrigger.MANUAL,
				initiatorName = "User%03d".format(idx),
			)
		},
	)

	private fun createCoordinatorWithSeeds(tmp: Path, specs: List<SeedSpec>): SnapshotCoordinator {
		val ops = object : BtrfsOps {
			private val fsid = UUID.randomUUID()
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
				Files.createDirectories(destParentDir.resolve(destName))
			}
			override fun destroySubvolume(parentDir: Path, subvolName: String) {
				Files.deleteIfExists(parentDir.resolve(subvolName))
			}
			override fun querySpaceReport(path: Path) = SpaceReport(100L shl 30, 200L shl 30, emptyList())
			override fun fsyncDirectory(dir: Path) {}
			override fun renameReplace(oldPath: Path, newPath: Path) {
				Files.move(oldPath, newPath, StandardCopyOption.REPLACE_EXISTING)
			}
			override fun renameExchange(pathA: Path, pathB: Path) {}
			override fun rmdir(dir: Path) {
				Files.deleteIfExists(dir)
			}
			override fun listMountRoots(): Set<Path> = emptySet()
			override fun deleteDirectoryContentsSafely(rootDir: Path, batchSize: Int, shouldYield: () -> Boolean, onYield: () -> Unit) {}
		}

		val worldDir = tmp.resolve("world")
		Files.createDirectories(worldDir)
		val repo = SnapshotRepository(tmp.resolve("snapshots/world"), ops)
		repo.ensureLayout()

		for (spec in specs) {
			val ts = Instant.parse("2026-11-26T00:00:00Z").plusSeconds(spec.id * 60)
			val dirName = SnapshotRepository.formatEnvelopeDirName(spec.id, ts, spec.trigger)
			val envDir = repo.entriesDir.resolve(dirName)
			Files.createDirectories(envDir.resolve("subvol"))
			repo.writeEnvelopeMeta(
				envDir,
				SnapshotMeta(
					id = spec.id,
					dirName = dirName,
					createdAtEpochMs = ts.toEpochMilli(),
					trigger = spec.trigger,
					pinned = spec.pinned,
					note = spec.note,
					restoreTargetId = spec.restoreTargetId,
					mcVersion = "26.3",
					levelName = "world",
					subvolId = 256L + spec.id,
					subvolUuid = UUID.randomUUID().toString(),
					parentSubvolUuid = null,
					initiatorUuid = null,
					initiatorName = spec.initiatorName,
					saveDurationMs = 1L,
					ioctlDurationMs = 1L,
				),
			)
		}

		return SnapshotCoordinator(
			worldDir = worldDir,
			levelName = "world",
			mcVersion = "26.3",
			initialConfig = ModConfig(schedule = ScheduleConfig(enabled = false)),
			repo = repo,
			ops = ops,
			quiescer = object : WorldQuiescer {
				override fun saveAndSnapshot(sourceWorld: Path, destStagingDir: Path, destName: String, ops: BtrfsOps) = QuiesceSnapshotTimings(1L, 1L)
			},
		).also { it.initializeOnStartup() }
	}
}
