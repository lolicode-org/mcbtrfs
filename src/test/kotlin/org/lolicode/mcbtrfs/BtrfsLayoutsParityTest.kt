package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.lang.foreign.MemoryLayout.PathElement
import java.nio.file.Files
import java.nio.file.Path

/**
 * Cross-checks every Java 25 FFM [BtrfsLayouts] struct size, field offset, `_IOC` request number,
 * flag bitmask, and Linux `errno` value directly against the host's C `<linux/btrfs.h>` headers using `gcc`.
 * Runs on any Linux machine with `gcc` and kernel headers (no Btrfs mount required).
 */
class BtrfsLayoutsParityTest {
	@Test
	fun `FFM layouts and ioctl numbers match host Linux UAPI headers byte-for-byte`() {
		assumeTrue(
			System.getProperty("os.name").lowercase().contains("linux"),
			"Skipping C UAPI parity check on non-Linux OS",
		)
		assumeTrue(
			Files.exists(Path.of("/usr/include/linux/btrfs.h")) && Files.exists(Path.of("/usr/bin/gcc")),
			"Skipping C UAPI parity check: gcc or /usr/include/linux/btrfs.h not installed",
		)

		val tmpDir = Files.createTempDirectory("btrfs-layout-parity")
		try {
			val cFile = tmpDir.resolve("probe.c")
			val binFile = tmpDir.resolve("probe")
			Files.writeString(
				cFile,
				"""
				#include <stdio.h>
				#include <stddef.h>
				#include <errno.h>
				#include <fcntl.h>
				#include <linux/fs.h>
				#include <linux/btrfs.h>
				#include <linux/btrfs_tree.h>

				int main(void) {
					printf("sizeof.vol_args_v2=%zu\n", sizeof(struct btrfs_ioctl_vol_args_v2));
					printf("off.vol_args_v2.fd=%zu\n", offsetof(struct btrfs_ioctl_vol_args_v2, fd));
					printf("off.vol_args_v2.flags=%zu\n", offsetof(struct btrfs_ioctl_vol_args_v2, flags));
					printf("off.vol_args_v2.name=%zu\n", offsetof(struct btrfs_ioctl_vol_args_v2, name));

					printf("sizeof.fs_info_args=%zu\n", sizeof(struct btrfs_ioctl_fs_info_args));
					printf("off.fs_info_args.num_devices=%zu\n", offsetof(struct btrfs_ioctl_fs_info_args, num_devices));
					printf("off.fs_info_args.fsid=%zu\n", offsetof(struct btrfs_ioctl_fs_info_args, fsid));
					printf("off.fs_info_args.nodesize=%zu\n", offsetof(struct btrfs_ioctl_fs_info_args, nodesize));
					printf("off.fs_info_args.sectorsize=%zu\n", offsetof(struct btrfs_ioctl_fs_info_args, sectorsize));
					printf("off.fs_info_args.generation=%zu\n", offsetof(struct btrfs_ioctl_fs_info_args, generation));

					printf("sizeof.space_args=%zu\n", sizeof(struct btrfs_ioctl_space_args));
					printf("sizeof.space_info=%zu\n", sizeof(struct btrfs_ioctl_space_info));
					printf("off.space_info.used_bytes=%zu\n", offsetof(struct btrfs_ioctl_space_info, used_bytes));

					printf("sizeof.timespec=%zu\n", sizeof(struct btrfs_ioctl_timespec));
					printf("sizeof.get_subvol_info=%zu\n", sizeof(struct btrfs_ioctl_get_subvol_info_args));
					printf("off.subvol_info.treeid=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, treeid));
					printf("off.subvol_info.name=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, name));
					printf("off.subvol_info.parent_id=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, parent_id));
					printf("off.subvol_info.flags=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, flags));
					printf("off.subvol_info.uuid=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, uuid));
					printf("off.subvol_info.parent_uuid=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, parent_uuid));
					printf("off.subvol_info.received_uuid=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, received_uuid));
					printf("off.subvol_info.ctime=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, ctime));
					printf("off.subvol_info.reserved=%zu\n", offsetof(struct btrfs_ioctl_get_subvol_info_args, reserved));

					printf("ioc.SPACE_INFO=%lu\n", (unsigned long)BTRFS_IOC_SPACE_INFO);
					printf("ioc.SNAP_CREATE_V2=%lu\n", (unsigned long)BTRFS_IOC_SNAP_CREATE_V2);
					printf("ioc.SUBVOL_CREATE_V2=%lu\n", (unsigned long)BTRFS_IOC_SUBVOL_CREATE_V2);
					printf("ioc.SUBVOL_GETFLAGS=%lu\n", (unsigned long)BTRFS_IOC_SUBVOL_GETFLAGS);
					printf("ioc.SUBVOL_SETFLAGS=%lu\n", (unsigned long)BTRFS_IOC_SUBVOL_SETFLAGS);
					printf("ioc.FS_INFO=%lu\n", (unsigned long)BTRFS_IOC_FS_INFO);
					printf("ioc.GET_SUBVOL_INFO=%lu\n", (unsigned long)BTRFS_IOC_GET_SUBVOL_INFO);
					printf("ioc.SNAP_DESTROY_V2=%lu\n", (unsigned long)BTRFS_IOC_SNAP_DESTROY_V2);
					printf("ioc.FS_IOC_GETFLAGS=%lu\n", (unsigned long)FS_IOC_GETFLAGS);

					printf("const.BTRFS_SUBVOL_RDONLY=%llu\n", (unsigned long long)BTRFS_SUBVOL_RDONLY);
					printf("const.BTRFS_ROOT_SUBVOL_RDONLY=%llu\n", (unsigned long long)BTRFS_ROOT_SUBVOL_RDONLY);
					printf("const.BTRFS_FIRST_FREE_OBJECTID=%llu\n", (unsigned long long)BTRFS_FIRST_FREE_OBJECTID);
					printf("const.FS_NOCOW_FL=%u\n", (unsigned int)FS_NOCOW_FL);
					printf("const.AT_FDCWD=%d\n", AT_FDCWD);
					printf("const.RENAME_EXCHANGE=%u\n", (unsigned int)RENAME_EXCHANGE);
					printf("const.EPERM=%d\n", EPERM);
					printf("const.ENOENT=%d\n", ENOENT);
					printf("const.EBUSY=%d\n", EBUSY);
					printf("const.EXDEV=%d\n", EXDEV);
					printf("const.ENOSPC=%d\n", ENOSPC);
					printf("const.EROFS=%d\n", EROFS);
					printf("const.EOPNOTSUPP=%d\n", EOPNOTSUPP);
					return 0;
				}
				""".trimIndent(),
			)

			val compile = ProcessBuilder("gcc", "-O2", "-o", binFile.toString(), cFile.toString())
				.redirectErrorStream(true)
				.start()
			val compileOut = compile.inputStream.bufferedReader().readText()
			assertEquals(0, compile.waitFor(), "gcc failed: $compileOut")

			val run = ProcessBuilder(binFile.toString()).redirectErrorStream(true).start()
			val runOut = run.inputStream.bufferedReader().readText()
			assertEquals(0, run.waitFor(), "probe failed: $runOut")

			val values = runOut.lines()
				.filter { it.contains('=') }
				.associate { it.substringBefore('=') to it.substringAfter('=').toLong() }

			assertEquals(values["sizeof.vol_args_v2"], BtrfsLayouts.VOL_ARGS_V2.byteSize())
			assertEquals(values["off.vol_args_v2.fd"], BtrfsLayouts.VOL_ARGS_V2.byteOffset(PathElement.groupElement("fd")))
			assertEquals(values["off.vol_args_v2.flags"], BtrfsLayouts.VOL_ARGS_V2.byteOffset(PathElement.groupElement("flags")))
			assertEquals(values["off.vol_args_v2.name"], BtrfsLayouts.VOL_ARGS_V2_NAME_OFFSET)

			assertEquals(values["sizeof.fs_info_args"], BtrfsLayouts.FS_INFO_ARGS.byteSize())
			assertEquals(values["off.fs_info_args.num_devices"], BtrfsLayouts.FS_INFO_ARGS.byteOffset(PathElement.groupElement("num_devices")))
			assertEquals(values["off.fs_info_args.fsid"], BtrfsLayouts.FS_INFO_FSID_OFFSET)
			assertEquals(values["off.fs_info_args.nodesize"], BtrfsLayouts.FS_INFO_ARGS.byteOffset(PathElement.groupElement("nodesize")))
			assertEquals(values["off.fs_info_args.sectorsize"], BtrfsLayouts.FS_INFO_ARGS.byteOffset(PathElement.groupElement("sectorsize")))
			assertEquals(values["off.fs_info_args.generation"], BtrfsLayouts.FS_INFO_ARGS.byteOffset(PathElement.groupElement("generation")))

			assertEquals(values["sizeof.space_args"], BtrfsLayouts.SPACE_ARGS_HEADER.byteSize())
			assertEquals(values["sizeof.space_info"], BtrfsLayouts.SPACE_INFO.byteSize())
			assertEquals(values["off.space_info.used_bytes"], BtrfsLayouts.SPACE_INFO.byteOffset(PathElement.groupElement("used_bytes")))

			assertEquals(values["sizeof.timespec"], BtrfsLayouts.TIMESPEC.byteSize())
			assertEquals(values["sizeof.get_subvol_info"], BtrfsLayouts.GET_SUBVOL_INFO_ARGS.byteSize())
			assertEquals(values["off.subvol_info.treeid"], BtrfsLayouts.GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("treeid")))
			assertEquals(values["off.subvol_info.name"], BtrfsLayouts.SUBVOL_INFO_NAME_OFFSET)
			assertEquals(values["off.subvol_info.parent_id"], BtrfsLayouts.GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("parent_id")))
			assertEquals(values["off.subvol_info.flags"], BtrfsLayouts.GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("flags")))
			assertEquals(values["off.subvol_info.uuid"], BtrfsLayouts.SUBVOL_INFO_UUID_OFFSET)
			assertEquals(values["off.subvol_info.parent_uuid"], BtrfsLayouts.SUBVOL_INFO_PARENT_UUID_OFFSET)
			assertEquals(values["off.subvol_info.received_uuid"], BtrfsLayouts.SUBVOL_INFO_RECEIVED_UUID_OFFSET)
			assertEquals(values["off.subvol_info.ctime"], BtrfsLayouts.GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("ctime")))
			assertEquals(values["off.subvol_info.reserved"], BtrfsLayouts.GET_SUBVOL_INFO_ARGS.byteOffset(PathElement.groupElement("reserved")))

			assertEquals(values["ioc.SPACE_INFO"], BtrfsLayouts.BTRFS_IOC_SPACE_INFO)
			assertEquals(values["ioc.SNAP_CREATE_V2"], BtrfsLayouts.BTRFS_IOC_SNAP_CREATE_V2)
			assertEquals(values["ioc.SUBVOL_CREATE_V2"], BtrfsLayouts.BTRFS_IOC_SUBVOL_CREATE_V2)
			assertEquals(values["ioc.SUBVOL_GETFLAGS"], BtrfsLayouts.BTRFS_IOC_SUBVOL_GETFLAGS)
			assertEquals(values["ioc.SUBVOL_SETFLAGS"], BtrfsLayouts.BTRFS_IOC_SUBVOL_SETFLAGS)
			assertEquals(values["ioc.FS_INFO"], BtrfsLayouts.BTRFS_IOC_FS_INFO)
			assertEquals(values["ioc.GET_SUBVOL_INFO"], BtrfsLayouts.BTRFS_IOC_GET_SUBVOL_INFO)
			assertEquals(values["ioc.SNAP_DESTROY_V2"], BtrfsLayouts.BTRFS_IOC_SNAP_DESTROY_V2)
			assertEquals(values["ioc.FS_IOC_GETFLAGS"], BtrfsLayouts.FS_IOC_GETFLAGS)

			assertEquals(values["const.BTRFS_SUBVOL_RDONLY"], BtrfsLayouts.BTRFS_SUBVOL_RDONLY)
			assertEquals(values["const.BTRFS_ROOT_SUBVOL_RDONLY"], BtrfsLayouts.BTRFS_ROOT_SUBVOL_RDONLY)
			assertEquals(values["const.BTRFS_FIRST_FREE_OBJECTID"], BtrfsLayouts.BTRFS_FIRST_FREE_OBJECTID)
			assertEquals(values["const.FS_NOCOW_FL"], BtrfsLayouts.FS_NOCOW_FL.toLong())
			assertEquals(values["const.AT_FDCWD"], BtrfsLayouts.AT_FDCWD.toLong())
			assertEquals(values["const.RENAME_EXCHANGE"], BtrfsLayouts.RENAME_EXCHANGE.toLong())
			assertEquals(values["const.EPERM"], BtrfsLayouts.EPERM.toLong())
			assertEquals(values["const.ENOENT"], BtrfsLayouts.ENOENT.toLong())
			assertEquals(values["const.EBUSY"], BtrfsLayouts.EBUSY.toLong())
			assertEquals(values["const.EXDEV"], BtrfsLayouts.EXDEV.toLong())
			assertEquals(values["const.ENOSPC"], BtrfsLayouts.ENOSPC.toLong())
			assertEquals(values["const.EROFS"], BtrfsLayouts.EROFS.toLong())
			assertEquals(values["const.EOPNOTSUPP"], BtrfsLayouts.EOPNOTSUPP.toLong())
		} finally {
			tmpDir.toFile().deleteRecursively()
		}
	}
}
