package org.lolicode.mcbtrfs.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import com.mojang.brigadier.builder.LiteralArgumentBuilder.literal
import com.mojang.brigadier.builder.RequiredArgumentBuilder.argument
import com.mojang.brigadier.suggestion.SuggestionProvider
import com.mojang.brigadier.suggestion.Suggestions
import com.mojang.brigadier.suggestion.SuggestionsBuilder
import org.lolicode.mcbtrfs.BtrfsSnapshotMod
import org.lolicode.mcbtrfs.config.StorageConfig
import org.lolicode.mcbtrfs.core.CreateOutcome
import org.lolicode.mcbtrfs.core.DeleteOutcome
import org.lolicode.mcbtrfs.core.NoteOutcome
import org.lolicode.mcbtrfs.core.PinOutcome
import org.lolicode.mcbtrfs.core.PruneOutcome
import org.lolicode.mcbtrfs.core.RestoreCancelOutcome
import org.lolicode.mcbtrfs.core.RestoreConfirmOutcome
import org.lolicode.mcbtrfs.core.RestoreStageOutcome
import org.lolicode.mcbtrfs.core.SnapshotCatalogView
import org.lolicode.mcbtrfs.core.SnapshotCoordinator
import org.lolicode.mcbtrfs.core.SpaceEvaluation
import org.lolicode.mcbtrfs.core.SpaceStatus
import org.lolicode.mcbtrfs.core.WorkerState
import org.lolicode.mcbtrfs.i18n.ServerTranslator
import org.lolicode.mcbtrfs.storage.SessionAlertKind
import org.lolicode.mcbtrfs.storage.SnapshotMeta
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import net.fabricmc.fabric.api.permission.v1.PermissionContextOwner
import net.fabricmc.fabric.api.permission.v1.PermissionEvents
import net.fabricmc.fabric.api.permission.v1.PermissionNode
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.arguments.IntegerArgument
import net.minecraft.commands.arguments.LongArgument
import net.minecraft.commands.arguments.StringArgument
import net.minecraft.commands.suggestions.SuggestionProviders
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.resources.Identifier
import net.minecraft.server.permissions.PermissionLevel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.function.Predicate

internal sealed interface SnapshotListFilter {
	data object All : SnapshotListFilter
	data object Auto : SnapshotListFilter
	data object Scheduled : SnapshotListFilter
	data object Startup : SnapshotListFilter
	data object Shutdown : SnapshotListFilter
	data object Manual : SnapshotListFilter
	data object PreRestore : SnapshotListFilter
	data object Pinned : SnapshotListFilter
	data class ByCreator(val creator: String) : SnapshotListFilter
}

internal sealed interface CreatorQueryParseResult {
	data object Empty : CreatorQueryParseResult
	data class TooLong(val maxChars: Int) : CreatorQueryParseResult
	data class Valid(val cleanCreator: String, val lookupKey: String) : CreatorQueryParseResult
}

internal sealed interface SearchQueryParseResult {
	data object Empty : SearchQueryParseResult
	data class TooLong(val maxChars: Int) : SearchQueryParseResult
	data class TooManyTerms(val maxTerms: Int) : SearchQueryParseResult
	data class Valid(val displayQuery: String, val terms: List<String>) : SearchQueryParseResult
}

internal data class SearchPageResult(
	val totalMatches: Int,
	val pageEntries: List<SnapshotMeta>,
)

/**
 * Callback contract used by [SnapshotCommands.buildRootNode] so unit tests can exercise the exact
 * production Brigadier command tree, permission gates, and suggestion filters without Mixin bootstrap.
 */
internal interface SnapshotCommandAdapter<S> {
	fun requireUseAny(): Predicate<S>
	fun requireView(): Predicate<S>
	fun requireCreate(): Predicate<S>
	fun requireNote(): Predicate<S>
	fun requirePin(): Predicate<S>
	fun requireDelete(): Predicate<S>
	fun requireRestore(): Predicate<S>
	fun requireAdmin(): Predicate<S>

	fun serverOnlySuggestion(
		provider: (callerName: String?, builder: SuggestionsBuilder) -> CompletableFuture<Suggestions>,
	): SuggestionProvider<S>

	fun coordinator(): SnapshotCoordinator?

	fun onHelp(source: S): Int
	fun onCreate(source: S, pinned: Boolean, note: String): Int
	fun onList(source: S, filter: SnapshotListFilter, page: Int): Int
	fun onSearch(source: S, rawQuery: String, page: Int): Int
	fun onInfo(source: S, id: Long): Int
	fun onDelete(source: S, id: Long): Int
	fun onPin(source: S, id: Long, pinned: Boolean): Int
	fun onNoteSet(source: S, id: Long, rawNote: String): Int
	fun onNoteClear(source: S, id: Long): Int
	fun onPrune(source: S): Int
	fun onRestoreRequest(source: S, id: Long): Int
	fun onRestoreConfirm(source: S, id: Long): Int
	fun onRestoreCancel(source: S): Int
	fun onStatus(source: S): Int
	fun onDismiss(source: S): Int
	fun onReload(source: S): Int
}

/**
 * Registers `/snapshot` and alias `/snap` using a 7-node capability permission model
 * (`view`, `create`, `note`, `pin`, `delete`, `restore`, `admin`) backed by `fabric-permission-api-v1`
 * with Vanilla [PermissionLevel] fallbacks, permission-filtered interactive components, and
 * server-side localized responses.
 */
object SnapshotCommands {
	val PERM_VIEW: Identifier = BtrfsSnapshotMod.id("view")
	val PERM_CREATE: Identifier = BtrfsSnapshotMod.id("create")
	val PERM_NOTE: Identifier = BtrfsSnapshotMod.id("note")
	val PERM_PIN: Identifier = BtrfsSnapshotMod.id("pin")
	val PERM_DELETE: Identifier = BtrfsSnapshotMod.id("delete")
	val PERM_RESTORE: Identifier = BtrfsSnapshotMod.id("restore")
	val PERM_ADMIN: Identifier = BtrfsSnapshotMod.id("admin")

	private val NODE_VIEW: PermissionNode<Boolean> = PermissionNode.of(PERM_VIEW)
	private val NODE_CREATE: PermissionNode<Boolean> = PermissionNode.of(PERM_CREATE)
	private val NODE_NOTE: PermissionNode<Boolean> = PermissionNode.of(PERM_NOTE)
	private val NODE_PIN: PermissionNode<Boolean> = PermissionNode.of(PERM_PIN)
	private val NODE_DELETE: PermissionNode<Boolean> = PermissionNode.of(PERM_DELETE)
	private val NODE_RESTORE: PermissionNode<Boolean> = PermissionNode.of(PERM_RESTORE)
	private val NODE_ADMIN: PermissionNode<Boolean> = PermissionNode.of(PERM_ADMIN)

	private val PRED_USE_ANY: Predicate<CommandSourceStack> =
		PermissionPredicates.custom({ ctx -> canUseAny(ctx) }, false)
	private val PRED_VIEW: Predicate<CommandSourceStack> =
		PermissionPredicates.require(NODE_VIEW, PermissionLevel.ADMINS)
	private val PRED_CREATE: Predicate<CommandSourceStack> =
		PermissionPredicates.require(NODE_CREATE, PermissionLevel.OWNERS)
	private val PRED_NOTE: Predicate<CommandSourceStack> =
		PermissionPredicates.require(NODE_NOTE, PermissionLevel.OWNERS)
	private val PRED_PIN: Predicate<CommandSourceStack> =
		PermissionPredicates.require(NODE_PIN, PermissionLevel.OWNERS)
	private val PRED_DELETE: Predicate<CommandSourceStack> =
		PermissionPredicates.require(NODE_DELETE, PermissionLevel.OWNERS)
	private val PRED_RESTORE: Predicate<CommandSourceStack> =
		PermissionPredicates.require(NODE_RESTORE, PermissionLevel.OWNERS)
	private val PRED_ADMIN: Predicate<CommandSourceStack> =
		PermissionPredicates.require(NODE_ADMIN, PermissionLevel.OWNERS)

	private const val PAGE_SIZE: Int = 8
	private const val MAX_INLINE_PRUNE_IDS: Int = 8
	internal const val MAX_INLINE_NOTE_PREVIEW: Int = 36
	internal const val MAX_HEADER_QUERY_PREVIEW: Int = 24
	internal const val MAX_ID_SUGGESTIONS: Int = 50
	internal const val MAX_CREATOR_SUGGESTIONS: Int = 50
	internal const val MAX_CREATOR_QUERY_LENGTH: Int = SnapshotMeta.MAX_CREATOR_QUERY_LENGTH
	internal const val MAX_SEARCH_QUERY_LENGTH: Int = SnapshotMeta.MAX_NOTE_LENGTH
	internal const val MAX_SEARCH_TERMS: Int = 6
	private val DISPLAY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

	private fun checkPerm(owner: PermissionContextOwner, node: PermissionNode<Boolean>, fallback: PermissionLevel): Boolean {
		val ctx = owner.permissionContext
		return PermissionEvents.ON_REQUEST.invoker().handlePermissionRequest(ctx, node)
			?: ctx.permissionLevel().isEqualOrHigherThan(fallback)
	}

	fun canView(owner: PermissionContextOwner): Boolean = checkPerm(owner, NODE_VIEW, PermissionLevel.ADMINS)
	fun canCreate(owner: PermissionContextOwner): Boolean = checkPerm(owner, NODE_CREATE, PermissionLevel.OWNERS)
	fun canNote(owner: PermissionContextOwner): Boolean = checkPerm(owner, NODE_NOTE, PermissionLevel.OWNERS)
	fun canPin(owner: PermissionContextOwner): Boolean = checkPerm(owner, NODE_PIN, PermissionLevel.OWNERS)
	fun canDelete(owner: PermissionContextOwner): Boolean = checkPerm(owner, NODE_DELETE, PermissionLevel.OWNERS)
	fun canRestore(owner: PermissionContextOwner): Boolean = checkPerm(owner, NODE_RESTORE, PermissionLevel.OWNERS)
	fun canAdmin(owner: PermissionContextOwner): Boolean = checkPerm(owner, NODE_ADMIN, PermissionLevel.OWNERS)

	fun canUseAny(owner: PermissionContextOwner): Boolean {
		val ctx = owner.permissionContext
		val invoker = PermissionEvents.ON_REQUEST.invoker()
		val level = ctx.permissionLevel()
		val isAdminLvl = level.isEqualOrHigherThan(PermissionLevel.ADMINS)
		if (invoker.handlePermissionRequest(ctx, NODE_VIEW) ?: isAdminLvl) return true
		val isOwnerLvl = level.isEqualOrHigherThan(PermissionLevel.OWNERS)
		return (invoker.handlePermissionRequest(ctx, NODE_CREATE) ?: isOwnerLvl) ||
			(invoker.handlePermissionRequest(ctx, NODE_NOTE) ?: isOwnerLvl) ||
			(invoker.handlePermissionRequest(ctx, NODE_PIN) ?: isOwnerLvl) ||
			(invoker.handlePermissionRequest(ctx, NODE_DELETE) ?: isOwnerLvl) ||
			(invoker.handlePermissionRequest(ctx, NODE_RESTORE) ?: isOwnerLvl) ||
			(invoker.handlePermissionRequest(ctx, NODE_ADMIN) ?: isOwnerLvl)
	}

