package org.lolicode.mcbtrfs.nativefs

import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemoryLayout.PathElement
import java.lang.foreign.StructLayout
import java.lang.foreign.ValueLayout
import java.lang.invoke.VarHandle

/**
 * Portable 64-bit little-endian Linux UAPI layouts (`<linux/btrfs.h>`, `<linux/btrfs_tree.h>`,
 * `<linux/fs.h>`, `<asm-generic/ioctl.h>`).
 *
 * Identical on both `x86_64` and `aarch64` Linux:
 * - All Btrfs ioctl structs use fixed-width `__u8`/`__u16`/`__u32`/`__u64`/`__s64` types.
 * - `_IOC` bit shifts follow `<asm-generic/ioctl.h>` (`nr=8, type=8, size=14, dir=2`).
 * - We intentionally never bind `libc` `struct stat` or `<fcntl.h>` `O_DIRECTORY`/`O_NOFOLLOW`.
 */
object BtrfsLayouts {
	const val BTRFS_IOCTL_MAGIC: Int = 0x94
	const val BTRFS_FIRST_FREE_OBJECTID: Long = 256L
	const val BTRFS_SUBVOL_NAME_MAX: Int = 4039
	const val BTRFS_VOL_NAME_MAX: Int = 255
	const val BTRFS_FSID_SIZE: Int = 16
	const val BTRFS_UUID_SIZE: Int = 16

	/** Flag used in `BTRFS_IOC_SNAP_CREATE_V2`, `BTRFS_IOC_SUBVOL_GETFLAGS`, `BTRFS_IOC_SUBVOL_SETFLAGS`. */
	const val BTRFS_SUBVOL_RDONLY: Long = 1L shl 1

	/** Flag stored in `btrfs_ioctl_get_subvol_info_args.flags` (`btrfs_tree.h`). */
	const val BTRFS_ROOT_SUBVOL_RDONLY: Long = 1L shl 0

	/** Space group type & profile flags from `<linux/btrfs_tree.h>`. */
	const val BTRFS_BLOCK_GROUP_DATA: Long = 1L shl 0
	const val BTRFS_BLOCK_GROUP_SYSTEM: Long = 1L shl 1
	const val BTRFS_BLOCK_GROUP_METADATA: Long = 1L shl 2
	const val BTRFS_BLOCK_GROUP_RAID0: Long = 1L shl 3
	const val BTRFS_BLOCK_GROUP_RAID1: Long = 1L shl 4
	const val BTRFS_BLOCK_GROUP_DUP: Long = 1L shl 5
	const val BTRFS_BLOCK_GROUP_RAID10: Long = 1L shl 6
	const val BTRFS_BLOCK_GROUP_RAID5: Long = 1L shl 7
	const val BTRFS_BLOCK_GROUP_RAID6: Long = 1L shl 8
	const val BTRFS_BLOCK_GROUP_RAID1C3: Long = 1L shl 9
	const val BTRFS_BLOCK_GROUP_RAID1C4: Long = 1L shl 10
	const val BTRFS_SPACE_INFO_GLOBAL_RSV: Long = 1L shl 49

	/** `FS_NOCOW_FL` (`chattr +C`) from `<linux/fs.h>`. */
	const val FS_NOCOW_FL: Int = 0x00800000

	/** `renameat2(2)` constants from `<linux/fcntl.h>` & `<linux/fs.h>`. */
	const val AT_FDCWD: Int = -100
	const val RENAME_EXCHANGE: Int = 1 shl 1

	/** Standard Linux `errno` values (`asm-generic/errno-base.h` & `errno.h`, identical on x86_64 & aarch64). */
	const val EPERM: Int = 1
	const val ENOENT: Int = 2
	const val EIO: Int = 5
	const val EACCES: Int = 13
	const val EBUSY: Int = 16
	const val EEXIST: Int = 17
	const val EXDEV: Int = 18
	const val ENOTDIR: Int = 20
	const val EINVAL: Int = 22
	const val ENOTTY: Int = 25
	const val ENOSPC: Int = 28
	const val EROFS: Int = 30
	const val ENOTEMPTY: Int = 39
	const val EOPNOTSUPP: Int = 95

	// <asm-generic/ioctl.h> encoding (identical across x86_64 and aarch64 Linux)
	private const val IOC_NRSHIFT = 0
	private const val IOC_TYPESHIFT = 8
	private const val IOC_SIZESHIFT = 16
	private const val IOC_DIRSHIFT = 30
	private const val IOC_NONE = 0L
	private const val IOC_WRITE = 1L
	private const val IOC_READ = 2L

	fun ioc(dir: Long, type: Int, nr: Long, size: Long): Long =
		(dir shl IOC_DIRSHIFT) or
			((type.toLong() and 0xFFL) shl IOC_TYPESHIFT) or
			((nr and 0xFFL) shl IOC_NRSHIFT) or
			((size and 0x3FFFL) shl IOC_SIZESHIFT)

