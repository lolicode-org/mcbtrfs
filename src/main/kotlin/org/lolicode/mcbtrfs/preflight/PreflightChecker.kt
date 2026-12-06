package org.lolicode.mcbtrfs.preflight

import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.FsInfo
import org.lolicode.mcbtrfs.nativefs.SubvolInfo
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet
import java.util.Properties

class PreflightFailedException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class ResolvedWorldLocation(
	val skipBootstrap: Boolean,
	val skipReason: String? = null,
	val universeDir: Path,
	val levelName: String,
	val worldDir: Path,
)

data class PreflightReport(
	val worldDir: Path,
	val levelSnapDir: Path,
	val levelName: String,
	val fsInfo: FsInfo,
	val worldSubvolInfo: SubvolInfo,
	val hasNoCowWarning: Boolean,
)

/**
 * Resolves the Minecraft dedicated server world directory during `PreLaunchEntrypoint`,
 * matching Vanilla `net.minecraft.server.Main` JOpt Simple CLI parsing (both `--` and `-` forms)
 * and resolving `server.properties`, `eula.txt`, and relative `--universe` against process CWD.
 */
object WorldPathResolver {
	fun resolve(workingDir: Path, launchArgs: Array<String>): ResolvedWorldLocation {
		val normalizedWorkDir = workingDir.toAbsolutePath().normalize()
		var universeArg: String? = null
		var worldArg: String? = null

		var i = 0
		while (i < launchArgs.size) {
			val arg = launchArgs[i]
			val normalizedOpt = normalizeJoptFlag(arg)
			when {
				normalizedOpt == "help" || normalizedOpt == "h" || normalizedOpt == "?" ||
					normalizedOpt == "version" || normalizedOpt == "initSettings" -> {
					return ResolvedWorldLocation(
						skipBootstrap = true,
						skipReason = "Launch flag '$arg' present",
						universeDir = normalizedWorkDir,
						levelName = "world",
						worldDir = normalizedWorkDir.resolve("world"),
					)
				}
				normalizedOpt == "universe" -> {
					if (i + 1 < launchArgs.size) {
						universeArg = launchArgs[++i]
					}
				}
				normalizedOpt == "world" -> {
					if (i + 1 < launchArgs.size) {
						worldArg = launchArgs[++i]
					}
				}
				normalizedOpt != null && normalizedOpt.startsWith("universe=") -> {
					universeArg = normalizedOpt.substringAfter('=')
				}
				normalizedOpt != null && normalizedOpt.startsWith("world=") -> {
					worldArg = normalizedOpt.substringAfter('=')
				}
			}
			i++
		}

		// Skip on brand-new server before EULA is accepted so Vanilla can write eula.txt / server.properties.
		val eulaPath = normalizedWorkDir.resolve("eula.txt")
		if (!isEulaAccepted(eulaPath)) {
			return ResolvedWorldLocation(
				skipBootstrap = true,
				skipReason = "eula.txt is missing or not accepted yet",
				universeDir = normalizedWorkDir,
				levelName = "world",
				worldDir = normalizedWorkDir.resolve("world"),
			)
		}

		val universeDir = if (universeArg.isNullOrBlank()) {
			normalizedWorkDir
		} else {
			val p = Path.of(universeArg)
			if (p.isAbsolute) p.normalize() else normalizedWorkDir.resolve(p).normalize()
		}

		val levelName = worldArg?.takeIf { it.isNotBlank() }
			?: readLevelNameFromProperties(normalizedWorkDir.resolve("server.properties"))
			?: "world"

		val worldDir = universeDir.resolve(levelName).normalize()
		return ResolvedWorldLocation(
			skipBootstrap = false,
			universeDir = universeDir,
			levelName = levelName,
			worldDir = worldDir,
		)
	}

	private fun normalizeJoptFlag(arg: String): String? = when {
		arg.startsWith("--") -> arg.substring(2)
		arg.startsWith("-") && arg.length > 1 -> arg.substring(1)
		else -> null
	}