	fun register(
		dispatcher: CommandDispatcher<CommandSourceStack>,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		reloadAction: (actorName: String) -> Boolean,
	) {
		val adapter = object : SnapshotCommandAdapter<CommandSourceStack> {
			override fun requireUseAny(): Predicate<CommandSourceStack> = PRED_USE_ANY
			override fun requireView(): Predicate<CommandSourceStack> = PRED_VIEW
			override fun requireCreate(): Predicate<CommandSourceStack> = PRED_CREATE
			override fun requireNote(): Predicate<CommandSourceStack> = PRED_NOTE
			override fun requirePin(): Predicate<CommandSourceStack> = PRED_PIN
			override fun requireDelete(): Predicate<CommandSourceStack> = PRED_DELETE
			override fun requireRestore(): Predicate<CommandSourceStack> = PRED_RESTORE
			override fun requireAdmin(): Predicate<CommandSourceStack> = PRED_ADMIN

			override fun serverOnlySuggestion(
				provider: (callerName: String?, builder: SuggestionsBuilder) -> CompletableFuture<Suggestions>,
			): SuggestionProvider<CommandSourceStack> = SuggestionProviders.serverOnly { _, ctx, builder ->
				provider(ctx.source.entity()?.plainTextName, builder)
			}

			override fun coordinator(): SnapshotCoordinator? = coordinatorProvider()

			override fun onHelp(source: CommandSourceStack): Int = handleHelp(source, coordinatorProvider, translatorProvider)
			override fun onCreate(source: CommandSourceStack, pinned: Boolean, note: String): Int =
				handleCreate(source, coordinatorProvider, translatorProvider, pinned, note)
			override fun onList(source: CommandSourceStack, filter: SnapshotListFilter, page: Int): Int =
				handleList(source, coordinatorProvider, translatorProvider, filter, page)
			override fun onSearch(source: CommandSourceStack, rawQuery: String, page: Int): Int =
				handleSearch(source, coordinatorProvider, translatorProvider, rawQuery, page)
			override fun onInfo(source: CommandSourceStack, id: Long): Int =
				handleInfo(source, coordinatorProvider, translatorProvider, id)
			override fun onDelete(source: CommandSourceStack, id: Long): Int =
				handleDelete(source, coordinatorProvider, translatorProvider, id)
			override fun onPin(source: CommandSourceStack, id: Long, pinned: Boolean): Int =
				handlePin(source, coordinatorProvider, translatorProvider, id, pinned)
			override fun onNoteSet(source: CommandSourceStack, id: Long, rawNote: String): Int =
				handleNoteSet(source, coordinatorProvider, translatorProvider, id, rawNote)
			override fun onNoteClear(source: CommandSourceStack, id: Long): Int =
				handleNoteClear(source, coordinatorProvider, translatorProvider, id)
			override fun onPrune(source: CommandSourceStack): Int =
				handlePrune(source, coordinatorProvider, translatorProvider)
			override fun onRestoreRequest(source: CommandSourceStack, id: Long): Int =
				handleRestoreRequest(source, coordinatorProvider, translatorProvider, id)
			override fun onRestoreConfirm(source: CommandSourceStack, id: Long): Int =
				handleRestoreConfirm(source, coordinatorProvider, translatorProvider, id)
			override fun onRestoreCancel(source: CommandSourceStack): Int =
				handleRestoreCancel(source, coordinatorProvider, translatorProvider)
			override fun onStatus(source: CommandSourceStack): Int =
				handleStatus(source, coordinatorProvider, translatorProvider)
			override fun onDismiss(source: CommandSourceStack): Int =
				handleDismiss(source, coordinatorProvider, translatorProvider)
			override fun onReload(source: CommandSourceStack): Int {
				val ok = reloadAction(source.textName)
				val tr = translatorProvider()
				return if (ok) {
					source.sendSuccess({ tr.success("cmd.reload.success") }, false)
					1
				} else {
					source.sendFailure(tr.error("cmd.reload.failed"))
					0
				}
			}
		}

		dispatcher.register(buildRootNode("snapshot", adapter))
		dispatcher.register(buildRootNode("snap", adapter))
	}

	internal fun <S> buildRootNode(
		rootName: String,
		adapter: SnapshotCommandAdapter<S>,
	): LiteralArgumentBuilder<S> {
		return literal<S>(rootName)
			.requires(adapter.requireUseAny())
			.executes { ctx -> adapter.onHelp(ctx.source) }
			.then(
				literal<S>("help")
					.executes { ctx -> adapter.onHelp(ctx.source) }
			)
			// /snap create [--pinned] [note]
			.then(
				literal<S>("create")
					.requires(adapter.requireCreate())
					.executes { ctx -> adapter.onCreate(ctx.source, pinned = false, note = "") }
					.then(
						literal<S>("--pinned")
							.requires(adapter.requirePin())
							.executes { ctx -> adapter.onCreate(ctx.source, pinned = true, note = "") }
							.then(
								argument<S, String>("note", StringArgument.greedyString())
									.executes { ctx ->
										adapter.onCreate(ctx.source, pinned = true, note = StringArgument.getString(ctx, "note"))
									}
							)
					)
					.then(
						argument<S, String>("note", StringArgument.greedyString())
							.executes { ctx ->
								adapter.onCreate(ctx.source, pinned = false, note = StringArgument.getString(ctx, "note"))
							}
					)
			)
			// /snap list [page | auto | scheduled | startup | shutdown | manual | pre-restore | pinned | by <creator>] [page]
			.then(
				literal<S>("list")
					.requires(adapter.requireView())
					.executes { ctx -> adapter.onList(ctx.source, SnapshotListFilter.All, page = 1) }
					.then(
						argument<S, Int>("page", IntegerArgument.integer(1))
							.executes { ctx ->
								adapter.onList(
									ctx.source,
									SnapshotListFilter.All,
									page = IntegerArgument.getInteger(ctx, "page"),
								)
							}
					)
					.then(listPresetNode("auto", SnapshotListFilter.Auto, adapter))
					.then(listPresetNode("scheduled", SnapshotListFilter.Scheduled, adapter))
					.then(listPresetNode("startup", SnapshotListFilter.Startup, adapter))
					.then(listPresetNode("shutdown", SnapshotListFilter.Shutdown, adapter))
					.then(listPresetNode("manual", SnapshotListFilter.Manual, adapter))
					.then(listPresetNode("pre-restore", SnapshotListFilter.PreRestore, adapter))
					.then(listPresetNode("pinned", SnapshotListFilter.Pinned, adapter))
					.then(
						literal<S>("by")
							.then(
								argument<S, String>("creator", StringArgument.string())
									.suggests(
										adapter.serverOnlySuggestion { callerName, builder ->
											suggestMatchingCreators(builder, adapter.coordinator()?.catalogView, callerName)
										},
									)
									.executes { ctx ->
										adapter.onList(
											ctx.source,
											SnapshotListFilter.ByCreator(StringArgument.getString(ctx, "creator")),
											page = 1,
										)
									}
									.then(
										argument<S, Int>("page", IntegerArgument.integer(1))
											.executes { ctx ->
												adapter.onList(
													ctx.source,
													SnapshotListFilter.ByCreator(StringArgument.getString(ctx, "creator")),
													page = IntegerArgument.getInteger(ctx, "page"),
												)
											}
									)
							)
					)
			)
			// /snap search [--page <page>] <query>
			.then(
				literal<S>("search")
					.requires(adapter.requireView())
					.then(
						literal<S>("--page")
							.then(
								argument<S, Int>("page", IntegerArgument.integer(1))
									.then(
										argument<S, String>("query", StringArgument.greedyString())
											.executes { ctx ->
												adapter.onSearch(
													ctx.source,
													rawQuery = StringArgument.getString(ctx, "query"),
													page = IntegerArgument.getInteger(ctx, "page"),
												)
											}
									)
							)
					)
					.then(
						argument<S, String>("query", StringArgument.greedyString())
							.executes { ctx ->
								adapter.onSearch(
									ctx.source,
									rawQuery = StringArgument.getString(ctx, "query"),
									page = 1,
								)
							}
					)
			)
			// /snap info <id>
			.then(
				literal<S>("info")
					.requires(adapter.requireView())
					.then(
						argument<S, Long>("id", LongArgument.longArg(1L))
							.suggests(
								adapter.serverOnlySuggestion { _, builder ->
									suggestMatchingIds(builder, adapter.coordinator()?.catalogView?.entries.orEmpty())
								},
							)
							.executes { ctx -> adapter.onInfo(ctx.source, LongArgument.getLong(ctx, "id")) }
					)
			)
			// /snap delete <id>
			.then(
				literal<S>("delete")
					.requires(adapter.requireDelete())
					.then(
						argument<S, Long>("id", LongArgument.longArg(1L))
							.suggests(
								adapter.serverOnlySuggestion { _, builder ->
									val coord = adapter.coordinator()
									val pendingId = coord?.currentPendingRestore()?.targetId
									suggestMatchingIds(builder, coord?.catalogView?.entries.orEmpty()) { !it.pinned && it.id != pendingId }
								},
							)
							.executes { ctx -> adapter.onDelete(ctx.source, LongArgument.getLong(ctx, "id")) }
					)
			)
			// /snap pin <id> & /snap unpin <id>
			.then(
				literal<S>("pin")
					.requires(adapter.requirePin())
					.then(
						argument<S, Long>("id", LongArgument.longArg(1L))
							.suggests(
								adapter.serverOnlySuggestion { _, builder ->
									suggestMatchingIds(builder, adapter.coordinator()?.catalogView?.entries.orEmpty()) { !it.pinned }
								},
							)
							.executes { ctx -> adapter.onPin(ctx.source, LongArgument.getLong(ctx, "id"), pinned = true) }
					)
			)
			.then(
				literal<S>("unpin")
					.requires(adapter.requirePin())
					.then(
						argument<S, Long>("id", LongArgument.longArg(1L))
							.suggests(
								adapter.serverOnlySuggestion { _, builder ->
									suggestMatchingIds(builder, adapter.coordinator()?.catalogView?.pinnedEntries.orEmpty())
								},
							)
							.executes { ctx -> adapter.onPin(ctx.source, LongArgument.getLong(ctx, "id"), pinned = false) }
					)
			)
			// /snap note <id> <note> | /snap note clear <id>
			.then(
				literal<S>("note")
					.requires(adapter.requireNote())
					.then(
						literal<S>("clear")
							.then(
								argument<S, Long>("id", LongArgument.longArg(1L))
									.suggests(
										adapter.serverOnlySuggestion { _, builder ->
											suggestMatchingIds(builder, adapter.coordinator()?.catalogView?.notedEntries.orEmpty())
										},
									)
									.executes { ctx -> adapter.onNoteClear(ctx.source, LongArgument.getLong(ctx, "id")) }
							)
					)
					.then(
						argument<S, Long>("id", LongArgument.longArg(1L))
							.suggests(
								adapter.serverOnlySuggestion { _, builder ->
									suggestMatchingIds(builder, adapter.coordinator()?.catalogView?.entries.orEmpty())
								},
							)
							.then(
								argument<S, String>("note", StringArgument.greedyString())
									.executes { ctx ->
										adapter.onNoteSet(
											ctx.source,
											LongArgument.getLong(ctx, "id"),
											StringArgument.getString(ctx, "note"),
										)
									}
							)
					)
			)
			// /snap prune
			.then(
				literal<S>("prune")
					.requires(adapter.requireAdmin())
					.executes { ctx -> adapter.onPrune(ctx.source) }
			)
			// /snap restore <id> | confirm <id> | cancel
			.then(
				literal<S>("restore")
					.requires(adapter.requireRestore())
					.then(
						literal<S>("confirm")
							.then(
								argument<S, Long>("id", LongArgument.longArg(1L))
									.suggests(
										adapter.serverOnlySuggestion { _, builder ->
											val pending = adapter.coordinator()?.currentPendingRestore()
											if (pending != null && !pending.isConfirmedCountdown) {
												suggestSingleId(builder, pending.targetId)
											} else {
												builder.buildFuture()
											}
										},
									)
									.executes { ctx -> adapter.onRestoreConfirm(ctx.source, LongArgument.getLong(ctx, "id")) }
							)
					)
					.then(
						literal<S>("cancel")
							.executes { ctx -> adapter.onRestoreCancel(ctx.source) }
					)
					.then(
						argument<S, Long>("id", LongArgument.longArg(1L))
							.suggests(
								adapter.serverOnlySuggestion { _, builder ->
									suggestMatchingIds(builder, adapter.coordinator()?.catalogView?.entries.orEmpty())
								},
							)
							.executes { ctx -> adapter.onRestoreRequest(ctx.source, LongArgument.getLong(ctx, "id")) }
					)
			)
			// /snap status
			.then(
				literal<S>("status")
					.requires(adapter.requireView())
					.executes { ctx -> adapter.onStatus(ctx.source) }
			)
			// /snap dismiss
			.then(
				literal<S>("dismiss")
					.requires(adapter.requireAdmin())
					.executes { ctx -> adapter.onDismiss(ctx.source) }
			)
			// /snap reload
			.then(
				literal<S>("reload")
					.requires(adapter.requireAdmin())
					.executes { ctx -> adapter.onReload(ctx.source) }
			)
	}

	private fun <S> listPresetNode(
		name: String,
		filter: SnapshotListFilter,
		adapter: SnapshotCommandAdapter<S>,
	): LiteralArgumentBuilder<S> =
		literal<S>(name)
			.executes { ctx -> adapter.onList(ctx.source, filter, page = 1) }
			.then(
				argument<S, Int>("page", IntegerArgument.integer(1))
					.executes { ctx ->
						adapter.onList(
							ctx.source,
							filter,
							page = IntegerArgument.getInteger(ctx, "page"),
						)
					}
			)