	fun io(type: Int, nr: Long): Long = ioc(IOC_NONE, type, nr, 0L)
	fun ior(type: Int, nr: Long, size: Long): Long = ioc(IOC_READ, type, nr, size)
	fun iow(type: Int, nr: Long, size: Long): Long = ioc(IOC_WRITE, type, nr, size)
	fun iowr(type: Int, nr: Long, size: Long): Long = ioc(IOC_READ or IOC_WRITE, type, nr, size)

	/**
	 * `struct btrfs_ioctl_vol_args_v2` (4096 bytes).
	 */
	val VOL_ARGS_V2: StructLayout = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("fd"),
		ValueLayout.JAVA_LONG.withName("transid"),
		ValueLayout.JAVA_LONG.withName("flags"),
		MemoryLayout.sequenceLayout(4, ValueLayout.JAVA_LONG).withName("unused"),
		MemoryLayout.sequenceLayout(BTRFS_SUBVOL_NAME_MAX + 1L, ValueLayout.JAVA_BYTE).withName("name"),
	)

	val VOL_ARGS_V2_FD: VarHandle = VOL_ARGS_V2.varHandle(PathElement.groupElement("fd"))
	val VOL_ARGS_V2_FLAGS: VarHandle = VOL_ARGS_V2.varHandle(PathElement.groupElement("flags"))
	val VOL_ARGS_V2_NAME_OFFSET: Long = VOL_ARGS_V2.byteOffset(PathElement.groupElement("name"))

	/**
	 * `struct btrfs_ioctl_fs_info_args` (1024 bytes).
	 */
	val FS_INFO_ARGS: StructLayout = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("max_id"),
		ValueLayout.JAVA_LONG.withName("num_devices"),
		MemoryLayout.sequenceLayout(BTRFS_FSID_SIZE.toLong(), ValueLayout.JAVA_BYTE).withName("fsid"),
		ValueLayout.JAVA_INT.withName("nodesize"),
		ValueLayout.JAVA_INT.withName("sectorsize"),
		ValueLayout.JAVA_INT.withName("clone_alignment"),
		ValueLayout.JAVA_SHORT.withName("csum_type"),
		ValueLayout.JAVA_SHORT.withName("csum_size"),
		ValueLayout.JAVA_LONG.withName("flags"),
		ValueLayout.JAVA_LONG.withName("generation"),
		MemoryLayout.sequenceLayout(BTRFS_FSID_SIZE.toLong(), ValueLayout.JAVA_BYTE).withName("metadata_uuid"),
		MemoryLayout.sequenceLayout(944, ValueLayout.JAVA_BYTE).withName("reserved"),
	)

	val FS_INFO_NUM_DEVICES: VarHandle = FS_INFO_ARGS.varHandle(PathElement.groupElement("num_devices"))
	val FS_INFO_FSID_OFFSET: Long = FS_INFO_ARGS.byteOffset(PathElement.groupElement("fsid"))
	val FS_INFO_NODESIZE: VarHandle = FS_INFO_ARGS.varHandle(PathElement.groupElement("nodesize"))
	val FS_INFO_SECTORSIZE: VarHandle = FS_INFO_ARGS.varHandle(PathElement.groupElement("sectorsize"))

	/**
	 * `struct btrfs_ioctl_space_info` (24 bytes) & header `struct btrfs_ioctl_space_args` (16 bytes).
	 */
	val SPACE_INFO: StructLayout = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("flags"),
		ValueLayout.JAVA_LONG.withName("total_bytes"),
		ValueLayout.JAVA_LONG.withName("used_bytes"),
	)

	val SPACE_INFO_FLAGS: VarHandle = SPACE_INFO.varHandle(PathElement.groupElement("flags"))
	val SPACE_INFO_TOTAL_BYTES: VarHandle = SPACE_INFO.varHandle(PathElement.groupElement("total_bytes"))
	val SPACE_INFO_USED_BYTES: VarHandle = SPACE_INFO.varHandle(PathElement.groupElement("used_bytes"))

	val SPACE_ARGS_HEADER: StructLayout = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("space_slots"),
		ValueLayout.JAVA_LONG.withName("total_spaces"),
	)

	val SPACE_ARGS_SLOTS: VarHandle = SPACE_ARGS_HEADER.varHandle(PathElement.groupElement("space_slots"))
	val SPACE_ARGS_TOTAL_SPACES: VarHandle = SPACE_ARGS_HEADER.varHandle(PathElement.groupElement("total_spaces"))

	/**
	 * `struct btrfs_ioctl_timespec` (16 bytes including 4-byte trailing C alignment padding).
	 */
	val TIMESPEC: StructLayout = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("sec"),
		ValueLayout.JAVA_INT.withName("nsec"),
		MemoryLayout.paddingLayout(4),
	)

	/**
	 * `struct btrfs_ioctl_get_subvol_info_args` (504 bytes).
	 */
	val GET_SUBVOL_INFO_ARGS: StructLayout = MemoryLayout.structLayout(
		ValueLayout.JAVA_LONG.withName("treeid"),
		MemoryLayout.sequenceLayout(BTRFS_VOL_NAME_MAX + 1L, ValueLayout.JAVA_BYTE).withName("name"),
		ValueLayout.JAVA_LONG.withName("parent_id"),
		ValueLayout.JAVA_LONG.withName("dirid"),
		ValueLayout.JAVA_LONG.withName("generation"),
		ValueLayout.JAVA_LONG.withName("flags"),
		MemoryLayout.sequenceLayout(BTRFS_UUID_SIZE.toLong(), ValueLayout.JAVA_BYTE).withName("uuid"),
		MemoryLayout.sequenceLayout(BTRFS_UUID_SIZE.toLong(), ValueLayout.JAVA_BYTE).withName("parent_uuid"),
		MemoryLayout.sequenceLayout(BTRFS_UUID_SIZE.toLong(), ValueLayout.JAVA_BYTE).withName("received_uuid"),
		ValueLayout.JAVA_LONG.withName("ctransid"),
		ValueLayout.JAVA_LONG.withName("otransid"),
		ValueLayout.JAVA_LONG.withName("stransid"),
		ValueLayout.JAVA_LONG.withName("rtransid"),
		TIMESPEC.withName("ctime"),
		TIMESPEC.withName("otime"),
		TIMESPEC.withName("stime"),
		TIMESPEC.withName("rtime"),
		MemoryLayout.sequenceLayout(8, ValueLayout.JAVA_LONG).withName("reserved"),
	)

	val SUBVOL_INFO_TREEID: VarHandle = GET_SUBVOL_INFO_ARGS.varHandle(PathElement.groupElement("treeid"))
	val SUBVOL_INFO_NAME_OFFSET: Long = GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("name"))
	val SUBVOL_INFO_PARENT_ID: VarHandle = GET_SUBVOL_INFO_ARGS.varHandle(PathElement.groupElement("parent_id"))
	val SUBVOL_INFO_DIRID: VarHandle = GET_SUBVOL_INFO_ARGS.varHandle(PathElement.groupElement("dirid"))
	val SUBVOL_INFO_GENERATION: VarHandle = GET_SUBVOL_INFO_ARGS.varHandle(PathElement.groupElement("generation"))
	val SUBVOL_INFO_FLAGS: VarHandle = GET_SUBVOL_INFO_ARGS.varHandle(PathElement.groupElement("flags"))
	val SUBVOL_INFO_UUID_OFFSET: Long = GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("uuid"))
	val SUBVOL_INFO_PARENT_UUID_OFFSET: Long = GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("parent_uuid"))
	val SUBVOL_INFO_RECEIVED_UUID_OFFSET: Long = GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("received_uuid"))

	// Computed Btrfs and VFS ioctl request codes
	val BTRFS_IOC_SPACE_INFO: Long = iowr(BTRFS_IOCTL_MAGIC, 20, SPACE_ARGS_HEADER.byteSize())
	val BTRFS_IOC_SNAP_CREATE_V2: Long = iow(BTRFS_IOCTL_MAGIC, 23, VOL_ARGS_V2.byteSize())
	val BTRFS_IOC_SUBVOL_CREATE_V2: Long = iow(BTRFS_IOCTL_MAGIC, 24, VOL_ARGS_V2.byteSize())
	val BTRFS_IOC_SUBVOL_GETFLAGS: Long = ior(BTRFS_IOCTL_MAGIC, 25, ValueLayout.JAVA_LONG.byteSize())
	val BTRFS_IOC_SUBVOL_SETFLAGS: Long = iow(BTRFS_IOCTL_MAGIC, 26, ValueLayout.JAVA_LONG.byteSize())
	val BTRFS_IOC_FS_INFO: Long = ior(BTRFS_IOCTL_MAGIC, 31, FS_INFO_ARGS.byteSize())
	val BTRFS_IOC_GET_SUBVOL_INFO: Long = ior(BTRFS_IOCTL_MAGIC, 60, GET_SUBVOL_INFO_ARGS.byteSize())
	val BTRFS_IOC_SNAP_DESTROY_V2: Long = iow(BTRFS_IOCTL_MAGIC, 63, VOL_ARGS_V2.byteSize())

	/**
	 * `FS_IOC_GETFLAGS = _IOR('f', 1, long)` — on 64-bit Linux LP64, `sizeof(long) == 8`,
	 * while the kernel reads/writes a 32-bit `int` at offset 0 of the provided buffer.
	 */
	val FS_IOC_GETFLAGS: Long = ior('f'.code, 1, ValueLayout.JAVA_LONG.byteSize())
}
