package id.tmpa.telegramautobackup

import id.tmpa.telegramautobackup.domain.ActiveUploadProgress
import id.tmpa.telegramautobackup.domain.SmartBackupPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pengujian unit untuk 10 skenario wajib Smart Parallel Upload:
 * 1. Antrean 10 file berukuran bervariasi (termasuk ukuran tidak diketahui).
 * 2. 2 file terbesar dipilih pertama.
 * 3. Concurrency maksimal 2 (tidak pernah > 2).
 * 4. Slot kosong langsung diisi file terbesar berikutnya tanpa menunggu slot lain.
 * 5. Satu file gagal sementara file lainnya tetap berhasil.
 * 6. Internet putus saat 2 upload aktif (defer tanpa penalti retry, lalu lanjut saat online).
 * 7. Aplikasi dimatikan / restart saat 2 upload aktif (pulih & lanjut tanpa duplikasi).
 * 8. File UPLOADED tidak pernah diunggah ulang.
 * 9. Tidak ada dua worker mengklaim file yang sama secara bersamaan.
 * 10. File besar maupun kecil akhirnya seluruhnya selesai diproses.
 */
class SmartParallelUploadTest {

    private data class SimRow(
        val id: Long,
        val name: String,
        val sizeBytes: Long,
        var status: String = "PENDING",
        var retryCount: Int = 0,
        var nextRetryAtMillis: Long = 0L,
        var tdLocalMessageId: Long? = null,
        var uploadCount: Int = 0
    )

    private class AtomicSimQueue(initialRows: List<SimRow>) {
        private val lock = Any()
        val rows: MutableList<SimRow> = initialRows.map { it.copy() }.toMutableList()
        val currentActive = AtomicInteger(0)
        val peakActive = AtomicInteger(0)

        fun claimNext(excludedIds: Set<Long>, nowMillis: Long): SimRow? = synchronized(lock) {
            val pending = rows.filter { it.status == "PENDING" }
            val retryable = rows.filter {
                it.status in setOf("RETRY", "FAILED") &&
                    it.retryCount < SmartBackupPolicy.MAX_RETRIES &&
                    it.nextRetryAtMillis <= nowMillis
            }
            val chosen = SmartBackupPolicy.pickNextCandidate(
                pendingItems = pending,
                failedItems = retryable,
                idOf = { it.id },
                retryCountOf = { it.retryCount },
                nextRetryAtOf = { it.nextRetryAtMillis },
                excludedIds = excludedIds,
                maxRetries = SmartBackupPolicy.MAX_RETRIES,
                nowMillis = nowMillis,
                sizeBytesOf = { it.sizeBytes }
            ) ?: return null

            if (chosen.status !in setOf("PENDING", "RETRY", "FAILED")) return null
            chosen.status = "UPLOADING"
            chosen.uploadCount++
            val active = currentActive.incrementAndGet()
            peakActive.updateAndGet { maxOf(it, active) }
            return chosen
        }

        fun markUploaded(id: Long) = synchronized(lock) {
            val row = rows.first { it.id == id }
            row.status = "UPLOADED"
            currentActive.decrementAndGet()
        }

        fun markFailure(id: Long, nowMillis: Long, delayMillis: Long = 30_000L) = synchronized(lock) {
            val row = rows.first { it.id == id }
            row.status = SmartBackupPolicy.resolveFailureStatus(
                currentRetryCount = row.retryCount,
                maxRetries = SmartBackupPolicy.MAX_RETRIES
            )
            row.retryCount++
            row.nextRetryAtMillis = nowMillis + delayMillis
            currentActive.decrementAndGet()
        }

        fun deferNetwork(id: Long) = synchronized(lock) {
            val row = rows.first { it.id == id }
            if (row.status != "UPLOADED") {
                row.status = "PENDING"
            }
            currentActive.decrementAndGet()
        }

        fun resetStuckUploadingOnRestart() = synchronized(lock) {
            rows.filter { it.status == "UPLOADING" }.forEach {
                it.status = "PENDING"
            }
            currentActive.set(0)
        }
    }

    private fun tenVariedFiles(): List<SimRow> = listOf(
        SimRow(1L, "Photo_Small.jpg", 2L * MB),
        SimRow(2L, "Video_A.mp4", 500L * MB),
        SimRow(3L, "Photo_Tiny.jpg", 500L * KB),
        SimRow(4L, "Video_C.mp4", 100L * MB),
        SimRow(5L, "Unknown_Size.jpg", 0L),
        SimRow(6L, "Video_B.mp4", 300L * MB),
        SimRow(7L, "Clip_Mid.mp4", 50L * MB),
        SimRow(8L, "Photo_Med.jpg", 5L * MB),
        SimRow(9L, "Video_D.mp4", 250L * MB),
        SimRow(10L, "Clip_Small.mp4", 15L * MB)
    )

