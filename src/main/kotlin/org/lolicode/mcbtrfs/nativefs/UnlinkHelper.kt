package org.lolicode.mcbtrfs.nativefs

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

/**
 * Symlink-safe, TOCTOU-resistant recursive directory emptying built on [SecureDirectoryStream]
 * (`openat` / `unlinkat` without following symlinks), using an explicit heap stack (avoiding
 * `StackOverflowError` on deeply nested trees), owner-write recovery for read-only (`0555`) inner
 * directories, and cooperative batch yielding so background `.trash/` cleanup pauses immediately
 * when a higher-priority operation arrives.
 */
object UnlinkHelper {
	private class Frame(
		val stream: SecureDirectoryStream<Path>,
		val parentStream: SecureDirectoryStream<Path>?,
		val nameInParent: Path?,
		val pendingNames: ArrayDeque<Path>,
	)

	fun deleteDirectoryContentsSafely(
		rootDir: Path,
		batchSize: Int,
		shouldYield: () -> Boolean,
		onYield: () -> Unit,
	) {
		require(batchSize >= 1) { "batchSize must be >= 1" }
		if (Files.isSymbolicLink(rootDir)) {
			throw IOException("Refusing to recursively empty symbolic link: $rootDir")
		}
		if (!Files.exists(rootDir, LinkOption.NOFOLLOW_LINKS)) {
			return
		}
		val rootStream = openSecureRoot(rootDir)
		val stack = ArrayDeque<Frame>()
		var unlinked = 0

		try {
			stack.addLast(createFrame(rootStream, parentStream = null, nameInParent = null))

			while (stack.isNotEmpty()) {
				if (Thread.currentThread().isInterrupted) {
					throw InterruptedException("Trash cleanup interrupted")
				}

				val frame = stack.last()
				if (frame.pendingNames.isEmpty()) {
					stack.removeLast()
					frame.stream.close()
					if (frame.parentStream != null && frame.nameInParent != null) {
						deleteDirectoryWithPermRetry(frame.parentStream, frame.nameInParent)
						unlinked++
						if (unlinked % batchSize == 0 && shouldYield()) {
							onYield()
						}
					}
					continue
				}

				val relName = frame.pendingNames.removeFirst()
				val attrs = try {
					readBasicAttributesWithPermRetry(frame.stream, relName)
				} catch (_: NoSuchFileException) {
					continue
				}

				if (attrs.isDirectory && !attrs.isSymbolicLink) {
					val childStream = openChildDirectoryWithPermRetry(frame.stream, relName) ?: continue
					try {
						stack.addLast(createFrame(childStream, parentStream = frame.stream, nameInParent = relName))
					} catch (t: Throwable) {
						childStream.close()
						throw t
					}
				} else {
					deleteFileWithPermRetry(frame.stream, relName)
					unlinked++
					if (unlinked % batchSize == 0 && shouldYield()) {
						onYield()
					}
				}
			}
		} finally {
			while (stack.isNotEmpty()) {
				try {
					stack.removeLast().stream.close()
				} catch (_: IOException) {
				}
			}
		}
	}

	private fun openSecureRoot(rootDir: Path): SecureDirectoryStream<Path> {
		val stream = try {
			Files.newDirectoryStream(rootDir)
		} catch (e: AccessDeniedException) {
			ensureOwnerDirPermissions(rootDir)
			Files.newDirectoryStream(rootDir)
		}
		if (stream !is SecureDirectoryStream<Path>) {
			stream.close()
			throw IOException("Filesystem does not support SecureDirectoryStream for safe unlinking: $rootDir")
		}
		return stream
	}

	private fun createFrame(
		stream: SecureDirectoryStream<Path>,
		parentStream: SecureDirectoryStream<Path>?,
		nameInParent: Path?,
	): Frame {
		val entries = ArrayDeque<Path>()
		for (entry in stream) {
			entries.addLast(entry.fileName)
		}
		return Frame(stream, parentStream, nameInParent, entries)
	}