	internal fun suggestMatchingIds(
		builder: SuggestionsBuilder,
		entries: List<SnapshotMeta>,
		predicate: (SnapshotMeta) -> Boolean = { true },
	): CompletableFuture<Suggestions> {
		val rem = builder.remaining
		var count = 0
		for (entry in entries) {
			if (!predicate(entry)) continue
			val idStr = entry.id.toString()
			if ((rem.isEmpty() || idStr.startsWith(rem)) && idStr != rem) {
				if (entry.id <= Int.MAX_VALUE) {
					builder.suggest(entry.id.toInt())
				} else {
					builder.suggest(idStr)
				}
				if (++count >= MAX_ID_SUGGESTIONS) break
			}
		}
		return builder.buildFuture()
	}

	internal fun suggestMatchingCreators(
		builder: SuggestionsBuilder,
		view: SnapshotCatalogView?,
		callerName: String? = null,
	): CompletableFuture<Suggestions> {
		if (view == null || view.creatorSuggestions.isEmpty()) return builder.buildFuture()
		val rem = builder.remaining
		val quoteChar: Char? = rem.firstOrNull()?.takeIf { it == '"' || it == '\'' }
		val unquotedRem = if (quoteChar != null) unescapeQuotedPrefix(rem.substring(1), quoteChar) else rem
		var count = 0

		fun trySuggest(name: String): Boolean {
			if (name.isEmpty() || name.length > MAX_CREATOR_QUERY_LENGTH) return false
			if (!name.startsWith(unquotedRem, ignoreCase = true)) return false
			val formatted = if (quoteChar != null) {
				formatQuotedBrigadierString(name, quoteChar)
			} else {
				StringArgumentType.escapeIfRequired(name)
			}
			if (formatted.equals(rem, ignoreCase = true)) return false
			builder.suggest(formatted)
			return ++count >= MAX_CREATOR_SUGGESTIONS
		}

		// Promote the caller's own name in O(1) so it is always included within the 50-item cap.
		val callerKey = callerName
			?.let { SnapshotMeta.sanitizeInlineText(it, collapseSpaces = true) }
			?.takeIf { it.isNotEmpty() && it.length <= MAX_CREATOR_QUERY_LENGTH }
			?.lowercase(Locale.ROOT)
		if (callerKey != null) {
			val callerDisplay = view.creatorDisplayByKey[callerKey]
			if (callerDisplay != null && trySuggest(callerDisplay)) {
				return builder.buildFuture()
			}
		}

		for (name in view.creatorSuggestions) {
			if (callerKey != null && name.lowercase(Locale.ROOT) == callerKey) continue
			if (trySuggest(name)) break
		}
		return builder.buildFuture()
	}

	private fun unescapeQuotedPrefix(prefix: String, quoteChar: Char): String {
		if ('\\' !in prefix) return prefix
		return buildString(prefix.length) {
			var i = 0
			while (i < prefix.length) {
				val ch = prefix[i]
				if (ch == '\\' && i + 1 < prefix.length && (prefix[i + 1] == '\\' || prefix[i + 1] == quoteChar)) {
					append(prefix[i + 1])
					i += 2
				} else {
					append(ch)
					i++
				}
			}
		}
	}

	private fun formatQuotedBrigadierString(value: String, quoteChar: Char): String = buildString(value.length + 2) {
		append(quoteChar)
		for (ch in value) {
			if (ch == '\\' || ch == quoteChar) {
				append('\\')
			}
			append(ch)
		}
		append(quoteChar)
	}

	private fun suggestSingleId(builder: SuggestionsBuilder, id: Long): CompletableFuture<Suggestions> {
		val rem = builder.remaining
		val idStr = id.toString()
		if ((rem.isEmpty() || idStr.startsWith(rem)) && idStr != rem) {
			if (id <= Int.MAX_VALUE) {
				builder.suggest(id.toInt())
			} else {
				builder.suggest(idStr)
			}
		}
		return builder.buildFuture()
	}

	private fun isPlayerSource(source: CommandSourceStack): Boolean = source.player != null

	private fun handleHelp(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
	): Int {
		val tr = translatorProvider()
		val isPlayer = isPlayerSource(source)
		val headerKey = if (isPlayer) "cmd.help.header" else "cmd.help.header_console"
		source.sendSuccess({ tr.prefixed(headerKey, ChatFormatting.GOLD) }, false)

		fun sendHelpLine(key: String, runDirectly: Boolean, cmd: String) {
			val text = tr.raw(key)
			val sepIdx = text.indexOf(" - ")
			val line = if (sepIdx >= 0) {
				Component.literal(text.substring(0, sepIdx)).withStyle(ChatFormatting.WHITE)
					.append(Component.literal(text.substring(sepIdx)).withStyle(ChatFormatting.GRAY))
			} else {
				Component.literal(text).withStyle(ChatFormatting.WHITE)
			}
			if (isPlayer) {
				val clickEvent: ClickEvent = if (runDirectly) ClickEvent.RunCommand(cmd) else ClickEvent.SuggestCommand(cmd)
				line.withStyle { it.withClickEvent(clickEvent) }
			}
			source.sendSuccess({ line }, false)
		}

		fun sendRunHelp(key: String, cmd: String) = sendHelpLine(key, runDirectly = true, cmd = cmd)
		fun sendSuggestHelp(key: String, cmd: String) = sendHelpLine(key, runDirectly = false, cmd = cmd)

		val hasPin = canPin(source)
		val hasAdmin = canAdmin(source)

		if (canView(source)) {
			sendRunHelp("cmd.help.list", "/snap list")
			sendSuggestHelp("cmd.help.search", "/snap search ")
			sendSuggestHelp("cmd.help.info", "/snap info ")
			sendRunHelp("cmd.help.status", "/snap status")
		}
		if (canCreate(source)) {
			val createKey = if (hasPin) "cmd.help.create_pin" else "cmd.help.create"
			sendSuggestHelp(createKey, "/snap create ")
		}
		if (hasPin) sendSuggestHelp("cmd.help.pin", "/snap pin ")
		if (canNote(source)) sendSuggestHelp("cmd.help.note", "/snap note ")
		if (canDelete(source)) sendSuggestHelp("cmd.help.delete", "/snap delete ")
		if (canRestore(source)) sendSuggestHelp("cmd.help.restore", "/snap restore ")
		if (hasAdmin) {
			sendSuggestHelp("cmd.help.prune", "/snap prune")
			sendSuggestHelp("cmd.help.reload", "/snap reload")
			if (coordinatorProvider()?.catalogView?.activeAlert != null) {
				sendSuggestHelp("cmd.help.dismiss", "/snap dismiss")
			}
		}
		return 1
	}

	private fun handleCreate(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		pinned: Boolean,
		note: String,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		val server = source.server
		val player = source.player
		val isPlayer = player != null
		val initiatorUuid = player?.uuid
		val initiatorName = source.textName

		source.sendSuccess({ tr.info("cmd.create.started") }, false)
		coordinator.submitCreate(
			trigger = SnapshotTrigger.MANUAL,
			pinned = pinned,
			note = note,
			initiatorUuid = initiatorUuid,
			initiatorName = initiatorName,
			onlinePlayersSupplier = { server.playerCount },
		) { outcome ->
			server.execute {
				val curTr = translatorProvider()
				when (outcome) {
					is CreateOutcome.Success -> {
						val meta = outcome.meta
						val key = if (meta.pinned) "cmd.create.success_pinned" else "cmd.create.success"
						val msg = curTr.success(key, meta.id, meta.totalDurationMs)
						if (isPlayer) {
							appendInlineButtons(
								target = msg,
								buttons = buildList {
									if (canView(source)) {
										add(curTr.runButton("btn.info", "/snap info ${meta.id}", ChatFormatting.AQUA))
									}
									if (canPin(source)) {
										if (meta.pinned) {
											add(curTr.runButton("btn.unpin", "/snap unpin ${meta.id}", ChatFormatting.GOLD))
										} else {
											add(
												curTr.runButton(
													"btn.pin",
													"/snap pin ${meta.id}",
													ChatFormatting.YELLOW,
													hover = curTr.literal("btn.pin_hover"),
												),
											)
										}
									}
									if (canNote(source)) {
										val noteKey = if (meta.note.isEmpty()) "btn.note_add" else "btn.note_edit"
										val prefill = if (meta.note.isEmpty()) "/snap note ${meta.id} " else "/snap note ${meta.id} ${meta.note}"
										add(
											curTr.suggestButton(
												noteKey,
												prefill,
												ChatFormatting.AQUA,
												hover = curTr.literal("btn.note_hover"),
											),
										)
									}
								},
							)
						}
						source.sendSuccess({ msg }, false)

						if (coordinator.config.notifications.broadcastManualSnapshots) {
							val plainBroadcast = if (meta.note.isNotEmpty()) {
								curTr.notice("cmd.create.broadcast_note", initiatorName, meta.id, meta.note)
							} else {
								curTr.notice("cmd.create.broadcast", initiatorName, meta.id)
							}
							val viewBroadcast = plainBroadcast.copy().also {
								appendInlineButtons(
									it,
									listOf(curTr.runButton("btn.info", "/snap info ${meta.id}", ChatFormatting.AQUA)),
								)
							}
							for (p in server.playerList.players) {
								if (p.uuid != initiatorUuid) {
									p.sendSystemMessage(if (canView(p)) viewBroadcast else plainBroadcast)
								}
							}
						}
					}
					is CreateOutcome.SpaceInsufficient ->
						source.sendFailure(curTr.error("cmd.create.failed_space"))
					is CreateOutcome.Busy ->
						source.sendFailure(curTr.warn("cmd.busy"))
					is CreateOutcome.Stopping ->
						source.sendFailure(curTr.warn("cmd.stopping"))
					is CreateOutcome.Failed ->
						source.sendFailure(curTr.error(if (canAdmin(source)) "cmd.create.failed_admin" else "cmd.create.failed_user"))
				}
			}
		}
		return 1
	}

	private fun handleList(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		filter: SnapshotListFilter,
		page: Int,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		val isPlayer = isPlayerSource(source)
		val view = coordinator.catalogView

		var resolvedCreator: String? = null
		val entries: List<SnapshotMeta> = when (filter) {
			SnapshotListFilter.All -> view.entries
			SnapshotListFilter.Auto -> view.autoEntries
			SnapshotListFilter.Scheduled -> view.scheduledEntries
			SnapshotListFilter.Startup -> view.startupEntries
			SnapshotListFilter.Shutdown -> view.shutdownEntries
			SnapshotListFilter.Manual -> view.manualEntries
			SnapshotListFilter.PreRestore -> view.preRestoreEntries
			SnapshotListFilter.Pinned -> view.pinnedEntries
			is SnapshotListFilter.ByCreator -> {
				when (val parsed = parseCreatorQuery(filter.creator)) {
					CreatorQueryParseResult.Empty -> {
						source.sendFailure(tr.warn("cmd.list.creator_invalid"))
						return 0
					}
					is CreatorQueryParseResult.TooLong -> {
						source.sendFailure(tr.warn("cmd.list.creator_too_long", parsed.maxChars))
						return 0
					}
					is CreatorQueryParseResult.Valid -> {
						resolvedCreator = view.creatorDisplayByKey[parsed.lookupKey] ?: parsed.cleanCreator
						view.entriesByCreatorKey[parsed.lookupKey].orEmpty()
					}
				}
			}
		}

		if (view.entries.isEmpty()) {
			sendCatalogEmptyNotice(source, tr, isPlayer)
			return 1
		}

		if (entries.isEmpty()) {
			val emptyMsg = when (filter) {
				is SnapshotListFilter.ByCreator ->
					tr.notice("cmd.list.creator_empty_result", truncateNotePreview(resolvedCreator ?: filter.creator, MAX_INLINE_NOTE_PREVIEW))
				else ->
					tr.notice("cmd.list.filtered_empty", formatFilterLabel(tr, filter, resolvedCreator))
			}
			if (isPlayer) {
				appendInlineButtons(emptyMsg, buildFilteredEmptyButtons(tr))
			}
			source.sendSuccess({ emptyMsg }, false)
			return 1
		}

		val totalPages = ((entries.size - 1) / PAGE_SIZE) + 1
		if (page > totalPages) {
			source.sendFailure(tr.warn("cmd.list.page_invalid", totalPages))
			return 0
		}

		val start = (page - 1) * PAGE_SIZE
		val end = minOf(start + PAGE_SIZE, entries.size)
		val pageEntries = entries.subList(start, end)
		val nowMs = coordinator.clock.millis()
		val zoneId = coordinator.config.retention.resolveZoneId()
		val nowClock = tr.formatClockTime(nowMs, zoneId)
		val header = if (filter == SnapshotListFilter.All) {
			tr.prefixed("cmd.list.header", ChatFormatting.GOLD, page, totalPages, entries.size, nowClock)
		} else {
			tr.prefixed(
				"cmd.list.header_filtered",
				ChatFormatting.GOLD,
				formatFilterLabel(tr, filter, resolvedCreator),
				page,
				totalPages,
				entries.size,
				nowClock,
			)
		}

		renderSnapshotPage(
			source = source,
			coordinator = coordinator,
			tr = tr,
			isPlayer = isPlayer,
			header = header,
			pageEntries = pageEntries,
			page = page,
			totalPages = totalPages,
			nowMs = nowMs,
			zoneId = zoneId,
			isFiltered = filter != SnapshotListFilter.All,
			highlightTerms = emptyList(),
			pageCommand = { targetPage -> buildListPageCommand(filter, targetPage, resolvedCreator) },
		)
		return 1
	}

