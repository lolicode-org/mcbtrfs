package org.lolicode.mcbtrfs.core

import org.lolicode.mcbtrfs.config.StorageConfig
import org.lolicode.mcbtrfs.nativefs.BtrfsOps
import org.lolicode.mcbtrfs.nativefs.SpaceReport
import java.nio.file.Path
import java.util.Locale

enum class SpaceStatus {
	HEALTHY,
	WARN,
	CRITICAL,
}

data class SpaceEvaluation(
	val status: SpaceStatus,
	val report: SpaceReport,
	val technicalReason: String?,
	val isMetadataExhaustion: Boolean = false,
) {
	val usableGiBFormatted: String
		get() = String.format(Locale.ROOT, "%.1f", report.usableBytes.toDouble() / (1024.0 * 1024.0 * 1024.0))

	val totalGiBFormatted: String
		get() = String.format(Locale.ROOT, "%.1f", report.totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0))

	val metadataFreeMiB: Long
		get() = report.metadataFreeBytes / (1024L * 1024L)

	val metadataTotalMiB: Long
		get() = report.metadataTotalBytes / (1024L * 1024L)
}

/**
 * Evaluates both `statvfs` usable space and `BTRFS_IOC_SPACE_INFO` metadata/global-reserve headroom.
 *
 * Estimates allocatable unallocated space as `(usableBytes - dataFreeBytes).coerceAtLeast(0L)`:
 * in Linux `fs/btrfs/super.c` (`btrfs_statfs`), `f_bavail` equals allocated free DATA space plus
 * `btrfs_calc_avail_data_space(...)` computed by the kernel across all devices and RAID profiles
 * (`SINGLE`, `DUP`, `RAID0`, `RAID1`, `RAID10`, `RAID1C3`, `RAID1C4`, `RAID5`, `RAID6`, and asymmetric
 * multi-disk arrays) without requiring privileged `BTRFS_IOC_DEV_INFO` (`CAP_SYS_ADMIN`).
 *
 * Implements a strict block + alert policy (never prunes beyond configured retention rules).
 */
object SpaceMonitor {
	private const val ONE_GIB: Long = 1024L * 1024L * 1024L

	fun evaluate(path: Path, config: StorageConfig, ops: BtrfsOps): SpaceEvaluation {
		val report = ops.querySpaceReport(path)
		return evaluateReport(report, config)
	}

	fun evaluateReport(report: SpaceReport, config: StorageConfig): SpaceEvaluation {
		if (report.usableBytes < config.minFreeSpaceBytes) {
			return SpaceEvaluation(
				status = SpaceStatus.CRITICAL,
				report = report,
				technicalReason = "Available Btrfs space ${formatGiB(report.usableBytes)} GiB is below minFreeSpaceGiB=${config.minFreeSpaceGiB}",
			)
		}

		// Detect Btrfs metadata chunk starvation regardless of how much unused space remains in DATA chunks,
		// skipping mixed-bg filesystems where data and metadata share the same block groups.
		if (report.metadataTotalBytes > 0L && !report.hasMixedDataMetadataOnly && config.minMetadataHeadroomBytes > 0L) {
			val allocatableUnallocated = (report.usableBytes - report.dataFreeBytes).coerceAtLeast(0L)
			val metadataHeadroom = report.metadataFreeBytes
			val globalReservePressure = report.globalReserveTotalBytes > 0L && report.globalReserveUsedBytes > 0L

			if (metadataHeadroom < config.minMetadataHeadroomBytes &&
				(allocatableUnallocated < ONE_GIB || globalReservePressure)
			) {
				return SpaceEvaluation(
					status = SpaceStatus.CRITICAL,
					report = report,
					technicalReason = "Btrfs metadata headroom critically low " +
						"(metadataFree=${metadataHeadroom / (1024 * 1024)} MiB < ${config.minMetadataHeadroomMiB} MiB, " +
						"allocatableUnallocated=${formatGiB(allocatableUnallocated)} GiB, globalRsvUsed=${report.globalReserveUsedBytes} B)",
					isMetadataExhaustion = true,
				)
			}
		}

		if (report.usableBytes < config.warnFreeSpaceBytes) {
			return SpaceEvaluation(
				status = SpaceStatus.WARN,
				report = report,
				technicalReason = "Available Btrfs space ${formatGiB(report.usableBytes)} GiB is below warnFreeSpaceGiB=${config.warnFreeSpaceGiB}",
			)
		}

		return SpaceEvaluation(
			status = SpaceStatus.HEALTHY,
			report = report,
			technicalReason = null,
		)
	}

	private fun formatGiB(bytes: Long): String =
		String.format(Locale.ROOT, "%.2f", bytes.toDouble() / ONE_GIB.toDouble())
}
