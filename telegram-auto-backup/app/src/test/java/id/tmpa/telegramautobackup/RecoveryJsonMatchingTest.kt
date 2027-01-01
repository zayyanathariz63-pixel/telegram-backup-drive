package id.tmpa.telegramautobackup

import id.tmpa.telegramautobackup.data.recovery.DisplayedSizeParser
import id.tmpa.telegramautobackup.data.recovery.LocalMediaSnapshot
import id.tmpa.telegramautobackup.data.recovery.RecoveryJsonParser
import id.tmpa.telegramautobackup.data.recovery.RecoveryJsonValidation
import id.tmpa.telegramautobackup.data.recovery.RecoveryMatchPlanner
import id.tmpa.telegramautobackup.data.recovery.RecoveryMatchStatus
import id.tmpa.telegramautobackup.data.recovery.RecoveryReferenceStatus
import id.tmpa.telegramautobackup.data.recovery.RecoverySourceList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryJsonMatchingTest {

    private fun local(
        dedupKey: String,
        name: String,
        size: Long,
        uri: String = "content://media/external/images/media/$dedupKey",
        dateAdded: Long = 1700000000L
    ) = LocalMediaSnapshot(
        dedupKey = dedupKey,
        contentUri = uri,
        displayName = name,
        mimeType = "image/jpeg",
        mediaKind = "PHOTO",
        sizeBytes = size,
        dateAddedSeconds = dateAdded
    )

    @Test
    fun parseClaudeUncertainSampleWithEmptyFiles_succeedsAndPreservesMetadata() {
        val sampleJson = """
            {
              "version": 1,
              "files": [],
              "uncertain": [
                {
                  "file_name": "Photo.jpg",
                  "file_size": null,
                  "displayed_size": "780.89 KB",
                  "upload_date": "2027-01-01",
                  "screenshot": 1,
                  "row": 1,
                  "reason": "Ukuran dibulatkan"
                }
              ],
              "metadata": {
                "total_extracted": 0,
                "total_uncertain": 1,
                "total_possible_duplicates": 0
              }
            }
        """.trimIndent()

        val result = RecoveryJsonParser.parse(sampleJson)
        assertTrue(result is RecoveryJsonValidation.Valid)
        val parsed = (result as RecoveryJsonValidation.Valid).parsed

        assertEquals(1, parsed.schemaVersion)
        assertEquals(0, parsed.totalFilesRaw)
        assertEquals(1, parsed.totalUncertainRaw)
        assertEquals(1, parsed.totalRawEntries)
        assertEquals(1, parsed.validUniqueEntries.size)
        assertEquals(1, parsed.needsReviewEntriesCount)
        assertEquals(0, parsed.invalidEntries.size)
        assertNotNull(parsed.metadata)
        assertEquals(1, parsed.metadata?.totalUncertain)

        val entry = parsed.validUniqueEntries.single()
        assertEquals("Photo.jpg", entry.fileName)
        assertNull(entry.fileSizeBytes)
        assertEquals(799631L, entry.estimatedSizeBytes) // 780.89 * 1024 rounded
        assertTrue(entry.isSizeEstimated)
        assertEquals("780.89 KB", entry.displayedSize)
        assertEquals("2027-01-01", entry.uploadDate)
        assertEquals(1, entry.screenshot)
        assertEquals(1, entry.row)
        assertEquals("Ukuran dibulatkan", entry.reason)
        assertEquals(RecoverySourceList.UNCERTAIN, entry.sourceList)
        assertEquals(RecoveryReferenceStatus.NEEDS_REVIEW, entry.reviewStatus)

        // Pastikan bahkan bila ukuran lokal sangat dekat, tetap TIDAK otomatis dianggap UPLOADED.
        val plan = RecoveryMatchPlanner.buildPlan(
            parsed = parsed,
            localMedia = listOf(local("k1", "Photo.jpg", 799631L))
        )
        assertEquals(0, plan.matchedCount)
        assertEquals(1, plan.needsReviewCount)
        assertEquals(RecoveryMatchStatus.NEEDS_REVIEW, plan.evaluations.single().status)
        assertEquals(1, plan.localNotInJsonCount)
    }

    @Test
    fun displayedSizeParser_handlesKbMbGbAndCommaDecimals() {
        assertEquals(512L, DisplayedSizeParser.parseToEstimatedBytes("512 B")?.estimatedBytes)
        assertEquals(799631L, DisplayedSizeParser.parseToEstimatedBytes("780.89 KB")?.estimatedBytes)
        assertEquals(1572864L, DisplayedSizeParser.parseToEstimatedBytes("1,5 MB")?.estimatedBytes)
        assertEquals(2147483648L, DisplayedSizeParser.parseToEstimatedBytes("2 GB")?.estimatedBytes)
        assertNull(DisplayedSizeParser.parseToEstimatedBytes(""))
        assertNull(DisplayedSizeParser.parseToEstimatedBytes("0 KB"))
        assertNull(DisplayedSizeParser.parseToEstimatedBytes("unknown"))
    }

    @Test
    fun parseRepeatedFileNamesAndTruncatedNames_keepsBothDistinctAndFlagsNeedsReview() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "IMG_2027….jpg", "file_size": 120000 }
              ],
              "uncertain": [
                {
                  "file_name": "Photo.jpg",
                  "file_size": null,
                  "displayed_size": "780.89 KB",
                  "upload_date": "2027-01-01",
                  "screenshot": 1,
                  "row": 1,
                  "reason": "Ukuran dibulatkan"
                },
                {
                  "file_name": "Photo.jpg",
                  "file_size": null,
                  "displayed_size": "780.89 KB",
                  "upload_date": "2027-01-01",
                  "screenshot": 1,
                  "row": 2,
                  "reason": "Ukuran dibulatkan"
                }
              ]
            }
        """.trimIndent()

        val result = RecoveryJsonParser.parse(json)
        assertTrue(result is RecoveryJsonValidation.Valid)
        val parsed = (result as RecoveryJsonValidation.Valid).parsed

        assertEquals(3, parsed.validUniqueEntries.size)
        val truncated = parsed.validUniqueEntries.first { it.fileName == "IMG_2027….jpg" }
        assertTrue(truncated.isTruncatedName)
        assertEquals(RecoveryReferenceStatus.NEEDS_REVIEW, truncated.reviewStatus)

        val photos = parsed.validUniqueEntries.filter { it.fileName == "Photo.jpg" }
        assertEquals(2, photos.size)
        assertNotEquals(photos[0].computeReferenceKey(), photos[1].computeReferenceKey())
        assertTrue(photos.all { it.isPossibleDuplicate })
        assertTrue(photos.all { it.reviewStatus == RecoveryReferenceStatus.NEEDS_REVIEW })
        assertTrue(parsed.possibleDuplicatesCount >= 2)
    }

    @Test
    fun parseInvalidJson_rejectsMalformedEmptyWrongVersionAndBothArraysEmpty() {
        assertTrue(RecoveryJsonParser.parse("") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("{broken") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""{"version": 2, "files": [{"file_name": "a.jpg", "file_size": 10}]}""") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""{"version": 1, "files": [], "uncertain": []}""") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""{"version": 1}""") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""[{"file_name": "a.jpg", "file_size": 10}]""") is RecoveryJsonValidation.Invalid)
    }

    @Test
    fun buildPlan_matchesVerifiedExactNameAndSizeIgnoringUploadDate() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "IMG_001.jpg", "file_size": 2456789, "upload_date": "2020-01-01" }
              ]
            }
        """.trimIndent()
        val parsed = (RecoveryJsonParser.parse(json) as RecoveryJsonValidation.Valid).parsed
        assertFalse(parsed.validUniqueEntries.single().isSizeEstimated)

        val localItems = listOf(
            local("k1", "IMG_001.jpg", 2456789L, dateAdded = 1790000000L),
            local("k2", "IMG_NEW.jpg", 12345L)
        )
        val plan = RecoveryMatchPlanner.buildPlan(parsed, localItems)
        assertEquals(1, plan.matchedCount)
        assertEquals("k1", plan.matchedCandidates.single().dedupKey)
        assertEquals(0, plan.needsReviewCount)
        assertEquals(1, plan.localNotInJsonCount)
    }

    @Test
    fun buildPlan_protectsUploadedUploadingAmbiguousAndSizeMismatch() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "DONE.jpg", "file_size": 100 },
                { "file_name": "ACTIVE.jpg", "file_size": 200 },
                { "file_name": "DUP.jpg", "file_size": 5000 },
                { "file_name": "DIFF.jpg", "file_size": 2000 }
              ]
            }
        """.trimIndent()
        val parsed = (RecoveryJsonParser.parse(json) as RecoveryJsonValidation.Valid).parsed
        val localItems = listOf(
            local("k_done", "DONE.jpg", 100L),
            local("k_active", "ACTIVE.jpg", 200L),
            local("k_dup_1", "DUP.jpg", 5000L),
            local("k_dup_2", "DUP.jpg", 5000L),
            local("k_diff", "DIFF.jpg", 2048L)
        )
        val existing = mapOf(
            "k_done" to "UPLOADED",
            "k_active" to "UPLOADING"
        )

        val plan = RecoveryMatchPlanner.buildPlan(parsed, localItems, existing)
        assertEquals(2, plan.matchedCount)
        assertEquals(1, plan.alreadyUploadedProtectedCount)
        assertEquals(1, plan.currentlyUploadingProtectedCount)
        assertEquals(1, plan.ambiguousEntryCount)
        assertEquals(2, plan.ambiguousItems.size)
        assertEquals(1, plan.sizeMismatchCount)
    }

    @Test
    fun evaluateAgainstStoredReferences_distinguishesExactAndNeedsReview() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "EXACT.jpg", "file_size": 1234 }
              ],
              "uncertain": [
                { "file_name": "Photo.jpg", "file_size": null, "displayed_size": "780.89 KB", "screenshot": 1, "row": 1, "reason": "Ukuran dibulatkan" }
              ]
            }
        """.trimIndent()
        val parsed = (RecoveryJsonParser.parse(json) as RecoveryJsonValidation.Valid).parsed
        val summary = RecoveryMatchPlanner.evaluateAgainstStoredReferences(
            localMedia = listOf(
                local("k1", "EXACT.jpg", 1234L),
                local("k2", "Photo.jpg", 799631L),
                local("k3", "OTHER.jpg", 9999L)
            ),
            references = parsed.validUniqueEntries
        )
        assertEquals(1, summary.exactMatchesCount)
        assertEquals(1, summary.needsReviewMatchesCount)
    }
}