	private fun handleSearch(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		rawQuery: String,
		page: Int,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		val isPlayer = isPlayerSource(source)

		val parsed = when (val result = parseSearchQuery(rawQuery)) {
			SearchQueryParseResult.Empty -> {
				source.sendFailure(tr.warn("cmd.search.query_empty"))
				return 0
			}
			is SearchQueryParseResult.TooLong -> {
				source.sendFailure(tr.warn("cmd.search.query_too_long", result.maxChars))
				return 0
			}
			is SearchQueryParseResult.TooManyTerms -> {
				source.sendFailure(tr.warn("cmd.search.too_many_terms", result.maxTerms))
				return 0
			}
			is SearchQueryParseResult.Valid -> result
		}

		val view = coordinator.catalogView
		if (view.entries.isEmpty()) {
			sendCatalogEmptyNotice(source, tr, isPlayer)
			return 1
		}

		val searchResult = searchNotedEntriesPage(view.notedEntries, parsed.terms, page, PAGE_SIZE)
		if (searchResult.totalMatches == 0) {
			val emptyMsg = tr.notice("cmd.search.empty_result", truncateNotePreview(parsed.displayQuery, MAX_INLINE_NOTE_PREVIEW))
			if (isPlayer) {
				appendInlineButtons(emptyMsg, buildFilteredEmptyButtons(tr))
			}
			source.sendSuccess({ emptyMsg }, false)
			return 1
		}

		val totalPages = ((searchResult.totalMatches - 1) / PAGE_SIZE) + 1
		if (page > totalPages) {
			source.sendFailure(tr.warn("cmd.list.page_invalid", totalPages))
			return 0
		}

		val nowMs = coordinator.clock.millis()
		val zoneId = coordinator.config.retention.resolveZoneId()
		val nowClock = tr.formatClockTime(nowMs, zoneId)
		val header = tr.prefixed(
			"cmd.search.header",
			ChatFormatting.GOLD,
			truncateNotePreview(parsed.displayQuery, MAX_HEADER_QUERY_PREVIEW),
			page,
			totalPages,
			searchResult.totalMatches,
			nowClock,
		)

		renderSnapshotPage(
			source = source,
			coordinator = coordinator,
			tr = tr,
			isPlayer = isPlayer,
			header = header,
			pageEntries = searchResult.pageEntries,
			page = page,
			totalPages = totalPages,
			nowMs = nowMs,
			zoneId = zoneId,
			isFiltered = true,
			highlightTerms = parsed.terms,
			pageCommand = { targetPage -> buildSearchPageCommand(parsed.displayQuery, targetPage) },
		)
		return 1
	}

	private fun sendCatalogEmptyNotice(source: CommandSourceStack, tr: ServerTranslator, isPlayer: Boolean) {
		val emptyMsg = tr.notice("cmd.list.empty")
		if (isPlayer && canCreate(source)) {
			appendInlineButtons(emptyMsg, listOf(buildCreateButton(tr, short = false)))
		}
		source.sendSuccess({ emptyMsg }, false)
	}

	private fun buildFilteredEmptyButtons(tr: ServerTranslator): List<Component> =
		listOf(
			tr.runButton("btn.all", "/snap list", ChatFormatting.WHITE, hover = tr.literal("btn.all_hover")),
			buildFilterButton(tr),
			buildSearchButton(tr),
		)

	private fun renderSnapshotPage(
		source: CommandSourceStack,
		coordinator: SnapshotCoordinator,
		tr: ServerTranslator,
		isPlayer: Boolean,
		header: Component,
		pageEntries: List<SnapshotMeta>,
		page: Int,
		totalPages: Int,
		nowMs: Long,
		zoneId: ZoneId,
		isFiltered: Boolean,
		highlightTerms: List<String>,
		pageCommand: (Int) -> String,
	) {
		val pendingRestoreId = coordinator.currentPendingRestore()?.targetId
		val badgePinned = tr.literal("badge.pinned").withStyle(ChatFormatting.YELLOW)
		val badgeRestore = tr.literal("badge.staged_restore").withStyle(ChatFormatting.RED)

		source.sendSuccess({ header }, false)

		if (!isPlayer) {
			for (entry in pageEntries) {
				val listTs = tr.formatListTimestamp(nowMs, entry.createdAtEpochMs, zoneId)
				val triggerTag = tr.formatHoverTriggerTag(entry)
				val notePreview = if (highlightTerms.isEmpty()) {
					truncateNotePreview(entry.note)
				} else {
					buildSearchNotePreview(entry.note, highlightTerms)
				}
				val entryBody = buildListEntryBody(
					tr = tr,
					entry = entry,
					triggerTag = triggerTag,
					listTs = listTs,
					pendingRestoreId = pendingRestoreId,
					notePreview = notePreview,
					badgePinned = badgePinned,
					badgeRestore = badgeRestore,
					highlightTerms = highlightTerms,
				)
				source.sendSuccess({ entryBody }, false)
			}
			return
		}

		val formatter = DISPLAY_TIME_FORMAT.withZone(zoneId)
		val hasRestorePerm = canRestore(source)
		val hasDeletePerm = canDelete(source)
		val hoverPreset = ListHoverPreset(tr)
		val restoreHover = if (hasRestorePerm) tr.twoLineHover("btn.icon.restore_hover", "hint.suggest_enter") else null
		val restoreDisabledHover = if (hasRestorePerm) tr.literal("btn.icon.restore_disabled_hover") else null
		val deletePinnedHover = if (hasDeletePerm) tr.literal("btn.icon.delete_pinned_hover") else null
		val deleteRestoreHover = if (hasDeletePerm) tr.literal("btn.icon.delete_restore_hover") else null
		val deleteActiveHover = if (hasDeletePerm) tr.twoLineHover("btn.icon.delete_hover", "hint.suggest_enter") else null
		val hasLeadingIcons = hasRestorePerm || hasDeletePerm

		for (entry in pageEntries) {
			val exactTs = formatter.format(Instant.ofEpochMilli(entry.createdAtEpochMs))
			val listTs = tr.formatListTimestamp(nowMs, entry.createdAtEpochMs, zoneId)
			val relTs = tr.formatRelativeAge(nowMs, entry.createdAtEpochMs)
			val listTriggerTag = tr.formatListTriggerTag(entry)
			val hoverTriggerTag = tr.formatHoverTriggerTag(entry)
			val notePreview = if (highlightTerms.isEmpty()) {
				truncateNotePreview(entry.note)
			} else {
				buildSearchNotePreview(entry.note, highlightTerms)
			}

			val entryBody = buildListEntryBody(
				tr = tr,
				entry = entry,
				triggerTag = listTriggerTag,
				listTs = listTs,
				pendingRestoreId = pendingRestoreId,
				notePreview = notePreview,
				badgePinned = badgePinned,
				badgeRestore = badgeRestore,
				highlightTerms = highlightTerms,
			)
			val hoverCard = buildListHoverCard(tr, entry, hoverTriggerTag, exactTs, relTs, hoverPreset)
			entryBody.withStyle {
				it.withHoverEvent(HoverEvent.ShowText(hoverCard))
					.withClickEvent(ClickEvent.RunCommand("/snap info ${entry.id}"))
			}

			if (!hasLeadingIcons) {
				source.sendSuccess({ entryBody }, false)
				continue
			}

			val row = Component.empty()
			if (hasRestorePerm) {
				val restoreIcon = if (entry.id == pendingRestoreId) {
					tr.disabledButton("btn.icon.restore", restoreDisabledHover!!)
				} else {
					tr.suggestButton(
						"btn.icon.restore",
						"/snap restore ${entry.id}",
						ChatFormatting.GOLD,
						hover = restoreHover,
					)
				}
				row.append(restoreIcon).append(Component.literal(" "))
			}
			if (hasDeletePerm) {
				val deleteIcon = when {
					entry.pinned ->
						tr.disabledButton("btn.icon.delete", deletePinnedHover!!)
					entry.id == pendingRestoreId ->
						tr.disabledButton("btn.icon.delete", deleteRestoreHover!!)
					else ->
						tr.suggestButton(
							"btn.icon.delete",
							"/snap delete ${entry.id}",
							ChatFormatting.RED,
							hover = deleteActiveHover,
						)
				}
				row.append(deleteIcon).append(Component.literal(" "))
			}
			row.append(entryBody)
			source.sendSuccess({ row }, false)
		}

		val footerButtons = buildList {
			if (totalPages > 1) {
				if (page > 1) {
					add(
						tr.runButton(
							"cmd.list.nav_prev",
							pageCommand(page - 1),
							ChatFormatting.AQUA,
							hover = tr.literal("cmd.list.nav_prev_hover"),
						),
					)
				} else {
					add(tr.disabledButton("cmd.list.nav_prev", tr.literal("cmd.list.nav_prev_disabled_hover")))
				}
				if (page < totalPages) {
					add(
						tr.runButton(
							"cmd.list.nav_next",
							pageCommand(page + 1),
							ChatFormatting.AQUA,
							hover = tr.literal("cmd.list.nav_next_hover"),
						),
					)
				} else {
					add(tr.disabledButton("cmd.list.nav_next", tr.literal("cmd.list.nav_next_disabled_hover")))
				}
			}
			if (isFiltered) {
				add(tr.runButton("btn.all", "/snap list", ChatFormatting.WHITE, hover = tr.literal("btn.all_hover")))
			}
			add(buildFilterButton(tr))
			add(buildSearchButton(tr))
			if (canCreate(source)) {
				add(buildCreateButton(tr, short = true))
			}
			add(tr.runButton("btn.status", "/snap status", ChatFormatting.WHITE))
		}
		val nav = Component.empty()
		footerButtons.forEachIndexed { idx, btn ->
			if (idx > 0) nav.append(Component.literal(" "))
			nav.append(btn)
		}
		source.sendSuccess({ nav }, false)
	}

	private fun formatFilterLabel(tr: ServerTranslator, filter: SnapshotListFilter, resolvedCreator: String? = null): String = when (filter) {
		SnapshotListFilter.All -> ""
		SnapshotListFilter.Auto -> tr.raw("cmd.list.filter.auto")
		SnapshotListFilter.Scheduled -> tr.raw("trigger.scheduled")
		SnapshotListFilter.Startup -> tr.raw("trigger.startup")
		SnapshotListFilter.Shutdown -> tr.raw("trigger.shutdown")
		SnapshotListFilter.Manual -> tr.raw("trigger.manual")
		SnapshotListFilter.PreRestore -> tr.raw("trigger.pre_restore")
		SnapshotListFilter.Pinned -> tr.raw("cmd.list.filter.pinned")
		is SnapshotListFilter.ByCreator ->
			tr.raw("cmd.list.filter.by_creator", truncateNotePreview(resolvedCreator ?: filter.creator, MAX_HEADER_QUERY_PREVIEW))
	}

	internal fun triggerFilterSlug(trigger: SnapshotTrigger): String = when (trigger) {
		SnapshotTrigger.SCHEDULED -> "scheduled"
		SnapshotTrigger.STARTUP -> "startup"
		SnapshotTrigger.SHUTDOWN -> "shutdown"
		SnapshotTrigger.MANUAL -> "manual"
		SnapshotTrigger.PRE_RESTORE -> "pre-restore"
	}

