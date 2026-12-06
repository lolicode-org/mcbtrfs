package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.command.SnapshotCommands
import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.core.CreateOutcome
import org.lolicode.mcbtrfs.core.MinecraftWorldQuiescer
import org.lolicode.mcbtrfs.core.SnapshotCoordinator
import org.lolicode.mcbtrfs.core.SpaceEvaluation
import org.lolicode.mcbtrfs.core.SpaceStatus
import org.lolicode.mcbtrfs.i18n.ServerTranslator
import org.lolicode.mcbtrfs.nativefs.NativeBtrfsOps
import org.lolicode.mcbtrfs.storage.SessionAlertKind
import org.lolicode.mcbtrfs.storage.SnapshotTrigger
import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.event.Event
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.resources.Identifier
import net.minecraft.server.MinecraftServer
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

object BtrfsSnapshotMod : ModInitializer {
	const val MOD_ID: String = "mcbtrfs"

	private val LOGGER = LoggerFactory.getLogger(MOD_ID)
	private val LATE_STOPPED_PHASE: Identifier = Identifier.fromNamespaceAndPath(MOD_ID, "late_stopped")

	@Volatile
	private var coordinator: SnapshotCoordinator? = null

	@Volatile
	private var translator: ServerTranslator = ServerTranslator.load(ServerTranslator.DEFAULT_LOCALE)

	@Volatile
	private var pollTimer: ScheduledExecutorService? = null

	fun id(path: String): Identifier = Identifier.fromNamespaceAndPath(MOD_ID, path)

	override fun onInitialize() {
		val ctx = BtrfsSnapshotPreLaunch.bootstrapContext
		if (ctx == null) {
			LOGGER.info("mcbtrfs runtime disabled (pre-launch was skipped)")
			return
		}

		translator = ServerTranslator.load(ctx.initialConfig.language)

		CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
			SnapshotCommands.register(
				dispatcher = dispatcher,
				coordinatorProvider = { coordinator },
				translatorProvider = { translator },
				reloadAction = { actorName -> reloadConfig(ctx, actorName) },
			)
		}

		ServerLifecycleEvents.SERVER_STARTED.register { server ->
			val coord = SnapshotCoordinator(
				worldDir = ctx.preflight.worldDir,
				levelName = ctx.preflight.levelName,
				mcVersion = server.serverVersion,
				initialConfig = ctx.initialConfig,
				repo = ctx.repository,
				ops = NativeBtrfsOps,
				quiescer = MinecraftWorldQuiescer(server),
				initialAlert = ctx.initialAlert,
			)
			coord.onSpaceStatusAlert = { eval -> broadcastSpaceAlert(server, eval) }
			coord.onScheduledSnapshotCompleted = { meta ->
				if (coord.config.notifications.broadcastScheduledSnapshots) {
					server.execute {
						val tr = translator
						val plainMsg = tr.info("cmd.create.scheduled_broadcast", meta.id)
						val viewMsg = plainMsg.copy().also {
							SnapshotCommands.appendInlineButtons(
								it,
								listOf(tr.runButton("btn.info", "/snap info ${meta.id}", ChatFormatting.AQUA)),
							)
						}
						for (p in server.playerList.players) {
							p.sendSystemMessage(if (SnapshotCommands.canView(p)) viewMsg else plainMsg)
						}
						server.sendSystemMessage(plainMsg)
					}
				}
			}
			coord.initializeOnStartup()
			coordinator = coord

			// Drive scheduler & restore countdown via a wall-clock daemon timer dispatching onto server.execute()
			// rather than END_SERVER_TICK, because Minecraft 26.3's `pause-when-empty-seconds` skips tickServer()
			// when 0 players are online while still draining server.execute() tasks cleanly.
			val timer = Executors.newSingleThreadScheduledExecutor { r ->
				Thread(r, "mcbtrfs-timer").apply { isDaemon = true }
			}
			timer.scheduleAtFixedRate({
				try {
					server.execute {
						coordinator?.tickServer { server.playerCount }
					}
				} catch (_: Exception) {
					// Server shutting down / executor rejected
				}
			}, 500L, 500L, TimeUnit.MILLISECONDS)
			pollTimer = timer

			if (coord.config.schedule.snapshotOnStartup) {
				coord.submitCreate(
					trigger = SnapshotTrigger.STARTUP,
					pinned = false,
					note = "",
					initiatorUuid = null,
					initiatorName = "Startup",
					onlinePlayersSupplier = { server.playerCount },
				) { outcome ->
					if (outcome is CreateOutcome.Failed) {
						LOGGER.error("Startup snapshot failed", outcome.error)
					}
				}
			}
		}