	internal fun isEulaAccepted(eulaPath: Path): Boolean {
		if (!Files.isRegularFile(eulaPath, LinkOption.NOFOLLOW_LINKS)) return false
		return try {
			val props = Properties()
			props.load(StringReader(Files.readString(eulaPath, StandardCharsets.UTF_8)))
			props.getProperty("eula")?.trim()?.equals("true", ignoreCase = true) == true
		} catch (_: Exception) {
			false
		}
	}

	internal fun readLevelNameFromProperties(propertiesPath: Path): String? {
		if (!Files.isRegularFile(propertiesPath, LinkOption.NOFOLLOW_LINKS)) return null
		return try {
			val props = Properties()
			props.load(StringReader(Files.readString(propertiesPath, StandardCharsets.UTF_8)))
			props.getProperty("level-name")?.trim()?.takeIf { it.isNotEmpty() }
		} catch (_: Exception) {
			null
		}
	}
}

/**
 * Strict fail-fast startup validator verifying Btrfs subvolume topology before Minecraft opens `session.lock`.
 */
object PreflightChecker {
	private val LOGGER = LoggerFactory.getLogger("mcbtrfs")

	fun validate(
		worldDir: Path,
		snapshotRootDir: Path,
		levelName: String,
		ops: BtrfsOps,
	): PreflightReport {
		val absWorld = worldDir.toAbsolutePath().normalize()
		val absSnapRoot = snapshotRootDir.toAbsolutePath().normalize()
		val levelSnapDir = absSnapRoot.resolve(levelName).normalize()

		// Guard against path-traversal level-name values like `../escape` placing snapshots outside snapshotDir
		if (levelSnapDir == absSnapRoot || !levelSnapDir.startsWith(absSnapRoot)) {
			throw PreflightFailedException(
				"Resolved snapshot directory '$levelSnapDir' escapes configured snapshot root '$absSnapRoot' " +
					"(check level-name='$levelName' in server.properties).",
			)
		}

		// 1. world/ must exist as a real directory (not a symlink)
		if (Files.isSymbolicLink(absWorld)) {
			throw PreflightFailedException(
				"World path '$absWorld' is a symbolic link. It must be an inline Btrfs subvolume directory.",
			)
		}
		if (!Files.isDirectory(absWorld, LinkOption.NOFOLLOW_LINKS)) {
			throw PreflightFailedException(
				"World directory '$absWorld' does not exist or is not a directory. " +
					"Create it as a Btrfs subvolume first (e.g. `btrfs subvolume create \"$absWorld\"`).",
			)
		}

		// 2. Both world/ and snapshotDir (or its nearest existing ancestor) must be on Btrfs
		if (!ops.isBtrfs(absWorld)) {
			throw PreflightFailedException(
				"World directory '$absWorld' is not on a Btrfs filesystem.",
			)
		}
		val snapCheckAnchor = findExistingAncestor(levelSnapDir)
			?: throw PreflightFailedException("Snapshot directory '$levelSnapDir' has no existing parent directory.")
		if (!ops.isBtrfs(snapCheckAnchor)) {
			throw PreflightFailedException(
				"Snapshot directory '$levelSnapDir' (checked ancestor '$snapCheckAnchor') is not on a Btrfs filesystem.",
			)
		}

		// 3. Same Btrfs filesystem (16-byte fsid equality — never st_dev!)
		val worldFsInfo = try {
			ops.getFsInfo(absWorld)
		} catch (e: Exception) {
			throw PreflightFailedException("Failed to query BTRFS_IOC_FS_INFO on world directory '$absWorld'.", e)
		}
		val snapFsInfo = try {
			ops.getFsInfo(snapCheckAnchor)
		} catch (e: Exception) {
			throw PreflightFailedException("Failed to query BTRFS_IOC_FS_INFO on snapshot path '$snapCheckAnchor'.", e)
		}
		if (worldFsInfo.fsid != snapFsInfo.fsid) {
			throw PreflightFailedException(
				"World directory '$absWorld' (fsid=${worldFsInfo.fsid}) and snapshot directory '$levelSnapDir' " +
					"(fsid=${snapFsInfo.fsid}) are on DIFFERENT Btrfs filesystems. They must share the same Btrfs fsid.",
			)
		}

		// 4. world/ must be a genuine Btrfs subvolume root (ino == 256 + GET_SUBVOL_INFO)
		val worldIno = try {
			ops.getInodeNumber(absWorld)
		} catch (e: Exception) {
			throw PreflightFailedException("Failed to inspect inode number of '$absWorld'.", e)
		}
		if (worldIno != BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID) {
			throw PreflightFailedException(
				"World directory '$absWorld' is a plain directory (ino=$worldIno), NOT a Btrfs subvolume (expected ino=256). " +
					"Convert it into a Btrfs subvolume manually before starting the server.",
			)
		}
		val worldSubvolInfo = try {
			ops.getSubvolInfo(absWorld)
		} catch (e: Exception) {
			throw PreflightFailedException(
				"Failed to query Btrfs subvolume metadata on '$absWorld'. Verify it is a valid Btrfs subvolume.",
				e,
			)
		}

		// 5. world/ must NOT be a VFS mount root in /proc/self/mountinfo (renameat2 RENAME_EXCHANGE fails with -EBUSY)
		val realWorld = absWorld.toRealPath()
		val mountRoots = ops.listMountRoots()
		if (mountRoots.contains(realWorld)) {
			throw PreflightFailedException(
				"World directory '$realWorld' is directly mounted as a VFS mountpoint (seen in /proc/self/mountinfo). " +
					"Linux rejects renameat2(RENAME_EXCHANGE) on mountpoints with EBUSY during restore. " +
					"Mount the parent directory instead and place '$levelName' inside it as an inline Btrfs subvolume.",
			)
		}

		// 6. snapshotDir must NOT be equal to or inside world/
		val realSnapAnchor = snapCheckAnchor.toRealPath()
		val resolvedLevelSnap = realSnapAnchor.resolve(snapCheckAnchor.relativize(levelSnapDir)).normalize()
		if (resolvedLevelSnap == realWorld || resolvedLevelSnap.startsWith(realWorld)) {
			throw PreflightFailedException(
				"Snapshot directory '$resolvedLevelSnap' must NOT be inside or equal to world directory '$realWorld'. " +
					"Configure `snapshotDir` outside the world subvolume.",
			)
		}

		// 7. Write permissions on <world_parent> (for .world.restore_staging + RENAME_EXCHANGE) and snapshotDir
		val worldParent = realWorld.parent
			?: throw PreflightFailedException("World directory '$realWorld' has no parent directory.")
		if (!Files.isWritable(worldParent) || !Files.isExecutable(worldParent)) {
			throw PreflightFailedException(
				"Parent directory '$worldParent' of world/ is not writable/accessible by the Minecraft server user " +
					"(required for atomic restore swaps).",
			)
		}
		try {
			Files.createDirectories(levelSnapDir)
		} catch (e: IOException) {
			throw PreflightFailedException("Cannot create snapshot directory '$levelSnapDir'. Check filesystem permissions.", e)
		}
		if (!Files.isWritable(levelSnapDir) || !Files.isExecutable(levelSnapDir)) {
			throw PreflightFailedException("Snapshot directory '$levelSnapDir' is not writable/accessible by the Minecraft server user.")
		}

		// 8. Zero nested subvolumes inside world/ (Btrfs snapshots silently leave nested subvolumes empty!)
		val nestedSubvolumes = findNestedSubvolumes(realWorld, ops)
		if (nestedSubvolumes.isNotEmpty()) {
			val preview = nestedSubvolumes.take(5).joinToString(", ")
			throw PreflightFailedException(
				"Detected ${nestedSubvolumes.size} nested Btrfs subvolume(s) inside '$realWorld': [$preview]. " +
					"Btrfs snapshots silently skip nested subvolumes (leaving empty directories on restore). " +
					"Flatten them into normal directories inside '$realWorld' before starting.",
			)
		}

		// 9. Non-blocking audit for FS_NOCOW_FL (chattr +C) on world/ and dimension region/ dirs
		val nocowDirs = auditNoCowDirectories(realWorld, ops)
		if (nocowDirs.isNotEmpty()) {
			LOGGER.warn(
				"Detected FS_NOCOW_FL (chattr +C) on {}. " +
					"Because Btrfs snapshots force CoW on shared extents anyway, +C disables data checksums and compression without avoiding CoW.",
				nocowDirs.joinToString(", "),
			)
		}

		return PreflightReport(
			worldDir = realWorld,
			levelSnapDir = levelSnapDir.toRealPath(),
			levelName = levelName,
			fsInfo = worldFsInfo,
			worldSubvolInfo = worldSubvolInfo,
			hasNoCowWarning = nocowDirs.isNotEmpty(),
		)
	}