	private fun readBasicAttributesWithPermRetry(
		parent: SecureDirectoryStream<Path>,
		relName: Path,
	): java.nio.file.attribute.BasicFileAttributes {
		return try {
			parent.getFileAttributeView(relName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
				.readAttributes()
		} catch (e: AccessDeniedException) {
			// A 0444 directory opens and lists entries, but fstatat() on children needs OWNER_EXECUTE on parent.
			if (!grantOwnerDirPermissionsOnStream(parent)) throw e
			parent.getFileAttributeView(relName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
				.readAttributes()
		}
	}

	private fun openChildDirectoryWithPermRetry(
		parent: SecureDirectoryStream<Path>,
		relName: Path,
	): SecureDirectoryStream<Path>? {
		return try {
			parent.newDirectoryStream(relName, LinkOption.NOFOLLOW_LINKS)
		} catch (_: NoSuchFileException) {
			null
		} catch (e: AccessDeniedException) {
			if (!grantOwnerDirPermissions(parent, relName)) throw e
			try {
				parent.newDirectoryStream(relName, LinkOption.NOFOLLOW_LINKS)
			} catch (_: NoSuchFileException) {
				null
			}
		}
	}

	private fun deleteFileWithPermRetry(parent: SecureDirectoryStream<Path>, relName: Path) {
		try {
			parent.deleteFile(relName)
		} catch (_: NoSuchFileException) {
			// Already removed
		} catch (e: AccessDeniedException) {
			// Removing an entry requires write+exec on the containing directory (`fchmod(dfd)` directly)
			if (!grantOwnerDirPermissionsOnStream(parent)) throw e
			try {
				parent.deleteFile(relName)
			} catch (_: NoSuchFileException) {
			}
		}
	}

	private fun deleteDirectoryWithPermRetry(parent: SecureDirectoryStream<Path>, relName: Path) {
		try {
			parent.deleteDirectory(relName)
		} catch (_: NoSuchFileException) {
			// Already removed
		} catch (e: AccessDeniedException) {
			if (!grantOwnerDirPermissionsOnStream(parent)) throw e
			try {
				parent.deleteDirectory(relName)
			} catch (_: NoSuchFileException) {
			}
		}
	}

	/** Invokes `fchmod(dfd)` directly on the already-open directory stream FD (portable across all Linux kernels). */
	private fun grantOwnerDirPermissionsOnStream(dirStream: SecureDirectoryStream<Path>): Boolean {
		return try {
			val view = dirStream.getFileAttributeView(PosixFileAttributeView::class.java) ?: return false
			addOwnerRwx(view)
		} catch (_: Exception) {
			false
		}
	}

	private fun grantOwnerDirPermissions(parent: SecureDirectoryStream<Path>, relName: Path): Boolean {
		return try {
			val noFollowView = parent.getFileAttributeView(relName, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
				?: return false
			try {
				addOwnerRwx(noFollowView)
			} catch (_: IOException) {
				// On Linux < 6.6 (without fchmodat2 AT_SYMLINK_NOFOLLOW), OpenJDK falls back to openat(O_RDONLY|O_NOFOLLOW),
				// which fails on 0111/0000 dirs. Re-verify non-symlink and use fchmodat(dfd, relName, mode, 0).
				val attrs = parent.getFileAttributeView(relName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
					.readAttributes()
				if (!attrs.isDirectory || attrs.isSymbolicLink) return false
				val directView = parent.getFileAttributeView(relName, PosixFileAttributeView::class.java) ?: return false
				addOwnerRwx(directView)
			}
		} catch (_: Exception) {
			false
		}
	}

	private fun addOwnerRwx(view: PosixFileAttributeView): Boolean {
		val perms = HashSet(view.readAttributes().permissions())
		val changed = perms.add(PosixFilePermission.OWNER_READ) or
			perms.add(PosixFilePermission.OWNER_WRITE) or
			perms.add(PosixFilePermission.OWNER_EXECUTE)
		if (changed) {
			view.setPermissions(perms)
		}
		return changed
	}

	private fun ensureOwnerDirPermissions(dir: Path) {
		try {
			val noFollowView = Files.getFileAttributeView(dir, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
				?: return
			try {
				addOwnerRwx(noFollowView)
			} catch (_: IOException) {
				// OpenJDK UnixFileAttributeViews$Posix.setMode(NOFOLLOW_LINKS) opens O_RDONLY -> EACCES -> retries
				// O_WRONLY -> EISDIR (FileSystemException) on 0111/0000 dirs. Re-verify non-symlink and use chmod().
				if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
				val directView = Files.getFileAttributeView(dir, PosixFileAttributeView::class.java) ?: return
				addOwnerRwx(directView)
			}
		} catch (_: Exception) {
		}
	}
}
