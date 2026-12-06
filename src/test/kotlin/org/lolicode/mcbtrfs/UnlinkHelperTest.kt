package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.nativefs.UnlinkHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class UnlinkHelperTest {
	@Test
	fun `handles 0555 read-only inner directories and deep directory trees without StackOverflowError`(@TempDir tmp: Path) {
		val root = tmp.resolve("subvol")
		Files.createDirectories(root)

		// 1. 0555 read-only inner directory containing a file
		val roDir = root.resolve("readonly_dir")
		Files.createDirectories(roDir)
		Files.writeString(roDir.resolve("inside.txt"), "locked")
		Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("r-xr-xr-x"))

		// 1b. 0444 read-only-no-exec, 0111 execute-only, and 0000 no-access inner directories
		val readOnlyNoExecDir = root.resolve("read_no_exec_dir")
		Files.createDirectories(readOnlyNoExecDir)
		Files.writeString(readOnlyNoExecDir.resolve("inside_444.txt"), "r")
		Files.setPosixFilePermissions(readOnlyNoExecDir, PosixFilePermissions.fromString("r--r--r--"))

		val execOnlyDir = root.resolve("exec_only_dir")
		Files.createDirectories(execOnlyDir)
		Files.writeString(execOnlyDir.resolve("hidden.txt"), "x")
		Files.setPosixFilePermissions(execOnlyDir, PosixFilePermissions.fromString("--x--x--x"))
		val zeroPermDir = root.resolve("zero_perm_dir")
		Files.createDirectories(zeroPermDir)
		Files.writeString(zeroPermDir.resolve("inside_000.txt"), "0")
		Files.setPosixFilePermissions(zeroPermDir, PosixFilePermissions.fromString("---------"))

		// 2. Deep directory tree exercising explicit heap-stack traversal
		var cur = root.resolve("deep")
		Files.createDirectories(cur)
		repeat(400) { idx ->
			cur = cur.resolve("d$idx")
			Files.createDirectory(cur)
		}
		Files.writeString(cur.resolve("leaf.txt"), "deep-leaf")

		UnlinkHelper.deleteDirectoryContentsSafely(root, batchSize = 16, shouldYield = { false }, onYield = {})
		assertEquals(0L, Files.list(root).use { it.count() }, "Expected all contents including 0555/0444/0111/0000 dirs & deep tree to be deleted")
	}

	@Test
	fun `handles restricted permissions on rootDir itself (0555, 0444, 0111, 0000)`(@TempDir tmp: Path) {
		val modes = listOf("r-xr-xr-x", "r--r--r--", "--x--x--x", "---------")
		for ((i, mode) in modes.withIndex()) {
			val root = tmp.resolve("root_$i")
			Files.createDirectories(root.resolve("nested"))
			Files.writeString(root.resolve("nested/data.txt"), "payload-$i")
			Files.setPosixFilePermissions(root, PosixFilePermissions.fromString(mode))

			UnlinkHelper.deleteDirectoryContentsSafely(root, batchSize = 8, shouldYield = { false }, onYield = {})
			assertEquals(0L, Files.list(root).use { it.count() }, "Expected rootDir with mode $mode to be emptied")
		}
	}
}
