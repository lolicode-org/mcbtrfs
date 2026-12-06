package org.lolicode.mcbtrfs

import org.lolicode.mcbtrfs.config.StorageConfig
import org.lolicode.mcbtrfs.core.SpaceMonitor
import org.lolicode.mcbtrfs.core.SpaceStatus
import org.lolicode.mcbtrfs.nativefs.BtrfsLayouts
import org.lolicode.mcbtrfs.nativefs.SpaceGroupInfo
import org.lolicode.mcbtrfs.nativefs.SpaceReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpaceMonitorTest {
	private val giB = 1024L * 1024L * 1024L
	private val miB = 1024L * 1024L
	private val defaultStorage = StorageConfig(warnFreeSpaceGiB = 10.0, minFreeSpaceGiB = 5.0, minMetadataHeadroomMiB = 512L)

	@Test
	fun `single-disk DUP metadata starvation triggers CRITICAL even when DATA usableBytes is 200 GiB`() {
		// 500 GiB single disk: 490 GiB DATA (200 GiB free), 5 GiB METADATA (DUP -> 10 GiB phys, 100 MiB free), 0 unallocated.
		// btrfs_statfs reports usableBytes = dataFree (200 GiB) + allocatableUnallocated (0) = 200 GiB.
		val report = SpaceReport(
			usableBytes = 200L * giB,
			totalBytes = 500L * giB,
			groups = listOf(
				SpaceGroupInfo(BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA, totalBytes = 490L * giB, usedBytes = 290L * giB),
				SpaceGroupInfo(
					BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA or BtrfsLayouts.BTRFS_BLOCK_GROUP_DUP,
					totalBytes = 5L * giB,
					usedBytes = 5L * giB - 100L * miB,
				),
			),
		)

		val eval = SpaceMonitor.evaluateReport(report, defaultStorage)
		assertEquals(SpaceStatus.CRITICAL, eval.status)
		assertTrue(eval.isMetadataExhaustion, "Expected metadata exhaustion flag to distinguish from low data space")
		assertTrue(eval.technicalReason?.contains("allocatableUnallocated=0.00 GiB") == true, "Reason: ${eval.technicalReason}")

		// Contrast: low usable data space sets isMetadataExhaustion = false
		val lowDataEval = SpaceMonitor.evaluateReport(
			SpaceReport(usableBytes = 2L * giB, totalBytes = 100L * giB, groups = emptyList()),
			defaultStorage,
		)
		assertEquals(SpaceStatus.CRITICAL, lowDataEval.status)
		assertEquals(false, lowDataEval.isMetadataExhaustion)
	}

	@Test
	fun `2-device RAID1 past 50 percent allocation with ample unallocated space reports HEALTHY`() {
		// Two 100 GiB disks (200 GiB raw -> btrfs_statfs divides f_blocks by RAID1 factor=2 -> totalBytes=100 GiB):
		// 60 GiB logical DATA allocated (10 GiB free inside DATA), 1 GiB logical METADATA (300 MiB free < 512 MiB),
		// 78 GiB raw unallocated = 39 GiB logical RAID1 allocatable -> usableBytes = 10 + 39 = 49 GiB.
		val report = SpaceReport(
			usableBytes = 49L * giB,
			totalBytes = 100L * giB,
			groups = listOf(
				SpaceGroupInfo(
					BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA or BtrfsLayouts.BTRFS_BLOCK_GROUP_RAID1,
					totalBytes = 60L * giB,
					usedBytes = 50L * giB,
				),
				SpaceGroupInfo(
					BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA or BtrfsLayouts.BTRFS_BLOCK_GROUP_RAID1,
					totalBytes = 1L * giB,
					usedBytes = 1L * giB - 300L * miB,
				),
			),
		)

		val eval = SpaceMonitor.evaluateReport(report, defaultStorage)
		assertEquals(SpaceStatus.HEALTHY, eval.status, "RAID1 at 60% allocation with 39 GiB unallocated must NOT false-CRITICAL")
	}

	@Test
	fun `2-device RAID1 and asymmetric RAID1 detect true metadata starvation when allocatable unallocated is zero`() {
		// Two 100 GiB disks (or asymmetric 100 GiB + 200 GiB where 100 GiB is full on disk 1):
		// 99 GiB logical RAID1 DATA (40 GiB free inside DATA), 1 GiB RAID1 META (100 MiB free),
		// kernel btrfs_calc_avail_data_space() returns 0 -> usableBytes = 40 GiB.
		val report = SpaceReport(
			usableBytes = 40L * giB,
			totalBytes = 100L * giB,
			groups = listOf(
				SpaceGroupInfo(
					BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA or BtrfsLayouts.BTRFS_BLOCK_GROUP_RAID1,
					totalBytes = 99L * giB,
					usedBytes = 59L * giB,
				),
				SpaceGroupInfo(
					BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA or BtrfsLayouts.BTRFS_BLOCK_GROUP_RAID1,
					totalBytes = 1L * giB,
					usedBytes = 1L * giB - 100L * miB,
				),
			),
		)

		val eval = SpaceMonitor.evaluateReport(report, defaultStorage)
		assertEquals(SpaceStatus.CRITICAL, eval.status)
	}

	@Test
	fun `global reserve usage triggers CRITICAL when metadata free is below threshold`() {
		val report = SpaceReport(
			usableBytes = 50L * giB,
			totalBytes = 100L * giB,
			groups = listOf(
				SpaceGroupInfo(BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA, totalBytes = 20L * giB, usedBytes = 10L * giB),
				SpaceGroupInfo(BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA, totalBytes = 1L * giB, usedBytes = 1L * giB - 128L * miB),
				SpaceGroupInfo(BtrfsLayouts.BTRFS_SPACE_INFO_GLOBAL_RSV, totalBytes = 512L * miB, usedBytes = 64L * miB),
			),
		)

		val eval = SpaceMonitor.evaluateReport(report, defaultStorage)
		assertEquals(SpaceStatus.CRITICAL, eval.status)
	}

	@Test
	fun `mixed data+metadata block groups do not false-CRITICAL on separate metadata threshold`() {
		val report = SpaceReport(
			usableBytes = 20L * giB,
			totalBytes = 30L * giB,
			groups = listOf(
				SpaceGroupInfo(
					BtrfsLayouts.BTRFS_BLOCK_GROUP_DATA or BtrfsLayouts.BTRFS_BLOCK_GROUP_METADATA,
					totalBytes = 10L * giB,
					usedBytes = 10L * giB - 200L * miB,
				),
			),
		)

		val eval = SpaceMonitor.evaluateReport(report, defaultStorage)
		assertEquals(SpaceStatus.HEALTHY, eval.status)
	}
}