    @Test
    fun scenario1And2_sortsTenVariedFilesLargestFirstAndPicksTopTwo() {
        val files = tenVariedFiles()
        val sorted = SmartBackupPolicy.sortByLargestByteSizeFirst(
            items = files,
            sizeBytesOf = { it.sizeBytes },
            tieBreakerOf = { it.id }
        )
        assertEquals(
            listOf(
                "Video_A.mp4",
                "Video_B.mp4",
                "Video_D.mp4",
                "Video_C.mp4",
                "Clip_Mid.mp4",
                "Clip_Small.mp4",
                "Photo_Med.jpg",
                "Photo_Small.jpg",
                "Photo_Tiny.jpg",
                "Unknown_Size.jpg"
            ),
            sorted.map { it.name }
        )

        val topTwo = SmartBackupPolicy.pickTopCandidates(
            pendingItems = files,
            failedItems = emptyList(),
            idOf = { it.id },
            sizeBytesOf = { it.sizeBytes },
            retryCountOf = { it.retryCount },
            nextRetryAtOf = { it.nextRetryAtMillis },
            excludedIds = emptySet(),
            limit = SmartBackupPolicy.MAX_PARALLEL_UPLOADS,
            maxRetries = SmartBackupPolicy.MAX_RETRIES,
            nowMillis = 1_000L
        )
        assertEquals(listOf("Video_A.mp4", "Video_B.mp4"), topTwo.map { it.name })
    }

    @Test
    fun scenario3And4And10_neverExceedsTwoConcurrentRefillsImmediatelyAndProcessesAll() {
        val queue = AtomicSimQueue(tenVariedFiles())
        val claimedOrder = mutableListOf<String>()
        val activeSlots = mutableListOf<SimRow>()

        // Isi awal 2 slot terbesar.
        repeat(SmartBackupPolicy.MAX_PARALLEL_UPLOADS) {
            val next = queue.claimNext(emptySet(), 1_000L)!!
            claimedOrder.add(next.name)
            activeSlots.add(next)
        }
        assertEquals(listOf("Video_A.mp4", "Video_B.mp4"), activeSlots.map { it.name })
        assertEquals(2, activeSlots.size)

        // Slot kedua (Video_B) selesai lebih dulu -> Video_D langsung mengisi tanpa menunggu Video_A.
        val finishedFirst = activeSlots.removeAt(1)
        queue.markUploaded(finishedFirst.id)
        val refill1 = queue.claimNext(emptySet(), 2_000L)!!
        claimedOrder.add(refill1.name)
        activeSlots.add(refill1)

        assertEquals("Video_D.mp4", refill1.name)
        assertTrue(activeSlots.any { it.name == "Video_A.mp4" })
        assertTrue(queue.peakActive.get() <= SmartBackupPolicy.MAX_PARALLEL_UPLOADS)

        // Selesaikan seluruh antrean dengan selalu mengisi ulang slot yang kosong.
        while (activeSlots.isNotEmpty()) {
            val done = activeSlots.removeAt(0)
            queue.markUploaded(done.id)
            val next = queue.claimNext(emptySet(), 3_000L)
            if (next != null) {
                claimedOrder.add(next.name)
                activeSlots.add(next)
            }
        }

        assertEquals(2, queue.peakActive.get())
        assertEquals(10, claimedOrder.size)
        assertTrue(queue.rows.all { it.status == "UPLOADED" })
        assertEquals("Unknown_Size.jpg", claimedOrder.last())
    }

    @Test
    fun scenario5_singleFileFailureDoesNotBlockOtherSlotAndUsesRetryThenFailed() {
        val queue = AtomicSimQueue(
            listOf(
                SimRow(1L, "Video_A.mp4", 500L * MB),
                SimRow(2L, "Video_B.mp4", 300L * MB),
                SimRow(3L, "Video_C.mp4", 100L * MB)
            )
        )
        val slot1 = queue.claimNext(emptySet(), 1_000L)!!
        val slot2 = queue.claimNext(emptySet(), 1_000L)!!

        // Video_A gagal sementara -> status RETRY; Video_B tetap berjalan dan UPLOADED.
        queue.markFailure(slot1.id, nowMillis = 2_000L)
        assertEquals("RETRY", queue.rows.first { it.id == slot1.id }.status)
        assertEquals("UPLOADING", queue.rows.first { it.id == slot2.id }.status)

        // Slot kosong langsung diisi Video_C sementara Video_B sukses.
        val slot3 = queue.claimNext(setOf(slot1.id), 2_000L)!!
        assertEquals("Video_C.mp4", slot3.name)
        queue.markUploaded(slot2.id)
        queue.markUploaded(slot3.id)

        assertEquals("UPLOADED", queue.rows.first { it.id == 2L }.status)
        assertEquals("UPLOADED", queue.rows.first { it.id == 3L }.status)

        // Verifikasi transisi RETRY -> FAILED saat retryCount mencapai MAX_RETRIES.
        assertEquals("RETRY", SmartBackupPolicy.resolveFailureStatus(0, SmartBackupPolicy.MAX_RETRIES))
        assertEquals("RETRY", SmartBackupPolicy.resolveFailureStatus(SmartBackupPolicy.MAX_RETRIES - 2, SmartBackupPolicy.MAX_RETRIES))
        assertEquals("FAILED", SmartBackupPolicy.resolveFailureStatus(SmartBackupPolicy.MAX_RETRIES - 1, SmartBackupPolicy.MAX_RETRIES))
    }