	internal fun buildListPageCommand(filter: SnapshotListFilter, page: Int, resolvedCreator: String? = null): String {
		val pageSuffix = if (page > 1) " $page" else ""
		return when (filter) {
			SnapshotListFilter.All -> "/snap list$pageSuffix"
			SnapshotListFilter.Auto -> "/snap list auto$pageSuffix"
			SnapshotListFilter.Scheduled -> "/snap list scheduled$pageSuffix"
			SnapshotListFilter.Startup -> "/snap list startup$pageSuffix"
			SnapshotListFilter.Shutdown -> "/snap list shutdown$pageSuffix"
			SnapshotListFilter.Manual -> "/snap list manual$pageSuffix"
			SnapshotListFilter.PreRestore -> "/snap list pre-restore$pageSuffix"
			SnapshotListFilter.Pinned -> "/snap list pinned$pageSuffix"
			is SnapshotListFilter.ByCreator -> {
				val creatorArg = StringArgumentType.escapeIfRequired(resolvedCreator ?: filter.creator)
				"/snap list by $creatorArg$pageSuffix"
			}
		}
	}

	internal fun buildSearchPageCommand(displayQuery: String, page: Int): String =
		"/snap search --page $page $displayQuery"

	internal fun parseCreatorQuery(rawCreator: String): CreatorQueryParseResult {
		val cleaned = SnapshotMeta.sanitizeInlineText(rawCreator, maxLength = null, collapseSpaces = true)
		if (cleaned.isEmpty()) return CreatorQueryParseResult.Empty
		if (cleaned.length > MAX_CREATOR_QUERY_LENGTH) return CreatorQueryParseResult.TooLong(MAX_CREATOR_QUERY_LENGTH)
		return CreatorQueryParseResult.Valid(cleanCreator = cleaned, lookupKey = cleaned.lowercase(Locale.ROOT))
	}

	internal fun parseSearchQuery(rawQuery: String): SearchQueryParseResult {
		val cleaned = SnapshotMeta.sanitizeInlineText(rawQuery, maxLength = null, collapseSpaces = true)
		if (cleaned.isEmpty()) return SearchQueryParseResult.Empty
		if (cleaned.length > MAX_SEARCH_QUERY_LENGTH) return SearchQueryParseResult.TooLong(MAX_SEARCH_QUERY_LENGTH)
		val rawTokens = cleaned.split(' ')
		val uniqueTerms = ArrayList<String>(minOf(rawTokens.size, MAX_SEARCH_TERMS))
		val seen = HashSet<String>(rawTokens.size)
		for (token in rawTokens) {
			if (token.isEmpty()) continue
			val lower = token.lowercase(Locale.ROOT)
			if (seen.add(lower)) {
				if (uniqueTerms.size >= MAX_SEARCH_TERMS) {
					return SearchQueryParseResult.TooManyTerms(MAX_SEARCH_TERMS)
				}
				uniqueTerms.add(lower)
			}
		}
		if (uniqueTerms.isEmpty()) return SearchQueryParseResult.Empty
		return SearchQueryParseResult.Valid(displayQuery = cleaned, terms = uniqueTerms)
	}

	internal fun searchNotedEntriesPage(
		notedEntries: List<SnapshotMeta>,
		terms: List<String>,
		page: Int,
		pageSize: Int = PAGE_SIZE,
	): SearchPageResult {
		val safePageSize = pageSize.coerceAtLeast(1)
		val start = (page.toLong() - 1L) * safePageSize.toLong()
		val end = start + safePageSize.toLong()
		var total = 0
		val pageEntries = ArrayList<SnapshotMeta>(safePageSize)
		for (entry in notedEntries) {
			if (matchesAllSearchTerms(entry.note, terms)) {
				val idx = total.toLong()
				if (idx >= start && idx < end) {
					pageEntries.add(entry)
				}
				total++
			}
		}
		return SearchPageResult(totalMatches = total, pageEntries = pageEntries)
	}

	private fun matchesAllSearchTerms(note: String, terms: List<String>): Boolean {
		for (term in terms) {
			if (!note.contains(term, ignoreCase = true)) return false
		}
		return true
	}

	internal fun buildListEntryBody(
		tr: ServerTranslator,
		entry: SnapshotMeta,
		triggerTag: String,
		listTs: String,
		pendingRestoreId: Long?,
		notePreview: String,
		badgePinned: Component,
		badgeRestore: Component,
		highlightTerms: List<String> = emptyList(),
	): MutableComponent {
		val entryBody = Component.literal("#${entry.id}").withStyle(ChatFormatting.AQUA)
			.append(Component.literal(" [$triggerTag]").withStyle(ChatFormatting.GRAY))
			.append(Component.literal(" $listTs").withStyle(ChatFormatting.WHITE))
		if (entry.pinned) {
			entryBody.append(Component.literal(" ")).append(badgePinned)
		}
		if (entry.id == pendingRestoreId) {
			entryBody.append(Component.literal(" ")).append(badgeRestore)
		}
		appendNotePreview(entryBody, tr, notePreview, highlightTerms)
		return entryBody
	}

	internal fun buildStatusLatestValue(
		tr: ServerTranslator,
		latest: SnapshotMeta,
		relTs: String,
		notePreview: String,
	): MutableComponent {
		val latestVal = Component.literal("#${latest.id}").withStyle(ChatFormatting.AQUA)
			.append(Component.literal(" [${tr.formatHoverTriggerTag(latest)}]").withStyle(ChatFormatting.GRAY))
			.append(Component.literal(" $relTs").withStyle(ChatFormatting.WHITE))
		appendNotePreview(latestVal, tr, notePreview)
		return latestVal
	}

	private fun appendNotePreview(
		target: MutableComponent,
		tr: ServerTranslator,
		notePreview: String,
		highlightTerms: List<String> = emptyList(),
	) {
		if (notePreview.isNotEmpty()) {
			target.append(tr.literal("cmd.list.note_sep").withStyle(ChatFormatting.GRAY))
				.append(
					if (highlightTerms.isEmpty()) {
						Component.literal(notePreview).withStyle(ChatFormatting.WHITE)
					} else {
						buildHighlightedNoteComponent(notePreview, highlightTerms)
					},
				)
		}
	}

	private fun handleInfo(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		val isPlayer = isPlayerSource(source)
		val view = coordinator.catalogView
		val entry = view.entriesById[id]
		if (entry == null) {
			source.sendFailure(tr.error("cmd.not_found", id))
			return 0
		}

		val formatter = DISPLAY_TIME_FORMAT.withZone(coordinator.config.retention.resolveZoneId())
		val created = formatter.format(Instant.ofEpochMilli(entry.createdAtEpochMs))
		val relTime = tr.formatRelativeAge(coordinator.clock.millis(), entry.createdAtEpochMs)
		val pendingRestoreId = coordinator.currentPendingRestore()?.targetId

		val header = tr.prefixed("cmd.info.header", ChatFormatting.GOLD, entry.id)
		if (entry.id == view.latestSnapshotId) {
			header.append(Component.literal(" ")).append(tr.literal("badge.latest").withStyle(ChatFormatting.GREEN))
		}
		if (entry.id == pendingRestoreId) {
			header.append(Component.literal(" ")).append(tr.literal("badge.staged_restore").withStyle(ChatFormatting.RED))
		}

		val createdVal = Component.literal(created).withStyle(ChatFormatting.WHITE)
			.append(tr.literal("info.value.age_suffix", relTime).withStyle(ChatFormatting.GRAY))
		val triggerVal = tr.formatInfoTriggerValue(entry)
		if (isPlayer) {
			val filterCmd = "/snap list ${triggerFilterSlug(entry.trigger)}"
			val filterHover = tr.literal("info.trigger_filter_hover", tr.raw(entry.trigger.langKey))
			triggerVal.withStyle {
				it.withClickEvent(ClickEvent.RunCommand(filterCmd))
					.withHoverEvent(HoverEvent.ShowText(filterHover))
			}
		}
		val creatorVal = Component.literal(tr.formatCreator(entry)).withStyle(ChatFormatting.WHITE)
		if (isPlayer && entry.trigger.hasUserCreator) {
			val parsedCreator = parseCreatorQuery(entry.initiatorName)
			if (parsedCreator is CreatorQueryParseResult.Valid) {
				val creatorCmd = buildListPageCommand(SnapshotListFilter.ByCreator(parsedCreator.cleanCreator), page = 1)
				val creatorHover = tr.literal("info.creator_filter_hover", parsedCreator.cleanCreator)
				creatorVal.withStyle {
					it.withClickEvent(ClickEvent.RunCommand(creatorCmd))
						.withHoverEvent(HoverEvent.ShowText(creatorHover))
				}
			}
		}
		val protectionVal: Component = if (isPlayer && canPin(source)) {
			if (entry.pinned) {
				tr.runButton(
					"btn.state_pinned",
					"/snap unpin ${entry.id}",
					ChatFormatting.YELLOW,
					hover = tr.literal("btn.state_pinned_hover"),
				)
			} else {
				tr.runButton(
					"btn.state_unpinned",
					"/snap pin ${entry.id}",
					ChatFormatting.WHITE,
					hover = tr.twoLineHover("btn.state_unpinned_hover", "btn.pin_hover"),
				)
			}
		} else if (entry.pinned) {
			tr.literal("info.value.pinned").withStyle(ChatFormatting.YELLOW)
		} else {
			tr.literal("info.value.unpinned").withStyle(ChatFormatting.WHITE)
		}

		val durationVal = tr.literal("info.value.duration_main", entry.totalDurationMs).withStyle(ChatFormatting.WHITE)
			.append(tr.literal("info.value.duration_detail", entry.saveDurationMs, entry.ioctlDurationMs).withStyle(ChatFormatting.GRAY))

		val noteLine = tr.labeled(
			"info.label.note",
			if (entry.note.isEmpty()) {
				tr.literal("info.value.note_none").withStyle(ChatFormatting.GRAY)
			} else {
				Component.literal(entry.note).withStyle(ChatFormatting.WHITE)
			},
		)
		if (isPlayer && canNote(source)) {
			val noteButtons = buildList {
				if (entry.note.isEmpty()) {
					add(
						tr.suggestButton(
							"btn.note_add_short",
							"/snap note ${entry.id} ",
							ChatFormatting.AQUA,
							hover = tr.literal("btn.note_hover"),
						),
					)
				} else {
					add(
						tr.suggestButton(
							"btn.note_edit_short",
							"/snap note ${entry.id} ${entry.note}",
							ChatFormatting.AQUA,
							hover = tr.literal("btn.note_hover"),
						),
					)
					add(tr.runButton("btn.note_clear_short", "/snap note clear ${entry.id}", ChatFormatting.WHITE))
				}
			}
			appendInlineButtons(noteLine, noteButtons)
		}

		source.sendSuccess({ header }, false)
		source.sendSuccess({ tr.labeled("info.label.created", createdVal) }, false)
		source.sendSuccess({ tr.labeled("info.label.trigger", triggerVal) }, false)
		source.sendSuccess({ tr.labeled("info.label.creator", creatorVal) }, false)
		source.sendSuccess({ tr.labeled("info.label.protection", protectionVal) }, false)
		source.sendSuccess({ tr.labeled("info.label.duration", durationVal) }, false)
		source.sendSuccess({ noteLine }, false)

		if (isPlayer) {
			val actionButtons = buildList {
				if (canRestore(source)) {
					if (entry.id == pendingRestoreId) {
						add(tr.runButton("btn.cancel_restore", "/snap restore cancel", ChatFormatting.WHITE))
					} else {
						add(
							tr.suggestButton(
								"btn.restore",
								"/snap restore ${entry.id}",
								ChatFormatting.GOLD,
								hover = tr.literal("hint.suggest_enter"),
							),
						)
					}
				}
				if (canDelete(source) && !entry.pinned && entry.id != pendingRestoreId) {
					add(
						tr.suggestButton(
							"btn.delete",
							"/snap delete ${entry.id}",
							ChatFormatting.RED,
							hover = tr.literal("hint.suggest_enter"),
						),
					)
				}
				add(tr.runButton("btn.back_list", "/snap list", ChatFormatting.WHITE))
			}
			val actionsVal = Component.empty()
			actionButtons.forEachIndexed { idx, btn ->
				if (idx > 0) actionsVal.append(Component.literal(" "))
				actionsVal.append(btn)
			}
			source.sendSuccess({ tr.labeled("info.label.actions", actionsVal) }, false)
		}
		return 1
	}