		ServerPlayConnectionEvents.JOIN.register { handler, _, server ->
			val coord = coordinator ?: return@register
			coord.onPlayerJoin()

			val player = handler.player
			val isSysAdmin = SnapshotCommands.canAdmin(player)
			val isRestoreAlertViewer = isSysAdmin || SnapshotCommands.canRestore(player)
			val alert = coord.consumeAlertForJoiningPlayer(player.uuid, isRestoreAlertViewer)
			val criticalSpace = coord.consumeCriticalSpaceAlertForJoiningAdmin(player.uuid, isSysAdmin)
			if (alert != null || criticalSpace != null) {
				server.execute {
					val tr = translator
					if (alert != null) {
						val alertMsg = when (alert.kind) {
							SessionAlertKind.RESTORE_ABORTED_FAIL_OPEN ->
								if (alert.targetId > 0L) {
									tr.error("alert.restore_failed_join", alert.targetId)
								} else {
									tr.error("alert.restore_failed_corrupt_join")
								}
							SessionAlertKind.PRE_RESTORE_ARCHIVE_FAILED ->
								tr.error("alert.pre_restore_archive_failed_join", alert.targetId)
						}
						if (SnapshotCommands.canAdmin(player)) {
							SnapshotCommands.appendInlineButtons(
								alertMsg,
								listOf(tr.runButton("btn.dismiss_alert", "/snap dismiss", ChatFormatting.YELLOW)),
							)
						}
						player.sendSystemMessage(alertMsg)
					}
					if (criticalSpace != null) {
						val spaceMsg = if (criticalSpace.isMetadataExhaustion) {
							tr.error("alert.low_space_critical_metadata")
						} else {
							tr.error("alert.low_space_critical", criticalSpace.usableGiBFormatted)
						}
						player.sendSystemMessage(spaceMsg)
					}
				}
			}
		}

		ServerLifecycleEvents.SERVER_STOPPING.register { _ ->
			pollTimer?.shutdownNow()
			pollTimer = null
			coordinator?.onServerStopping()
		}

		ServerLifecycleEvents.SERVER_STOPPED.addPhaseOrdering(Event.DEFAULT_PHASE, LATE_STOPPED_PHASE)
		ServerLifecycleEvents.SERVER_STOPPED.register(LATE_STOPPED_PHASE) { _ ->
			coordinator?.onServerStopped()
		}
	}

	private fun reloadConfig(ctx: BootstrapContext, actorName: String): Boolean {
		return try {
			val reloaded = ModConfig.loadOrCreate(ctx.configPath)
			val prevSnapDir = coordinator?.config?.snapshotDir ?: ctx.initialConfig.snapshotDir
			if (reloaded.snapshotDir != prevSnapDir) {
				LOGGER.warn(
					"snapshotDir changed in config ('{}' -> '{}'); path changes take effect after server restart.",
					prevSnapDir,
					reloaded.snapshotDir,
				)
			}
			translator = ServerTranslator.load(reloaded.language)
			coordinator?.updateConfig(reloaded)
			LOGGER.info("Reloaded mcbtrfs configuration (language={}, by={})", translator.activeLocale, actorName)
			true
		} catch (e: Exception) {
			LOGGER.error("Failed to reload configuration from {} (by={})", ctx.configPath, actorName, e)
			false
		}
	}

	private fun broadcastSpaceAlert(server: MinecraftServer, eval: SpaceEvaluation) {
		val logMsg = eval.technicalReason ?: "Low Btrfs disk space"
		if (eval.status == SpaceStatus.CRITICAL) {
			LOGGER.error("CRITICAL DISK SPACE: {}", logMsg)
		} else {
			LOGGER.warn("LOW DISK SPACE: {}", logMsg)
		}
		server.execute {
			val tr = translator
			val msg = when {
				eval.status == SpaceStatus.CRITICAL && eval.isMetadataExhaustion ->
					tr.error("alert.low_space_critical_metadata")
				eval.status == SpaceStatus.CRITICAL ->
					tr.error("alert.low_space_critical", eval.usableGiBFormatted)
				else ->
					tr.warn("alert.low_space_warn", eval.usableGiBFormatted)
			}
			for (player in server.playerList.players) {
				if (SnapshotCommands.canAdmin(player)) {
					player.sendSystemMessage(msg)
				}
			}
		}
	}
}