    @Test
    fun scenario6_networkDisconnectDefersBothActiveWithoutRetryPenaltyAndResumes() {
        val queue = AtomicSimQueue(
            listOf(
                SimRow(1L, "Video_A.mp4", 500L * MB),
                SimRow(2L, "Video_B.mp4", 300L * MB),
                SimRow(3L, "Photo_C.jpg", 5L * MB)
            )
        )
        val slot1 = queue.claimNext(emptySet(), 1_000L)!!
        val slot2 = queue.claimNext(emptySet(), 1_000L)!!

        // Internet putus di tengah upload: keduanya kembali ke PENDING tanpa menaikkan retryCount.
        queue.deferNetwork(slot1.id)
        queue.deferNetwork(slot2.id)

        assertEquals("PENDING", queue.rows.first { it.id == 1L }.status)
        assertEquals(0, queue.rows.first { it.id == 1L }.retryCount)
        assertEquals("PENDING", queue.rows.first { it.id == 2L }.status)
        assertEquals(0, queue.rows.first { it.id == 2L }.retryCount)

        // Ketika internet kembali, keduanya tetap diprioritaskan paling atas.
        val resumed1 = queue.claimNext(emptySet(), 10_000L)!!
        val resumed2 = queue.claimNext(emptySet(), 10_000L)!!
        assertEquals(listOf("Video_A.mp4", "Video_B.mp4"), listOf(resumed1.name, resumed2.name))
    }

    @Test
    fun scenario7_processRestartRecoversStuckUploadingKeepingTdLocalMessageId() {
        val queue = AtomicSimQueue(
            listOf(
                SimRow(1L, "Video_A.mp4", 500L * MB, status = "UPLOADING", tdLocalMessageId = 9001L),
                SimRow(2L, "Video_B.mp4", 300L * MB, status = "UPLOADING", tdLocalMessageId = 9002L),
                SimRow(3L, "Photo_C.jpg", 5L * MB, status = "PENDING")
            )
        )
        queue.resetStuckUploadingOnRestart()

        assertEquals("PENDING", queue.rows.first { it.id == 1L }.status)
        assertEquals(9001L, queue.rows.first { it.id == 1L }.tdLocalMessageId)
        assertEquals("PENDING", queue.rows.first { it.id == 2L }.status)
        assertEquals(9002L, queue.rows.first { it.id == 2L }.tdLocalMessageId)

        val picked = queue.claimNext(emptySet(), 5_000L)!!
        assertEquals("Video_A.mp4", picked.name)
        assertEquals(9001L, picked.tdLocalMessageId)
    }

    @Test
    fun scenario8_uploadedItemsAreNeverReUploaded() {
        val queue = AtomicSimQueue(
            listOf(
                SimRow(1L, "Already_Sent_Huge.mp4", 900L * MB, status = "UPLOADED", uploadCount = 1),
                SimRow(2L, "Already_Sent_Mid.mp4", 400L * MB, status = "UPLOADED", uploadCount = 1),
                SimRow(3L, "New_Small.jpg", 3L * MB, status = "PENDING")
            )
        )
        val first = queue.claimNext(emptySet(), 1_000L)!!
        assertEquals("New_Small.jpg", first.name)
        queue.markUploaded(first.id)

        val second = queue.claimNext(emptySet(), 2_000L)
        assertEquals(null, second)
        assertEquals(1, queue.rows.first { it.id == 1L }.uploadCount)
        assertEquals(1, queue.rows.first { it.id == 2L }.uploadCount)
    }

    @Test
    fun scenario9_atomicClaimPreventsTwoWorkersFromClaimingSameFile() {
        val queue = AtomicSimQueue(tenVariedFiles())
        val claimedIds = ConcurrentHashMap.newKeySet<Long>()
        val duplicates = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(6)

        try {
            val tasks = (1..6).map {
                pool.submit {
                    while (true) {
                        val row = queue.claimNext(emptySet(), 1_000L) ?: break
                        if (!claimedIds.add(row.id)) {
                            duplicates.incrementAndGet()
                        }
                        queue.markUploaded(row.id)
                    }
                }
            }
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(0, duplicates.get())
        assertEquals(10, claimedIds.size)
        assertTrue(queue.rows.all { it.uploadCount == 1 })
    }

    @Test
    fun activeUploadProgress_handlesUnknownSizeSafely() {
        val known = ActiveUploadProgress(1L, "Video_A.mp4", 100L * MB, 45L * MB, "VIDEO", 1_000L)
        assertTrue(known.hasKnownSize)
        assertEquals(45, known.progressPercent)

        val unknown = ActiveUploadProgress(2L, "Unknown.jpg", 0L, 0L, "PHOTO", 1_000L)
        assertFalse(unknown.hasKnownSize)
        assertEquals(0, unknown.progressPercent)
    }

    companion object {
        private const val KB = 1024L
        private const val MB = 1024L * 1024L
    }
}