	private fun handleDelete(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val server = source.server
		val isPlayer = isPlayerSource(source)
		val actorName = source.textName
		coordinator.submitDelete(id, actorName = actorName) { outcome ->
			server.execute {
				val tr = translatorProvider()
				when (outcome) {
					is DeleteOutcome.Success -> source.sendSuccess({ tr.success("cmd.delete.success", id) }, false)
					is DeleteOutcome.NotFound -> source.sendFailure(tr.error("cmd.not_found", id))
					is DeleteOutcome.Pinned -> {
						val msg = tr.warn("cmd.delete.pinned", id)
						if (isPlayer && canPin(source)) {
							appendInlineButtons(
								msg,
								listOf(tr.runButton("btn.unpin", "/snap unpin $id", ChatFormatting.GOLD)),
							)
						}
						source.sendFailure(msg)
					}
					is DeleteOutcome.StagedForRestore -> {
						val msg = tr.warn("cmd.delete.staged_restore", id)
						if (isPlayer && canRestore(source)) {
							appendInlineButtons(
								msg,
								listOf(tr.runButton("btn.cancel_restore", "/snap restore cancel", ChatFormatting.WHITE)),
							)
						}
						source.sendFailure(msg)
					}
					is DeleteOutcome.Busy -> source.sendFailure(tr.warn("cmd.busy"))
					is DeleteOutcome.Stopping -> source.sendFailure(tr.warn("cmd.stopping"))
					is DeleteOutcome.Failed ->
						source.sendFailure(tr.error(if (canAdmin(source)) "cmd.delete.failed_admin" else "cmd.delete.failed_user", id))
				}
			}
		}
		return 1
	}

	private fun handlePin(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
		pinned: Boolean,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val server = source.server
		val isPlayer = isPlayerSource(source)
		val actorName = source.textName
		coordinator.submitSetPinned(id, pinned, actorName = actorName) { outcome ->
			server.execute {
				val tr = translatorProvider()
				when (outcome) {
					is PinOutcome.Updated -> {
						val key = if (pinned) "cmd.pin.success" else "cmd.unpin.success"
						val msg = tr.success(key, id)
						if (isPlayer) {
							val pendingRestoreId = coordinator.currentPendingRestore()?.targetId
							appendInlineButtons(
								target = msg,
								buttons = buildList {
									if (canView(source)) {
										add(tr.runButton("btn.info", "/snap info $id", ChatFormatting.AQUA))
									}
									if (canPin(source)) {
										if (pinned) {
											add(tr.runButton("btn.unpin", "/snap unpin $id", ChatFormatting.GOLD))
										} else {
											add(
												tr.runButton(
													"btn.pin",
													"/snap pin $id",
													ChatFormatting.YELLOW,
													hover = tr.literal("btn.pin_hover"),
												),
											)
										}
									}
									if (!pinned && canDelete(source) && id != pendingRestoreId) {
										add(
											tr.suggestButton(
												"btn.delete_short",
												"/snap delete $id",
												ChatFormatting.RED,
												hover = tr.literal("hint.suggest_enter"),
											),
										)
									}
								},
							)
						}
						source.sendSuccess({ msg }, false)
					}
					is PinOutcome.AlreadyInState -> {
						val key = if (pinned) "cmd.pin.already" else "cmd.unpin.already"
						source.sendSuccess({ tr.notice(key, id) }, false)
					}
					is PinOutcome.NotFound -> source.sendFailure(tr.error("cmd.not_found", id))
					is PinOutcome.Busy -> source.sendFailure(tr.warn("cmd.busy"))
					is PinOutcome.Stopping -> source.sendFailure(tr.warn("cmd.stopping"))
					is PinOutcome.Failed ->
						source.sendFailure(tr.error(if (canAdmin(source)) "cmd.pin.failed_admin" else "cmd.pin.failed_user", id))
				}
			}
		}
		return 1
	}

	private fun handleNoteSet(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
		rawNote: String,
	): Int {
		val sanitized = SnapshotMeta.sanitizeNote(rawNote)
		if (sanitized.isEmpty()) {
			val tr = translatorProvider()
			if (isPlayerSource(source)) {
				val msg = tr.warn("cmd.note.empty")
				if (canNote(source)) {
					appendInlineButtons(
						msg,
						listOf(tr.runButton("btn.note_clear", "/snap note clear $id", ChatFormatting.WHITE)),
					)
				}
				source.sendFailure(msg)
			} else {
				source.sendFailure(tr.warn("cmd.note.empty_console", id))
			}
			return 0
		}
		return submitNoteMutation(source, coordinatorProvider, translatorProvider, id, sanitized)
	}

	private fun handleNoteClear(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
	): Int = submitNoteMutation(source, coordinatorProvider, translatorProvider, id, "")

	private fun submitNoteMutation(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
		sanitizedNote: String,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val server = source.server
		val isPlayer = isPlayerSource(source)
		val actorName = source.textName
		coordinator.submitSetNote(id, sanitizedNote, actorName = actorName) { outcome ->
			server.execute {
				val tr = translatorProvider()
				when (outcome) {
					is NoteOutcome.Updated -> {
						val updatedNote = outcome.meta.note
						val prevClean = SnapshotMeta.sanitizeNote(outcome.previousNote)
						val msg = if (updatedNote.isEmpty()) {
							tr.success("cmd.note.cleared", id)
						} else {
							tr.success("cmd.note.updated", id, updatedNote)
						}
						if (isPlayer) {
							appendInlineButtons(
								target = msg,
								buttons = buildList {
									if (canView(source)) {
										add(tr.runButton("btn.info", "/snap info $id", ChatFormatting.AQUA))
									}
									if (canNote(source)) {
										val editKey = if (updatedNote.isEmpty()) "btn.note_add" else "btn.note_edit"
										val suggestCmd = if (updatedNote.isEmpty()) "/snap note $id " else "/snap note $id $updatedNote"
										add(
											tr.suggestButton(
												editKey,
												suggestCmd,
												ChatFormatting.AQUA,
												hover = tr.literal("btn.note_hover"),
											),
										)
										if (prevClean != updatedNote) {
											val undoCmd = if (prevClean.isEmpty()) "/snap note clear $id" else "/snap note $id $prevClean"
											val undoHover = if (prevClean.isEmpty()) {
												tr.literal("btn.note_undo_clear_hover")
											} else {
												tr.literal("btn.note_undo_restore_hover", prevClean)
											}
											add(tr.runButton("btn.note_undo", undoCmd, ChatFormatting.GOLD, hover = undoHover))
										}
									}
								},
							)
						}
						source.sendSuccess({ msg }, false)
					}
					is NoteOutcome.Unchanged -> source.sendSuccess({ tr.notice("cmd.note.unchanged", id) }, false)
					is NoteOutcome.NotFound -> source.sendFailure(tr.error("cmd.not_found", id))
					is NoteOutcome.Busy -> source.sendFailure(tr.warn("cmd.busy"))
					is NoteOutcome.Stopping -> source.sendFailure(tr.warn("cmd.stopping"))
					is NoteOutcome.Failed ->
						source.sendFailure(tr.error(if (canAdmin(source)) "cmd.note.failed_admin" else "cmd.note.failed_user", id))
				}
			}
		}
		return 1
	}

	private fun handlePrune(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		val server = source.server
		val actorName = source.textName
		source.sendSuccess({ tr.info("cmd.prune.started") }, false)
		coordinator.submitManualPrune(actorName = actorName) { outcome ->
			server.execute {
				val curTr = translatorProvider()
				when (outcome) {
					is PruneOutcome.Success -> {
						if (outcome.removedIds.isEmpty()) {
							source.sendSuccess({ curTr.notice("cmd.prune.none") }, false)
						} else {
							val idSummary = formatIdList(outcome.removedIds)
							source.sendSuccess({ curTr.success("cmd.prune.success", outcome.removedIds.size, idSummary) }, false)
						}
					}
					is PruneOutcome.Busy -> source.sendFailure(curTr.warn("cmd.busy"))
					is PruneOutcome.Stopping -> source.sendFailure(curTr.warn("cmd.stopping"))
					is PruneOutcome.Failed -> source.sendFailure(curTr.error("cmd.prune.failed"))
				}
			}
		}
		return 1
	}

	private fun handleRestoreRequest(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		val isPlayer = isPlayerSource(source)
		val callerUuid = source.player?.uuid
		val outcome = coordinator.requestRestore(id, callerUuid, source.textName)
		return when (outcome) {
			is RestoreStageOutcome.Prompted -> {
				val formatter = DISPLAY_TIME_FORMAT.withZone(coordinator.config.retention.resolveZoneId())
				val ts = formatter.format(Instant.ofEpochMilli(outcome.meta.createdAtEpochMs))
				val msg = tr.warn("cmd.restore.prompt_head", outcome.meta.id, ts)
				if (!coordinator.config.restore.keepPreRestoreSnapshots) {
					msg.append(tr.literal("cmd.restore.no_backup_warn").withStyle(ChatFormatting.RED))
				}
				if (isPlayer) {
					msg.append(tr.literal("cmd.restore.confirm_suffix", outcome.timeoutSeconds).withStyle(ChatFormatting.YELLOW))
					msg.append(Component.literal("\n  "))
					msg.append(buildRestoreConfirmCancelButtons(tr, outcome.meta.id))
				} else {
					msg.append(
						tr.literal("cmd.restore.confirm_suffix_console", outcome.meta.id, outcome.timeoutSeconds)
							.withStyle(ChatFormatting.YELLOW),
					)
				}
				source.sendSuccess({ msg }, false)
				1
			}
			is RestoreStageOutcome.AlreadyPending -> {
				val canConfirm = id == outcome.pendingTargetId && outcome.initiatorUuid == callerUuid
				if (isPlayer) {
					val msg = if (canConfirm) {
						tr.warn("cmd.restore.already_pending_self", outcome.pendingTargetId)
					} else {
						tr.warn("cmd.restore.already_pending_other", outcome.pendingTargetId, outcome.initiatorName)
					}
					val buttons = buildList {
						if (canConfirm) {
							add(
								tr.runButton(
									"cmd.restore.confirm_button",
									"/snap restore confirm ${outcome.pendingTargetId}",
									ChatFormatting.RED,
									bold = true,
								),
							)
						}
						add(tr.runButton("cmd.restore.cancel_button", "/snap restore cancel", ChatFormatting.WHITE))
					}
					appendInlineButtons(msg, buttons)
					source.sendFailure(msg)
				} else {
					val msg = if (canConfirm) {
						tr.warn("cmd.restore.already_pending_console", outcome.pendingTargetId)
					} else {
						tr.warn("cmd.restore.already_pending_console_cancel_only", outcome.pendingTargetId, outcome.initiatorName)
					}
					source.sendFailure(msg)
				}
				0
			}
			is RestoreStageOutcome.NotFound -> {
				source.sendFailure(tr.error("cmd.not_found", id))
				0
			}
			is RestoreStageOutcome.Stopping -> {
				source.sendFailure(tr.warn("cmd.stopping"))
				0
			}
		}
	}

