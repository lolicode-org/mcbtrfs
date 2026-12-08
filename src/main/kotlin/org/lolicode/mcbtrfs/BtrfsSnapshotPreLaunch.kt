package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.ModConfig
import org.lolicode.mcbtrfs.core.RestoreShutdownController
import org.lolicode.mcbtrfs.core.SpaceMonitor
import org.lolicode.mcbtrfs.core.SpaceStatus
import org.lolicode.mcbtrfs.nativefs.NativeBtrfsOps
import org.lolicode.mcbtrfs.preflight.PreflightChecker
import org.lolicode.mcbtrfs.preflight.PreflightFailedException
import org.lolicode.mcbtrfs.preflight.PreflightReport
import org.lolicode.mcbtrfs.preflight.WorldPathResolver
import org.lolicode.mcbtrfs.restore.EarlyBootRestoreResult
import org.lolicode.mcbtrfs.restore.RestoreEngine
import org.lolicode.mcbtrfs.restore.RestoreFatalException
import org.lolicode.mcbtrfs.storage.RestoreFailureAlert
import org.lolicode.mcbtrfs.storage.SnapshotRepository
import net.fabricmc.api.EnvType
import net.fabricmc.loader.api.FabricLoader
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint
import org.slf4j.LoggerFactory
import java.nio.file.Path

data class BootstrapContext(
	val gameDir: Path,
	val configPath: Path,
	val initialConfig: ModConfig,
	val preflight: PreflightReport,
	val repository: SnapshotRepository,
	val initialAlert: RestoreFailureAlert?,
)

/**
 * Fabric `PreLaunchEntrypoint`: executes strictly before Minecraft `Bootstrap` and before any
 * other mod's `ModInitializer` touches `world/` (e.g. Ledger SQLite, Carpet `carpet.conf`, or `session.lock`).
 */
object BtrfsSnapshotPreLaunch : PreLaunchEntrypoint {
	private val LOGGER = LoggerFactory.getLogger("mcbtrfs")

	@Volatile
	var bootstrapContext: BootstrapContext? = null
		private set

	override fun onPreLaunch() {
		RestoreShutdownController.reset()

		val loader = FabricLoader.getInstance()
		if (loader.environmentType != EnvType.SERVER) {
			LOGGER.warn("mcbtrfs is a dedicated server mod; skipping pre-launch on {}", loader.environmentType)
			return
		}

		val gameDir = loader.gameDir.toAbsolutePath().normalize()
		// Vanilla net.minecraft.server.Main resolves eula.txt, server.properties, and default --universe (".")
		// relative to process working directory rather than FabricLoader.gameDir.
		val workingDir = Path.of("").toAbsolutePath().normalize()
		val launchArgs = loader.getLaunchArguments(true)
		val resolved = WorldPathResolver.resolve(workingDir, launchArgs)
		if (resolved.skipBootstrap) {
			LOGGER.info("Skipping Btrfs snapshot preflight ({})", resolved.skipReason)
			return
		}

		val configPath = ModConfig.defaultConfigPath(gameDir)
		val config = try {
			ModConfig.loadOrCreate(configPath)
		} catch (e: Exception) {
			LOGGER.error("Failed to load configuration from {}", configPath, e)
			throw PreflightFailedException("Invalid mcbtrfs configuration at '$configPath': ${e.message}", e)
		}

		val snapshotRoot = config.resolveSnapshotRoot(gameDir)
		val preflight = try {
			PreflightChecker.validate(
				worldDir = resolved.worldDir,
				snapshotRootDir = snapshotRoot,
				levelName = resolved.levelName,
				ops = NativeBtrfsOps,
			)
		} catch (e: PreflightFailedException) {
			LOGGER.error("========================================================================")
			LOGGER.error("BTRFS SNAPSHOT PREFLIGHT CHECK FAILED — BLOCKING SERVER STARTUP")
			LOGGER.error("  {}", e.message)
			LOGGER.error("  World path: {}", resolved.worldDir)
			LOGGER.error("  Snapshot root: {}", snapshotRoot)
			LOGGER.error("========================================================================")
			throw e
		}

		LOGGER.info(
			"Btrfs preflight passed: world='{}' (subvolId={}, uuid={}, fsid={}), snapshotDir='{}'",
			preflight.worldDir,
			preflight.worldSubvolInfo.treeId,
			preflight.worldSubvolInfo.uuid,
			preflight.fsInfo.fsid,
			preflight.levelSnapDir,
		)

		val repo = SnapshotRepository(preflight.levelSnapDir, NativeBtrfsOps)
		repo.ensureLayout()

		val mcVersion = loader.getModContainer("minecraft")
			.map { it.metadata.version.friendlyString }
			.orElse("26.4")

		val restoreResult = try {
			RestoreEngine.executeIfPending(
				worldDir = preflight.worldDir,
				levelName = preflight.levelName,
				mcVersion = mcVersion,
				config = config,
				repo = repo,
				ops = NativeBtrfsOps,
				spaceCheck = {
					val eval = SpaceMonitor.evaluate(preflight.levelSnapDir, config.storage, NativeBtrfsOps)
					if (eval.status == SpaceStatus.CRITICAL) eval.technicalReason else null
				},
			)
		} catch (e: RestoreFatalException) {
			LOGGER.error("========================================================================")
			LOGGER.error("BTRFS RESTORE RECOVERY FAILED CLOSED — BLOCKING SERVER STARTUP")
			LOGGER.error("  {}", e.message)
			LOGGER.error("========================================================================")
			throw e
		}

		val initialAlert = when (restoreResult) {
			is EarlyBootRestoreResult.NonePending -> null
			is EarlyBootRestoreResult.Restored -> {
				LOGGER.info(
					"Early-boot restore applied snapshot #{} (pre-restore backup: {})",
					restoreResult.targetId,
					restoreResult.preRestoreId?.let { "#$it" } ?: "none",
				)
				restoreResult.archiveAlert?.also { alert ->
					LOGGER.warn(
						"Previous world could not be archived as PRE_RESTORE; preserved at '{}' (reason: {})",
						alert.recoveryPath ?: "unknown",
						alert.technicalReason,
					)
				}
			}
			is EarlyBootRestoreResult.FailedOpen -> restoreResult.alert
		}

		bootstrapContext = BootstrapContext(
			gameDir = gameDir,
			configPath = configPath,
			initialConfig = config,
			preflight = preflight,
			repository = repo,
			initialAlert = initialAlert,
		)
	}
}