	private fun auditNoCowDirectories(worldRoot: Path, ops: BtrfsOps): List<Path> {
		val candidates = LinkedHashSet<Path>()
		candidates.add(worldRoot)

		// Minecraft 26.1+ stores all vanilla & custom dimensions under world/dimensions/<namespace>/<dim>/region
		val dimensionsRoot = worldRoot.resolve("dimensions")
		if (Files.isDirectory(dimensionsRoot, LinkOption.NOFOLLOW_LINKS)) {
			try {
				Files.list(dimensionsRoot).use { namespaces ->
					for (nsDir in namespaces) {
						if (!Files.isDirectory(nsDir, LinkOption.NOFOLLOW_LINKS)) continue
						Files.list(nsDir).use { dims ->
							for (dimDir in dims) {
								if (!Files.isDirectory(dimDir, LinkOption.NOFOLLOW_LINKS)) continue
								candidates.add(dimDir.resolve("region"))
							}
						}
					}
				}
			} catch (e: Exception) {
				LOGGER.debug("Could not scan dimensions/ for FS_NOCOW_FL audit: {}", e.message)
			}
		}

		// Also audit legacy pre-26.1 region directories if present on upgraded worlds
		candidates.add(worldRoot.resolve("region"))
		candidates.add(worldRoot.resolve("DIM-1/region"))
		candidates.add(worldRoot.resolve("DIM1/region"))

		val flagged = ArrayList<Path>()
		for (dir in candidates) {
			if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue
			try {
				val flags = ops.getInodeFlags(dir)
				if ((flags and BtrfsLayouts.FS_NOCOW_FL) != 0) {
					flagged.add(dir)
				}
			} catch (e: Exception) {
				LOGGER.debug("Could not inspect FS_IOC_GETFLAGS on {}: {}", dir, e.message)
			}
		}
		return flagged
	}

	private fun findExistingAncestor(path: Path): Path? {
		var cursor: Path? = path
		while (cursor != null) {
			if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
				return cursor
			}
			cursor = cursor.parent
		}
		return null
	}

	private fun findNestedSubvolumes(worldRoot: Path, ops: BtrfsOps): List<Path> {
		val nested = ArrayList<Path>()
		Files.walkFileTree(
			worldRoot,
			EnumSet.noneOf(FileVisitOption::class.java),
			Int.MAX_VALUE,
			object : SimpleFileVisitor<Path>() {
				override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
					if (dir != worldRoot) {
						val ino = try {
							ops.getInodeNumber(dir)
						} catch (_: Exception) {
							-1L
						}
						if (ino == BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID) {
							nested.add(worldRoot.relativize(dir))
							return FileVisitResult.SKIP_SUBTREE
						}
					}
					return FileVisitResult.CONTINUE
				}

				override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
					throw PreflightFailedException("Failed to scan '$file' inside world directory during preflight.", exc)
				}
			},
		)
		return nested
	}
}
