package org.lolicode.mcbtrfs.nativefs

import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.VarHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

/**
 * Production Java 25 Foreign Function & Memory (`java.lang.foreign`) implementation of [BtrfsOps].
 *
 * Portable across 64-bit little-endian Linux (`x86_64` and `aarch64`):
 * - Uses POSIX `opendir` + `dirfd` + `closedir` instead of arch-divergent `O_DIRECTORY` flags.
 * - Uses JDK `unix:ino` attributes instead of arch-divergent `libc` `struct stat`.
 * - Binds variadic `ioctl` with [Linker.Option.firstVariadicArg].
 */
object NativeBtrfsOps : BtrfsOps {
	private val linker: Linker = Linker.nativeLinker()
	private val lookup: SymbolLookup = linker.defaultLookup()

	private val captureErrno: Linker.Option = Linker.Option.captureCallState("errno")
	private val capturedStateLayout: MemoryLayout = Linker.Option.captureStateLayout()
	private val errnoHandle: VarHandle = capturedStateLayout.varHandle(MemoryLayout.PathElement.groupElement("errno"))

	private val opendirHandle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("opendir"),
		FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
		captureErrno,
	)

	private val dirfdHandle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("dirfd"),
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
		captureErrno,
	)

	private val closedirHandle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("closedir"),
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
	)

	private val ioctlPtrHandle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("ioctl"),
		FunctionDescriptor.of(
			ValueLayout.JAVA_INT,
			ValueLayout.JAVA_INT,
			ValueLayout.JAVA_LONG,
			ValueLayout.ADDRESS,
		),
		Linker.Option.firstVariadicArg(2),
		captureErrno,
	)

	private val fsyncHandle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("fsync"),
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
		captureErrno,
	)

	private val rmdirHandle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("rmdir"),
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
		captureErrno,
	)

	private val renameHandle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("rename"),
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
		captureErrno,
	)

	private val renameat2Handle: MethodHandle = linker.downcallHandle(
		lookup.findOrThrow("renameat2"),
		FunctionDescriptor.of(
			ValueLayout.JAVA_INT,
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
			ValueLayout.JAVA_INT,
			ValueLayout.ADDRESS,
			ValueLayout.JAVA_INT,
		),
		captureErrno,
	)

	override fun isBtrfs(path: Path): Boolean {
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false
		val targetDir = if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) path else path.parent ?: return false
		return try {
			val storeType = Files.getFileStore(targetDir).type()
			if (!storeType.equals("btrfs", ignoreCase = true)) {
				return false
			}
			getFsInfo(targetDir)
			true
		} catch (_: Exception) {
			false
		}
	}

	override fun getFsInfo(dir: Path): FsInfo = withDirectoryFd(dir, "BTRFS_IOC_FS_INFO") { arena, fd, errState ->
		val args = arena.allocate(BtrfsLayouts.FS_INFO_ARGS)
		val rc = ioctlPtrHandle.invokeExact(errState, fd, BtrfsLayouts.BTRFS_IOC_FS_INFO, args) as Int
		if (rc < 0) throwErrno("BTRFS_IOC_FS_INFO($dir)", errState)

		val fsid = readUuid(args, BtrfsLayouts.FS_INFO_FSID_OFFSET)
			?: throw IOException("BTRFS_IOC_FS_INFO returned empty fsid for $dir")
		FsInfo(
			fsid = fsid,
			numDevices = BtrfsLayouts.FS_INFO_NUM_DEVICES.get(args, 0L) as Long,
			nodeSize = BtrfsLayouts.FS_INFO_NODESIZE.get(args, 0L) as Int,
			sectorSize = BtrfsLayouts.FS_INFO_SECTORSIZE.get(args, 0L) as Int,
		)
	}

	override fun getSubvolInfo(subvolDir: Path): SubvolInfo =
		withDirectoryFd(subvolDir, "BTRFS_IOC_GET_SUBVOL_INFO") { arena, fd, errState ->
			val args = arena.allocate(BtrfsLayouts.GET_SUBVOL_INFO_ARGS)
			val rc = ioctlPtrHandle.invokeExact(errState, fd, BtrfsLayouts.BTRFS_IOC_GET_SUBVOL_INFO, args) as Int
			if (rc < 0) throwErrno("BTRFS_IOC_GET_SUBVOL_INFO($subvolDir)", errState)

			val uuid = readUuid(args, BtrfsLayouts.SUBVOL_INFO_UUID_OFFSET)
				?: throw IOException("BTRFS_IOC_GET_SUBVOL_INFO returned empty uuid for $subvolDir")
			SubvolInfo(
				treeId = BtrfsLayouts.SUBVOL_INFO_TREEID.get(args, 0L) as Long,
				name = readCString(args, BtrfsLayouts.SUBVOL_INFO_NAME_OFFSET, BtrfsLayouts.BTRFS_VOL_NAME_MAX + 1),
				parentId = BtrfsLayouts.SUBVOL_INFO_PARENT_ID.get(args, 0L) as Long,
				dirId = BtrfsLayouts.SUBVOL_INFO_DIRID.get(args, 0L) as Long,
				generation = BtrfsLayouts.SUBVOL_INFO_GENERATION.get(args, 0L) as Long,
				rootFlags = BtrfsLayouts.SUBVOL_INFO_FLAGS.get(args, 0L) as Long,
				uuid = uuid,
				parentUuid = readUuid(args, BtrfsLayouts.SUBVOL_INFO_PARENT_UUID_OFFSET),
				receivedUuid = readUuid(args, BtrfsLayouts.SUBVOL_INFO_RECEIVED_UUID_OFFSET),
			)
		}

	override fun getInodeNumber(path: Path): Long {
		val value = Files.getAttribute(path, "unix:ino", LinkOption.NOFOLLOW_LINKS)
		return (value as Number).toLong()
	}

	override fun getInodeFlags(path: Path): Int =
		withDirectoryFd(path, "FS_IOC_GETFLAGS") { arena, fd, errState ->
			// Allocate 8 zeroed bytes (LP64 long); kernel writes 32-bit int flags at offset 0.
			val flagsSeg = arena.allocate(ValueLayout.JAVA_LONG)
			val rc = ioctlPtrHandle.invokeExact(errState, fd, BtrfsLayouts.FS_IOC_GETFLAGS, flagsSeg) as Int
			if (rc < 0) throwErrno("FS_IOC_GETFLAGS($path)", errState)
			flagsSeg.get(ValueLayout.JAVA_INT, 0L)
		}

	override fun isReadOnlySubvol(subvolDir: Path): Boolean =
		withDirectoryFd(subvolDir, "BTRFS_IOC_SUBVOL_GETFLAGS") { arena, fd, errState ->
			val flagsSeg = arena.allocate(ValueLayout.JAVA_LONG)
			val rc = ioctlPtrHandle.invokeExact(errState, fd, BtrfsLayouts.BTRFS_IOC_SUBVOL_GETFLAGS, flagsSeg) as Int
			if (rc < 0) throwErrno("BTRFS_IOC_SUBVOL_GETFLAGS($subvolDir)", errState)
			(flagsSeg.get(ValueLayout.JAVA_LONG, 0L) and BtrfsLayouts.BTRFS_SUBVOL_RDONLY) != 0L
		}

	override fun setReadOnlySubvol(subvolDir: Path, readOnly: Boolean) {
		withDirectoryFd(subvolDir, "BTRFS_IOC_SUBVOL_SETFLAGS") { arena, fd, errState ->
			val flagsSeg = arena.allocate(ValueLayout.JAVA_LONG)
			flagsSeg.set(ValueLayout.JAVA_LONG, 0L, if (readOnly) BtrfsLayouts.BTRFS_SUBVOL_RDONLY else 0L)
			val rc = ioctlPtrHandle.invokeExact(errState, fd, BtrfsLayouts.BTRFS_IOC_SUBVOL_SETFLAGS, flagsSeg) as Int
			if (rc < 0) throwErrno("BTRFS_IOC_SUBVOL_SETFLAGS($subvolDir, ro=$readOnly)", errState)
		}
	}

	override fun createSubvolume(parentDir: Path, name: String) {
		validateSubvolEntryName(name)
		withDirectoryFd(parentDir, "BTRFS_IOC_SUBVOL_CREATE_V2") { arena, parentFd, errState ->
			val args = arena.allocate(BtrfsLayouts.VOL_ARGS_V2)
			writeSubvolName(args, name)
			val rc = ioctlPtrHandle.invokeExact(errState, parentFd, BtrfsLayouts.BTRFS_IOC_SUBVOL_CREATE_V2, args) as Int
			if (rc < 0) throwErrno("BTRFS_IOC_SUBVOL_CREATE_V2($parentDir/$name)", errState)
		}
	}

	override fun createSnapshot(sourceSubvol: Path, destParentDir: Path, destName: String, readOnly: Boolean) {
		validateSubvolEntryName(destName)
		withDirectoryFd(sourceSubvol, "open sourceSubvol") { _, srcFd, _ ->
			withDirectoryFd(destParentDir, "BTRFS_IOC_SNAP_CREATE_V2") { arena, dstParentFd, errState ->
				val args = arena.allocate(BtrfsLayouts.VOL_ARGS_V2)
				BtrfsLayouts.VOL_ARGS_V2_FD.set(args, 0L, srcFd.toLong())
				BtrfsLayouts.VOL_ARGS_V2_FLAGS.set(args, 0L, if (readOnly) BtrfsLayouts.BTRFS_SUBVOL_RDONLY else 0L)
				writeSubvolName(args, destName)
				val rc = ioctlPtrHandle.invokeExact(errState, dstParentFd, BtrfsLayouts.BTRFS_IOC_SNAP_CREATE_V2, args) as Int
				if (rc < 0) throwErrno("BTRFS_IOC_SNAP_CREATE_V2($sourceSubvol -> $destParentDir/$destName)", errState)
			}
		}
	}

	override fun destroySubvolume(parentDir: Path, subvolName: String) {
		validateSubvolEntryName(subvolName)
		withDirectoryFd(parentDir, "BTRFS_IOC_SNAP_DESTROY_V2") { arena, parentFd, errState ->
			val args = arena.allocate(BtrfsLayouts.VOL_ARGS_V2)
			writeSubvolName(args, subvolName)
			val rc = ioctlPtrHandle.invokeExact(errState, parentFd, BtrfsLayouts.BTRFS_IOC_SNAP_DESTROY_V2, args) as Int
			if (rc < 0) throwErrno("BTRFS_IOC_SNAP_DESTROY_V2($parentDir/$subvolName)", errState)
		}
	}

	override fun querySpaceReport(path: Path): SpaceReport {
		val store = Files.getFileStore(path)
		val usableBytes = store.usableSpace
		val totalBytes = store.totalSpace

		val targetDir = if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) path else path.parent
			?: throw IOException("Cannot resolve directory for space query: $path")

		val groups = withDirectoryFd(targetDir, "BTRFS_IOC_SPACE_INFO") { arena, fd, errState ->
			// Pass 1: query total number of space info entries
			val countHeader = arena.allocate(BtrfsLayouts.SPACE_ARGS_HEADER)
			BtrfsLayouts.SPACE_ARGS_SLOTS.set(countHeader, 0L, 0L)
			BtrfsLayouts.SPACE_ARGS_TOTAL_SPACES.set(countHeader, 0L, 0L)
			val rc1 = ioctlPtrHandle.invokeExact(errState, fd, BtrfsLayouts.BTRFS_IOC_SPACE_INFO, countHeader) as Int
			if (rc1 < 0) throwErrno("BTRFS_IOC_SPACE_INFO[count]($targetDir)", errState)

			val totalSpaces = (BtrfsLayouts.SPACE_ARGS_TOTAL_SPACES.get(countHeader, 0L) as Long).coerceIn(0L, 1024L)
			if (totalSpaces == 0L) return@withDirectoryFd emptyList()

			// Pass 2: fetch all entries
			val headerSize = BtrfsLayouts.SPACE_ARGS_HEADER.byteSize()
			val elemSize = BtrfsLayouts.SPACE_INFO.byteSize()
			val buf = arena.allocate(headerSize + totalSpaces * elemSize, 8L)
			BtrfsLayouts.SPACE_ARGS_SLOTS.set(buf, 0L, totalSpaces)
			BtrfsLayouts.SPACE_ARGS_TOTAL_SPACES.set(buf, 0L, 0L)
			val rc2 = ioctlPtrHandle.invokeExact(errState, fd, BtrfsLayouts.BTRFS_IOC_SPACE_INFO, buf) as Int
			if (rc2 < 0) throwErrno("BTRFS_IOC_SPACE_INFO[fetch]($targetDir)", errState)

			val returned = (BtrfsLayouts.SPACE_ARGS_TOTAL_SPACES.get(buf, 0L) as Long).coerceAtMost(totalSpaces)
			val list = ArrayList<SpaceGroupInfo>(returned.toInt())
			for (i in 0 until returned.toInt()) {
				val slice = buf.asSlice(headerSize + i * elemSize, elemSize)
				list.add(
					SpaceGroupInfo(
						flags = BtrfsLayouts.SPACE_INFO_FLAGS.get(slice, 0L) as Long,
						totalBytes = BtrfsLayouts.SPACE_INFO_TOTAL_BYTES.get(slice, 0L) as Long,
						usedBytes = BtrfsLayouts.SPACE_INFO_USED_BYTES.get(slice, 0L) as Long,
					)
				)
			}
			list
		}

		return SpaceReport(usableBytes = usableBytes, totalBytes = totalBytes, groups = groups)
	}

	override fun fsyncDirectory(dir: Path) {
		withDirectoryFd(dir, "fsync") { _, fd, errState ->
			val rc = fsyncHandle.invokeExact(errState, fd) as Int
			if (rc < 0) throwErrno("fsync($dir)", errState)
		}
	}

	override fun renameReplace(oldPath: Path, newPath: Path) {
		Arena.ofConfined().use { arena ->
			val errState = arena.allocate(capturedStateLayout)
			val oldSeg = arena.allocateFrom(oldPath.toAbsolutePath().toString())
			val newSeg = arena.allocateFrom(newPath.toAbsolutePath().toString())
			val rc = renameHandle.invokeExact(errState, oldSeg, newSeg) as Int
			if (rc < 0) throwErrno("rename($oldPath -> $newPath)", errState)
		}
	}

	override fun renameExchange(pathA: Path, pathB: Path) {
		Arena.ofConfined().use { arena ->
			val errState = arena.allocate(capturedStateLayout)
			val segA = arena.allocateFrom(pathA.toAbsolutePath().toString())
			val segB = arena.allocateFrom(pathB.toAbsolutePath().toString())
			val rc = renameat2Handle.invokeExact(
				errState,
				BtrfsLayouts.AT_FDCWD,
				segA,
				BtrfsLayouts.AT_FDCWD,
				segB,
				BtrfsLayouts.RENAME_EXCHANGE,
			) as Int
			if (rc < 0) throwErrno("renameat2(RENAME_EXCHANGE, $pathA <-> $pathB)", errState)
		}
	}

	override fun rmdir(dir: Path) {
		Arena.ofConfined().use { arena ->
			val errState = arena.allocate(capturedStateLayout)
			val pathSeg = arena.allocateFrom(dir.toAbsolutePath().toString())
			val rc = rmdirHandle.invokeExact(errState, pathSeg) as Int
			if (rc < 0) throwErrno("rmdir($dir)", errState)
		}
	}

	override fun listMountRoots(): Set<Path> {
		val mountInfoPath = Path.of("/proc/self/mountinfo")
		if (!Files.isReadable(mountInfoPath)) return emptySet()
		val mounts = LinkedHashSet<Path>()
		for (line in Files.readAllLines(mountInfoPath, StandardCharsets.UTF_8)) {
			val parts = line.split(' ')
			if (parts.size > 4) {
				val unescaped = unescapeMountInfoPath(parts[4])
				mounts.add(Path.of(unescaped).normalize())
			}
		}
		return mounts
	}

	override fun deleteDirectoryContentsSafely(
		rootDir: Path,
		batchSize: Int,
		shouldYield: () -> Boolean,
		onYield: () -> Unit,
	) {
		UnlinkHelper.deleteDirectoryContentsSafely(rootDir, batchSize, shouldYield, onYield)
	}

	private inline fun <T> withDirectoryFd(
		dir: Path,
		opName: String,
		block: (arena: Arena, fd: Int, errState: MemorySegment) -> T,
	): T {
		if (Files.isSymbolicLink(dir)) {
			throw IOException("Refusing to open symbolic link as directory for $opName: $dir")
		}
		return Arena.ofConfined().use { arena ->
			val errState = arena.allocate(capturedStateLayout)
			val pathSeg = arena.allocateFrom(dir.toAbsolutePath().toString())
			val dirPtr = opendirHandle.invokeExact(errState, pathSeg) as MemorySegment
			if (dirPtr == MemorySegment.NULL) {
				throwErrno("opendir($dir) for $opName", errState)
			}
			try {
				val fd = dirfdHandle.invokeExact(errState, dirPtr) as Int
				if (fd < 0) {
					throwErrno("dirfd($dir) for $opName", errState)
				}
				block(arena, fd, errState)
			} finally {
				closedirHandle.invokeExact(dirPtr) as Int
			}
		}
	}

	private fun validateSubvolEntryName(name: String) {
		require(name.isNotEmpty() && name != "." && name != ".." && !name.contains('/') && !name.contains('\u0000')) {
			"Invalid subvolume name: '$name'"
		}
		val byteLen = name.toByteArray(StandardCharsets.UTF_8).size
		require(byteLen <= BtrfsLayouts.BTRFS_SUBVOL_NAME_MAX) {
			"Subvolume name exceeds BTRFS_SUBVOL_NAME_MAX ($byteLen > ${BtrfsLayouts.BTRFS_SUBVOL_NAME_MAX})"
		}
	}

	private fun writeSubvolName(args: MemorySegment, name: String) {
		val bytes = name.toByteArray(StandardCharsets.UTF_8)
		MemorySegment.copy(bytes, 0, args, ValueLayout.JAVA_BYTE, BtrfsLayouts.VOL_ARGS_V2_NAME_OFFSET, bytes.size)
		args.set(ValueLayout.JAVA_BYTE, BtrfsLayouts.VOL_ARGS_V2_NAME_OFFSET + bytes.size, 0.toByte())
	}

	private fun readUuid(seg: MemorySegment, offset: Long): UUID? {
		val bytes = ByteArray(16)
		MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, bytes, 0, 16)
		if (bytes.all { it == 0.toByte() }) return null
		val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
		return UUID(bb.long, bb.long)
	}

	private fun readCString(seg: MemorySegment, offset: Long, maxLen: Int): String {
		val bytes = ByteArray(maxLen)
		MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, bytes, 0, maxLen)
		val nul = bytes.indexOf(0.toByte()).let { if (it < 0) maxLen else it }
		return String(bytes, 0, nul, StandardCharsets.UTF_8)
	}

	private fun throwErrno(operation: String, errState: MemorySegment): Nothing {
		val errno = errnoHandle.get(errState, 0L) as Int
		throw ErrnoException(operation, errno, errnoDescription(errno))
	}

	/**
	 * Thread-safe, libc-independent (glibc & musl) Linux errno description table.
	 */
	internal fun errnoDescription(errno: Int): String = when (errno) {
		BtrfsLayouts.EPERM -> "EPERM (Operation not permitted)"
		BtrfsLayouts.ENOENT -> "ENOENT (No such file or directory)"
		BtrfsLayouts.EIO -> "EIO (Input/output error)"
		BtrfsLayouts.EACCES -> "EACCES (Permission denied)"
		BtrfsLayouts.EBUSY -> "EBUSY (Device or resource busy)"
		BtrfsLayouts.EEXIST -> "EEXIST (File exists)"
		BtrfsLayouts.EXDEV -> "EXDEV (Invalid cross-device link)"
		BtrfsLayouts.ENOTDIR -> "ENOTDIR (Not a directory)"
		BtrfsLayouts.EINVAL -> "EINVAL (Invalid argument)"
		BtrfsLayouts.ENOTTY -> "ENOTTY (Inappropriate ioctl for device)"
		BtrfsLayouts.ENOSPC -> "ENOSPC (No space left on device)"
		BtrfsLayouts.EROFS -> "EROFS (Read-only file system)"
		BtrfsLayouts.ENOTEMPTY -> "ENOTEMPTY (Directory not empty)"
		BtrfsLayouts.EOPNOTSUPP -> "EOPNOTSUPP (Operation not supported)"
		else -> "errno $errno"
	}

	internal fun unescapeMountInfoPath(raw: String): String {
		if (!raw.contains('\\')) return raw
		val out = StringBuilder(raw.length)
		var i = 0
		while (i < raw.length) {
			if (raw[i] == '\\' && i + 3 < raw.length &&
				raw[i + 1] in '0'..'7' && raw[i + 2] in '0'..'7' && raw[i + 3] in '0'..'7'
			) {
				val code = ((raw[i + 1] - '0') shl 6) or ((raw[i + 2] - '0') shl 3) or (raw[i + 3] - '0')
				out.append(code.toChar())
				i += 4
			} else {
				out.append(raw[i])
				i++
			}
		}
		return out.toString()
	}
}