	private fun handleRestoreConfirm(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
		id: Long,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val server = source.server
		val isPlayer = isPlayerSource(source)
		val outcome = coordinator.confirmRestore(
			targetId = id,
			callerUuid = source.player?.uuid,
			onCountdownBroadcast = { secondsLeft, targetId ->
				val curTr = translatorProvider()
				val plainMsg = curTr.warn("cmd.restore.countdown", secondsLeft, targetId)
				val restoreMsg = plainMsg.copy().also {
					appendInlineButtons(
						it,
						listOf(curTr.runButton("cmd.restore.cancel_button", "/snap restore cancel", ChatFormatting.WHITE)),
					)
				}
				for (p in server.playerList.players) {
					p.sendSystemMessage(if (canRestore(p)) restoreMsg else plainMsg)
				}
				server.sendSystemMessage(plainMsg)
			},
			onExecuteHalt = {
				val disconnectMsg = translatorProvider().literal("cmd.restore.disconnect")
				for (p in ArrayList(server.playerList.players)) {
					p.connection.disconnect(disconnectMsg)
				}
				server.halt(false)
			},
		)

		val tr = translatorProvider()
		return when (outcome) {
			is RestoreConfirmOutcome.Confirmed -> {
				val msg = tr.warn("cmd.restore.confirmed", outcome.targetId, outcome.countdownSeconds)
				if (isPlayer && canRestore(source)) {
					appendInlineButtons(
						msg,
						listOf(tr.runButton("cmd.restore.cancel_button", "/snap restore cancel", ChatFormatting.WHITE)),
					)
				}
				source.sendSuccess({ msg }, false)
				1
			}
			is RestoreConfirmOutcome.NoPending -> {
				source.sendFailure(tr.warn("cmd.restore.no_pending"))
				0
			}
			is RestoreConfirmOutcome.Expired -> {
				source.sendFailure(tr.warn("cmd.restore.expired"))
				0
			}
			is RestoreConfirmOutcome.TargetMismatch -> {
				val msg = tr.warn("cmd.restore.target_mismatch", id, outcome.expectedTargetId)
				if (isPlayer && canRestore(source)) {
					appendInlineButtons(
						msg,
						listOf(tr.runButton("cmd.restore.cancel_button", "/snap restore cancel", ChatFormatting.WHITE)),
					)
				}
				source.sendFailure(msg)
				0
			}
			is RestoreConfirmOutcome.WrongInitiator -> {
				val msg = tr.warn("cmd.restore.wrong_initiator", outcome.expectedInitiatorName)
				if (isPlayer && canRestore(source)) {
					appendInlineButtons(
						msg,
						listOf(tr.runButton("cmd.restore.cancel_button", "/snap restore cancel", ChatFormatting.WHITE)),
					)
				}
				source.sendFailure(msg)
				0
			}
			is RestoreConfirmOutcome.TargetMissing -> {
				source.sendFailure(tr.error(if (canAdmin(source)) "cmd.restore.failed_admin" else "cmd.restore.failed_user"))
				0
			}
			is RestoreConfirmOutcome.Stopping -> {
				source.sendFailure(tr.warn("cmd.stopping"))
				0
			}
			is RestoreConfirmOutcome.Failed -> {
				source.sendFailure(tr.error(if (canAdmin(source)) "cmd.restore.failed_admin" else "cmd.restore.failed_user"))
				0
			}
		}
	}

	private fun handleRestoreCancel(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		return when (coordinator.cancelRestore(actorName = source.textName)) {
			is RestoreCancelOutcome.Cancelled -> {
				source.sendSuccess({ tr.success("cmd.restore.cancelled") }, false)
				1
			}
			is RestoreCancelOutcome.NothingToCancel -> {
				source.sendFailure(tr.warn("cmd.restore.cancel_none"))
				0
			}
			is RestoreCancelOutcome.TooLate -> {
				source.sendFailure(tr.error("cmd.restore.cancel_too_late"))
				0
			}
			is RestoreCancelOutcome.Failed -> {
				source.sendFailure(tr.error(if (canAdmin(source)) "cmd.restore.cancel_failed_admin" else "cmd.restore.cancel_failed_user"))
				0
			}
		}
	}

	private fun handleStatus(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		val isPlayer = isPlayerSource(source)
		val spaceEval = coordinator.refreshSpaceEvaluation() ?: coordinator.catalogView.lastSpaceEval
		val view = coordinator.catalogView
		val hasAdminPerm = canAdmin(source)
		val hasRestorePerm = canRestore(source)

		val stateColor = when (view.workerState) {
			WorkerState.IDLE -> ChatFormatting.WHITE
			WorkerState.CREATING, WorkerState.PRUNING, WorkerState.TRASHING -> ChatFormatting.AQUA
			WorkerState.DRAINING_RESTORE, WorkerState.STOPPING -> ChatFormatting.YELLOW
		}

		val nextSnapshotVal: Component = when {
			!coordinator.config.schedule.enabled ->
				tr.literal("cmd.status.next_disabled").withStyle(ChatFormatting.GRAY)
			coordinator.config.schedule.pauseWhenEmpty &&
				source.server.playerCount == 0 &&
				!coordinator.scheduler.dirtySinceLastScheduledSnapshot ->
				tr.literal("cmd.status.next_idle_main").withStyle(ChatFormatting.WHITE)
					.append(tr.literal("cmd.status.next_idle_sub").withStyle(ChatFormatting.GRAY))
			else -> {
				val secs = coordinator.secondsUntilNextScheduled()
				if (secs == null) {
					tr.literal("cmd.status.next_disabled").withStyle(ChatFormatting.GRAY)
				} else {
					tr.literal("cmd.status.next_in", tr.formatDurationSeconds(secs)).withStyle(ChatFormatting.WHITE)
				}
			}
		}

		val countVal = buildStatusCountValue(tr, view, isPlayer)

		source.sendSuccess({ tr.prefixed("cmd.status.header", ChatFormatting.GOLD) }, false)
		source.sendSuccess({ tr.labeled("status.label.state", tr.literal(view.workerState.langKey).withStyle(stateColor)) }, false)
		source.sendSuccess({ tr.labeled("status.label.count", countVal) }, false)

		val latest = view.latestSnapshotId?.let { view.entriesById[it] }
		if (latest == null) {
			source.sendSuccess({ tr.labeled("status.label.latest", tr.literal("cmd.status.latest_none").withStyle(ChatFormatting.GRAY)) }, false)
		} else {
			val relTs = tr.formatRelativeAge(coordinator.clock.millis(), latest.createdAtEpochMs)
			val notePreview = truncateNotePreview(latest.note)
			val latestVal = buildStatusLatestValue(tr, latest, relTs, notePreview)
			val latestLine = tr.labeled("status.label.latest", latestVal)
			if (isPlayer) {
				appendInlineButtons(
					latestLine,
					listOf(tr.runButton("btn.info", "/snap info ${latest.id}", ChatFormatting.AQUA)),
				)
			}
			source.sendSuccess({ latestLine }, false)
		}

		source.sendSuccess({ tr.labeled("status.label.next", nextSnapshotVal) }, false)

		if (spaceEval != null) {
			if (hasAdminPerm) {
				val statusKey = when {
					spaceEval.status == SpaceStatus.CRITICAL && spaceEval.isMetadataExhaustion -> "cmd.status.space_critical_metadata"
					spaceEval.status == SpaceStatus.CRITICAL -> "cmd.status.space_critical"
					spaceEval.status == SpaceStatus.WARN -> "cmd.status.space_warn"
					else -> "cmd.status.space_ok"
				}
				val color = when (spaceEval.status) {
					SpaceStatus.HEALTHY -> ChatFormatting.GREEN
					SpaceStatus.WARN -> ChatFormatting.YELLOW
					SpaceStatus.CRITICAL -> ChatFormatting.RED
				}
				var spaceStyle = Style.EMPTY.withColor(color)
				if (isPlayer) {
					val hover = buildSpaceHover(tr, spaceEval, coordinator.config.storage)
					spaceStyle = spaceStyle.withHoverEvent(HoverEvent.ShowText(hover))
				}
				val spaceValue = if (spaceEval.report.totalBytes > 0L) {
					tr.literal("cmd.status.space_detail_value", spaceEval.usableGiBFormatted, spaceEval.totalGiBFormatted, tr.raw(statusKey))
				} else {
					tr.literal("cmd.status.space_value", spaceEval.usableGiBFormatted, tr.raw(statusKey))
				}.withStyle(spaceStyle)
				source.sendSuccess({ tr.labeled("status.label.space", spaceValue) }, false)
			} else if (spaceEval.status == SpaceStatus.CRITICAL) {
				source.sendSuccess(
					{ tr.labeled("status.label.storage", tr.literal("cmd.status.space_paused_value").withStyle(ChatFormatting.RED)) },
					false,
				)
			}
		}

		val callerUuid = source.player?.uuid
		val pendingRestore = coordinator.currentPendingRestore()
		if (pendingRestore != null && (hasRestorePerm || hasAdminPerm || (pendingRestore.initiatorUuid != null && pendingRestore.initiatorUuid == callerUuid))) {
			val restoreVal = if (pendingRestore.isConfirmedCountdown) {
				tr.literal("cmd.status.pending_restore_countdown", pendingRestore.targetId, pendingRestore.remainingSeconds)
					.withStyle(ChatFormatting.RED)
			} else {
				tr.literal(
					"cmd.status.pending_restore_confirm",
					pendingRestore.targetId,
					pendingRestore.initiatorName,
					pendingRestore.remainingSeconds,
				).withStyle(ChatFormatting.YELLOW)
			}
			val restoreLine = tr.labeled("status.label.restore", restoreVal)
			if (isPlayer && hasRestorePerm) {
				val buttons = buildList {
					if (!pendingRestore.isConfirmedCountdown && pendingRestore.initiatorUuid == callerUuid) {
						add(
							tr.runButton(
								"cmd.restore.confirm_button",
								"/snap restore confirm ${pendingRestore.targetId}",
								ChatFormatting.RED,
								bold = true,
							),
						)
					}
					add(tr.runButton("cmd.restore.cancel_button", "/snap restore cancel", ChatFormatting.WHITE))
				}
				appendInlineButtons(restoreLine, buttons)
			}
			source.sendSuccess({ restoreLine }, false)
		}

		val alert = view.activeAlert
		val canSeeAlert = hasAdminPerm || hasRestorePerm || (alert?.initiatorUuid != null && alert.initiatorUuid == callerUuid)
		if (alert != null && canSeeAlert) {
			val alertBody = when (alert.kind) {
				SessionAlertKind.RESTORE_ABORTED_FAIL_OPEN ->
					if (alert.targetId > 0L) {
						tr.literal("alert.restore_failed_join", alert.targetId)
					} else {
						tr.literal("alert.restore_failed_corrupt_join")
					}
				SessionAlertKind.PRE_RESTORE_ARCHIVE_FAILED ->
					tr.literal("alert.pre_restore_archive_failed_join", alert.targetId)
			}.withStyle(ChatFormatting.RED)
			val alertLine = tr.labeled("status.label.alert", alertBody)
			if (isPlayer && hasAdminPerm) {
				appendInlineButtons(
					alertLine,
					listOf(tr.runButton("btn.dismiss_alert", "/snap dismiss", ChatFormatting.YELLOW)),
				)
			}
			source.sendSuccess({ alertLine }, false)
		}

		if (isPlayer) {
			val quickButtons = buildList {
				add(tr.runButton("btn.list", "/snap list", ChatFormatting.AQUA))
				add(buildSearchButton(tr))
				if (canCreate(source)) {
					add(buildCreateButton(tr, short = false))
				}
				if (hasAdminPerm) {
					add(
						tr.suggestButton(
							"btn.prune",
							"/snap prune",
							ChatFormatting.YELLOW,
							hover = tr.literal("hint.suggest_enter"),
						),
					)
					add(tr.runButton("btn.reload", "/snap reload", ChatFormatting.WHITE))
				}
			}
			val actionsVal = Component.empty()
			quickButtons.forEachIndexed { idx, btn ->
				if (idx > 0) actionsVal.append(Component.literal(" "))
				actionsVal.append(btn)
			}
			source.sendSuccess({ tr.labeled("status.label.actions", actionsVal) }, false)
		}
		return 1
	}

	private fun handleDismiss(
		source: CommandSourceStack,
		coordinatorProvider: () -> SnapshotCoordinator?,
		translatorProvider: () -> ServerTranslator,
	): Int {
		val coordinator = coordinatorProvider() ?: return 0
		val tr = translatorProvider()
		return if (coordinator.dismissAlert(actorName = source.textName)) {
			source.sendSuccess({ tr.success("cmd.alert.dismissed") }, false)
			1
		} else {
			source.sendSuccess({ tr.notice("cmd.alert.none") }, false)
			0
		}
	}

	private fun buildCreateButton(tr: ServerTranslator, short: Boolean): MutableComponent =
		tr.suggestButton(
			labelKey = if (short) "btn.create_short" else "btn.create",
			command = "/snap create ",
			color = ChatFormatting.GREEN,
			hover = tr.twoLineHover("btn.create_hover", "btn.create_hover_sub"),
		)

	private fun buildFilterButton(tr: ServerTranslator): MutableComponent =
		tr.suggestButton(
			labelKey = "btn.filter",
			command = "/snap list ",
			color = ChatFormatting.AQUA,
			hover = tr.twoLineHover("btn.filter_hover", "btn.filter_hover_sub"),
		)

	private fun buildSearchButton(tr: ServerTranslator): MutableComponent =
		tr.suggestButton(
			labelKey = "btn.search",
			command = "/snap search ",
			color = ChatFormatting.AQUA,
			hover = tr.twoLineHover("btn.search_hover", "btn.search_hover_sub"),
		)

