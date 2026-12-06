package org.lolicode.mcbtrfs.nativefs

import java.io.IOException
import java.nio.file.Path
import java.util.UUID

class ErrnoException(
	val operation: String,
	val errno: Int,
	detail: String,
) : IOException("$operation failed with errno=$errno ($detail)") {
	val isPermissionDenied: Boolean
		get() = errno == BtrfsLayouts.EPERM || errno == BtrfsLayouts.EACCES

	val isNoSpace: Boolean
		get() = errno == BtrfsLayouts.ENOSPC

	val isReadOnlyFs: Boolean
		get() = errno == BtrfsLayouts.EROFS

	val isBusy: Boolean
		get() = errno == BtrfsLayouts.EBUSY

	val isCrossDevice: Boolean
		get() = errno == BtrfsLayouts.EXDEV

	val isNotSupported: Boolean
		get() = errno == BtrfsLayouts.EOPNOTSUPP || errno == BtrfsLayouts.ENOTTY || errno == BtrfsLayouts.EINVAL

	val isNotFound: Boolean
		get() = errno == BtrfsLayouts.ENOENT
}

data class FsInfo(
	val fsid: UUID,
	val numDevices: Long,
	val nodeSize: Int,
	val sectorSize: Int,
)

data class SubvolInfo(
	val treeId: Long,
	val name: String,
	val parentId: Long,
	val dirId: Long,
	val generation: Long,
	val rootFlags: Long,
	val uuid: UUID,
	val parentUuid: UUID?,
	val receivedUuid: UUID?,
) {
	val isReadOnly: Boolean
		get() = (rootFlags and BtrfsLayouts.BTRFS_ROOT_SUBVOL_RDONLY) != 0L
}

data class SpaceGroupInfo(
	val flags: Long,
	val totalBytes: Long,
	val usedBytes: Long,
) {
	val freeBytes: Long
		get() = (totalBytes - usedBytes).coerceAtLeast(0L)

	val isData: Boolean
		get() = (flags and BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA) != 0L

	val isMetadata: Boolean
		get() = (flags and BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA) != 0L

	val isSystem: Boolean
		get() = (flags and BtrfsLayouts.BTRFS_BLOCK_GROUP_SYSTEM) != 0L

	val isGlobalReserve: Boolean
		get() = (flags and BtrfsLayouts.BTRFS_SPACE_INFO_GLOBAL_RSV) != 0L
}

data class SpaceReport(
	val usableBytes: Long,
	val totalBytes: Long,
	val groups: List<SpaceGroupInfo>,
) {
	val dataFreeBytes: Long
		get() = groups.filter { it.isData }.sumOf { it.freeBytes }

	val metadataFreeBytes: Long
		get() = groups.filter { it.isMetadata }.sumOf { it.freeBytes }

	val metadataTotalBytes: Long
		get() = groups.filter { it.isMetadata }.sumOf { it.totalBytes }

	/** True on tiny Btrfs filesystems created with `-M` (`--mixed`), where data and metadata share block groups. */
	val hasMixedDataMetadataOnly: Boolean
		get() = groups.any { it.isMetadata } && groups.filter { it.isMetadata }.all { it.isData }

	val globalReserveTotalBytes: Long
		get() = groups.filter { it.isGlobalReserve }.sumOf { it.totalBytes }

	val globalReserveUsedBytes: Long
		get() = groups.filter { it.isGlobalReserve }.sumOf { it.usedBytes }

	val globalReserveFreeBytes: Long
		get() = groups.filter { it.isGlobalReserve }.sumOf { it.freeBytes }
}

/**
 * Abstraction over Linux Btrfs ioctls and atomic VFS primitives.
 * Implemented by [NativeBtrfsOps] (Java 25 FFM) in production and mockable in non-Btrfs unit tests.
 */
interface BtrfsOps {
	fun isBtrfs(path: Path): Boolean
	fun getFsInfo(dir: Path): FsInfo
	fun getSubvolInfo(subvolDir: Path): SubvolInfo
	fun getInodeNumber(path: Path): Long
	fun getInodeFlags(path: Path): Int
	fun isReadOnlySubvol(subvolDir: Path): Boolean
	fun setReadOnlySubvol(subvolDir: Path, readOnly: Boolean)
	fun createSubvolume(parentDir: Path, name: String)
	fun createSnapshot(sourceSubvol: Path, destParentDir: Path, destName: String, readOnly: Boolean)
	fun destroySubvolume(parentDir: Path, subvolName: String)
	fun querySpaceReport(path: Path): SpaceReport
	fun fsyncDirectory(dir: Path)
	fun renameReplace(oldPath: Path, newPath: Path)
	fun renameExchange(pathA: Path, pathB: Path)
	fun rmdir(dir: Path)
	fun listMountRoots(): Set<Path>
	fun deleteDirectoryContentsSafely(
		rootDir: Path,
		batchSize: Int,
		shouldYield: () -> Boolean,
		onYield: () -> Unit,
	)
}