	internal fun buildStatusCountValue(
		tr: ServerTranslator,
		view: SnapshotCatalogView,
		isPlayer: Boolean,
	): MutableComponent {
		fun segment(
			textKey: String,
			count: Int,
			color: ChatFormatting,
			command: String?,
			hover: Component? = null,
		): MutableComponent {
			val comp = tr.literal(textKey, count).withStyle(color)
			if (isPlayer && count > 0 && command != null) {
				comp.withStyle { style ->
					var updated = style.withClickEvent(ClickEvent.RunCommand(command))
					if (hover != null) {
						updated = updated.withHoverEvent(HoverEvent.ShowText(hover))
					}
					updated
				}
			}
			return comp
		}

		val result = Component.empty()
		result.append(
			segment(
				textKey = "cmd.status.count_main",
				count = view.entries.size,
				color = ChatFormatting.WHITE,
				command = "/snap list",
				hover = tr.literal("btn.all_hover"),
			),
		)
		val sep = tr.literal("cmd.status.count_sep").withStyle(ChatFormatting.GRAY)
		result.append(tr.literal("cmd.status.count_open").withStyle(ChatFormatting.GRAY))
		result.append(
			segment(
				textKey = "cmd.status.count_scheduled",
				count = view.scheduledCount,
				color = ChatFormatting.GRAY,
				command = "/snap list scheduled",
				hover = tr.literal("cmd.status.count_filter_hover", tr.raw("trigger.scheduled")),
			),
		)
		if (view.lifecycleCount > 0) {
			val (lifecycleCmd, lifecycleHoverLabel) = when {
				view.startupCount > 0 && view.shutdownCount == 0 ->
					"/snap list startup" to tr.raw("trigger.startup")
				view.shutdownCount > 0 && view.startupCount == 0 ->
					"/snap list shutdown" to tr.raw("trigger.shutdown")
				else ->
					"/snap list auto" to tr.raw("cmd.list.filter.auto")
			}
			result.append(sep.copy())
			result.append(
				segment(
					textKey = "cmd.status.count_lifecycle",
					count = view.lifecycleCount,
					color = ChatFormatting.GRAY,
					command = lifecycleCmd,
					hover = tr.literal("cmd.status.count_filter_hover", lifecycleHoverLabel),
				),
			)
		}
		result.append(sep.copy())
		result.append(
			segment(
				textKey = "cmd.status.count_manual",
				count = view.manualCount,
				color = ChatFormatting.GRAY,
				command = "/snap list manual",
				hover = tr.literal("cmd.status.count_filter_hover", tr.raw("trigger.manual")),
			),
		)
		result.append(sep.copy())
		result.append(
			segment(
				textKey = "cmd.status.count_pre_restore",
				count = view.preRestoreCount,
				color = ChatFormatting.GRAY,
				command = "/snap list pre-restore",
				hover = tr.literal("cmd.status.count_filter_hover", tr.raw("trigger.pre_restore")),
			),
		)
		result.append(tr.literal("cmd.status.count_pinned_sep").withStyle(ChatFormatting.GRAY))
		result.append(
			segment(
				textKey = "cmd.status.count_pinned",
				count = view.pinnedCount,
				color = ChatFormatting.GRAY,
				command = "/snap list pinned",
				hover = tr.literal("cmd.status.count_filter_hover", tr.raw("cmd.list.filter.pinned")),
			),
		)
		if (view.pendingTrashCount > 0) {
			result.append(tr.literal("cmd.status.trash_suffix", view.pendingTrashCount).withStyle(ChatFormatting.GRAY))
		}
		result.append(tr.literal("cmd.status.count_close").withStyle(ChatFormatting.GRAY))
		return result
	}

	internal class ListHoverPreset(tr: ServerTranslator) {
		val createdPrefix: Component = Component.literal("\n" + tr.raw("info.label.created").trimStart()).withStyle(ChatFormatting.GRAY)
		val creatorPrefix: Component = Component.literal("\n" + tr.raw("info.label.creator").trimStart()).withStyle(ChatFormatting.GRAY)
		val protectionPrefix: Component = Component.literal("\n" + tr.raw("info.label.protection").trimStart()).withStyle(ChatFormatting.GRAY)
		val durationPrefix: Component = Component.literal("\n" + tr.raw("info.label.duration").trimStart()).withStyle(ChatFormatting.GRAY)
		val notePrefix: Component = Component.literal("\n" + tr.raw("info.label.note").trimStart()).withStyle(ChatFormatting.GRAY)
		val pinnedVal: Component = tr.literal("info.value.pinned").withStyle(ChatFormatting.YELLOW)
		val unpinnedVal: Component = tr.literal("info.value.unpinned").withStyle(ChatFormatting.WHITE)
		val noteNoneVal: Component = tr.literal("info.value.note_none").withStyle(ChatFormatting.GRAY)
		val clickFooter: Component = tr.literal("cmd.list.hover_card_click").withStyle(ChatFormatting.AQUA)
	}

	internal fun buildListHoverCard(
		tr: ServerTranslator,
		entry: SnapshotMeta,
		triggerTag: String,
		exactTs: String,
		relTs: String,
		preset: ListHoverPreset = ListHoverPreset(tr),
	): MutableComponent {
		val card = tr.literal("cmd.list.hover_header", entry.id, triggerTag).withStyle(ChatFormatting.GOLD)
		card.append(preset.createdPrefix)
			.append(Component.literal(exactTs).withStyle(ChatFormatting.WHITE))
			.append(tr.literal("info.value.age_suffix", relTs).withStyle(ChatFormatting.GRAY))
		card.append(preset.creatorPrefix)
			.append(Component.literal(tr.formatCreator(entry)).withStyle(ChatFormatting.WHITE))
		card.append(preset.protectionPrefix)
			.append(if (entry.pinned) preset.pinnedVal else preset.unpinnedVal)
		card.append(preset.durationPrefix)
			.append(tr.literal("info.value.duration_main", entry.totalDurationMs).withStyle(ChatFormatting.WHITE))
			.append(tr.literal("info.value.duration_detail", entry.saveDurationMs, entry.ioctlDurationMs).withStyle(ChatFormatting.GRAY))
		card.append(preset.notePrefix)
			.append(
				if (entry.note.isEmpty()) {
					preset.noteNoneVal
				} else {
					Component.literal(entry.note).withStyle(ChatFormatting.WHITE)
				},
			)
		card.append(preset.clickFooter)
		return card
	}

	internal fun buildSpaceHover(
		tr: ServerTranslator,
		spaceEval: SpaceEvaluation,
		storageCfg: StorageConfig,
	): MutableComponent {
		val report = spaceEval.report
		val hover = if (report.totalBytes > 0L) {
			tr.literal("cmd.status.space_hover_usable_total", spaceEval.usableGiBFormatted, spaceEval.totalGiBFormatted)
				.withStyle(ChatFormatting.WHITE)
		} else {
			tr.literal("cmd.status.space_hover_usable_only", spaceEval.usableGiBFormatted)
				.withStyle(ChatFormatting.WHITE)
		}
		if (report.metadataTotalBytes > 0L && !report.hasMixedDataMetadataOnly) {
			hover.append(Component.literal("\n"))
			hover.append(
				tr.literal("cmd.status.space_hover_metadata", spaceEval.metadataFreeMiB, spaceEval.metadataTotalMiB)
					.withStyle(ChatFormatting.WHITE),
			)
		}
		hover.append(Component.literal("\n"))
		hover.append(
			tr.literal("cmd.status.space_hover_thresholds", storageCfg.warnFreeSpaceGiB, storageCfg.minFreeSpaceGiB)
				.withStyle(ChatFormatting.GRAY),
		)
		return hover
	}

	private fun buildRestoreConfirmCancelButtons(tr: ServerTranslator, targetId: Long): MutableComponent =
		Component.empty()
			.append(
				tr.runButton(
					labelKey = "cmd.restore.confirm_button",
					command = "/snap restore confirm $targetId",
					color = ChatFormatting.RED,
					bold = true,
				),
			)
			.append(Component.literal(" "))
			.append(
				tr.runButton(
					labelKey = "cmd.restore.cancel_button",
					command = "/snap restore cancel",
					color = ChatFormatting.WHITE,
				),
			)

	internal fun appendInlineButtons(target: MutableComponent, buttons: List<Component>) {
		for (btn in buttons) {
			target.append(Component.literal(" "))
			target.append(btn)
		}
	}

	internal fun truncateNotePreview(note: String, maxChars: Int = MAX_INLINE_NOTE_PREVIEW): String {
		if (note.length <= maxChars) return note
		val cut = (maxChars - 1).coerceAtLeast(1)
		val safeCut = if (Character.isHighSurrogate(note[cut - 1])) cut - 1 else cut
		return note.substring(0, safeCut).trimEnd() + "…"
	}

	internal fun buildSearchNotePreview(
		note: String,
		terms: List<String>,
		maxChars: Int = MAX_INLINE_NOTE_PREVIEW,
	): String {
		if (note.length <= maxChars || terms.isEmpty() || maxChars <= 2) {
			return truncateNotePreview(note, maxChars)
		}
		var firstStart = Int.MAX_VALUE
		var firstEnd = 0
		for (term in terms) {
			if (term.isEmpty()) continue
			val idx = note.indexOf(term, ignoreCase = true)
			if (idx >= 0 && (idx < firstStart || (idx == firstStart && idx + term.length > firstEnd))) {
				firstStart = idx
				firstEnd = idx + term.length
			}
		}
		if (firstStart == Int.MAX_VALUE || firstEnd <= maxChars - 1 || firstStart <= 3) {
			return truncateNotePreview(note, maxChars)
		}

		val middleWindow = maxChars - 2
		val matchLen = (firstEnd - firstStart).coerceAtMost(middleWindow)
		val maxLead = (middleWindow - matchLen).coerceAtLeast(0)
		val leadContext = (maxLead / 3).coerceIn(minOf(4, maxLead), minOf(10, maxLead))
		var start = (firstStart - leadContext).coerceAtLeast(1)
		if (Character.isLowSurrogate(note[start])) {
			start++
		}

		val tailWindow = maxChars - 1
		if (start + tailWindow >= note.length) {
			var tailStart = (note.length - tailWindow).coerceAtLeast(1)
			if (tailStart < note.length && Character.isLowSurrogate(note[tailStart])) {
				tailStart++
			}
			return "…" + note.substring(tailStart).trimStart()
		}

		var end = minOf(note.length, start + middleWindow)
		if (end > start && end < note.length && Character.isHighSurrogate(note[end - 1])) {
			end--
		}
		return "…" + note.substring(start, end).trim() + "…"
	}

	internal fun buildHighlightedNoteComponent(preview: String, terms: List<String>): MutableComponent {
		if (preview.isEmpty() || terms.isEmpty()) {
			return Component.literal(preview).withStyle(ChatFormatting.WHITE)
		}
		val rawSpans = ArrayList<IntArray>()
		for (term in terms) {
			if (term.isEmpty()) continue
			var searchFrom = 0
			while (searchFrom < preview.length) {
				val idx = preview.indexOf(term, startIndex = searchFrom, ignoreCase = true)
				if (idx < 0) break
				rawSpans.add(intArrayOf(idx, idx + term.length))
				searchFrom = idx + term.length
			}
		}
		if (rawSpans.isEmpty()) {
			return Component.literal(preview).withStyle(ChatFormatting.WHITE)
		}
		rawSpans.sortWith(compareBy<IntArray> { it[0] }.thenBy { it[1] })
		val merged = ArrayList<IntArray>(rawSpans.size)
		for (span in rawSpans) {
			if (merged.isEmpty() || span[0] > merged.last()[1]) {
				merged.add(span)
			} else if (span[1] > merged.last()[1]) {
				merged.last()[1] = span[1]
			}
		}
		val root = Component.empty()
		var cursor = 0
		for (span in merged) {
			if (span[0] > cursor) {
				root.append(Component.literal(preview.substring(cursor, span[0])).withStyle(ChatFormatting.WHITE))
			}
			root.append(Component.literal(preview.substring(span[0], span[1])).withStyle(ChatFormatting.YELLOW))
			cursor = span[1]
		}
		if (cursor < preview.length) {
			root.append(Component.literal(preview.substring(cursor)).withStyle(ChatFormatting.WHITE))
		}
		return root
	}

	internal fun formatIdList(ids: List<Long>): String {
		if (ids.size <= MAX_INLINE_PRUNE_IDS) {
			return ids.joinToString(", ") { "#$it" }
		}
		val shown = ids.take(MAX_INLINE_PRUNE_IDS).joinToString(", ") { "#$it" }
		return "$shown, ..."
	}
}
