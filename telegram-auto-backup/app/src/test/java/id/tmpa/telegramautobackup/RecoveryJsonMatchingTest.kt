package id.tmpa.telegramautobackup

import id.tmpa.telegramautobackup.data.recovery.LocalMediaSnapshot
import id.tmpa.telegramautobackup.data.recovery.RecoveryJsonParser
import id.tmpa.telegramautobackup.data.recovery.RecoveryJsonValidation
import id.tmpa.telegramautobackup.data.recovery.RecoveryMatchPlanner
import id.tmpa.telegramautobackup.data.recovery.RecoveryMatchStatus
import org.junit.Assert.assertEquals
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
    fun parseValidJson_returnsSchemaAndEntriesIncludingOptionalUploadDate() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "IMG_001.jpg", "file_size": 2456789, "upload_date": "2026-12-30" },
                { "file_name": "VID_002.mp4", "file_size": 9876543 }
              ]
            }
        """.trimIndent()

        val result = RecoveryJsonParser.parse(json)
        assertTrue(result is RecoveryJsonValidation.Valid)
        val parsed = (result as RecoveryJsonValidation.Valid).parsed
        assertEquals(1, parsed.schemaVersion)
        assertEquals(2, parsed.totalRawEntries)
        assertEquals(2, parsed.validUniqueEntries.size)
        assertEquals(0, parsed.duplicateEntriesCount)
        assertEquals(0, parsed.invalidEntries.size)
        assertEquals("2026-12-30", parsed.validUniqueEntries[0].uploadDate)
    }

    @Test
    fun parseInvalidJson_rejectsMalformedEmptyWrongVersionAndEmptyFiles() {
        assertTrue(RecoveryJsonParser.parse("") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("{broken") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""{"version": 2, "files": [{"file_name": "a.jpg", "file_size": 10}]}""") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""{"version": 1, "files": []}""") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""[{"file_name": "a.jpg", "file_size": 10}]""") is RecoveryJsonValidation.Invalid)
        assertTrue(RecoveryJsonParser.parse("""{"version": 1, "files": [{"file_name": "a.jpg", "file_size": 10},]}""") is RecoveryJsonValidation.Invalid)
    }

    @Test
    fun parseJson_countsInvalidEntriesAndDeduplicatesRepeatedItems() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "IMG_001.jpg", "file_size": 1000, "upload_date": "2026-12-20" },
                { "file_name": "IMG_001.jpg", "file_size": 1000, "upload_date": "2026-12-30" },
                { "file_name": "", "file_size": 500 },
                { "file_name": "../secret.jpg", "file_size": 500 },
                { "file_name": "IMG_NEG.jpg", "file_size": -10 },
                { "file_name": "IMG_DEC.jpg", "file_size": 12.5 },
                "not-an-object"
              ]
            }
        """.trimIndent()

        val result = RecoveryJsonParser.parse(json)
        assertTrue(result is RecoveryJsonValidation.Valid)
        val parsed = (result as RecoveryJsonValidation.Valid).parsed
        assertEquals(7, parsed.totalRawEntries)
        assertEquals(1, parsed.validUniqueEntries.size)
        assertEquals(1, parsed.duplicateEntriesCount)
        assertEquals(5, parsed.invalidEntries.size)
    }

    @Test
    fun buildPlan_matchesExactNameAndSizeIgnoringUploadDate() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "IMG_001.jpg", "file_size": 2456789, "upload_date": "2020-01-01" }
              ]
            }
        """.trimIndent()
        val parsed = (RecoveryJsonParser.parse(json) as RecoveryJsonValidation.Valid).parsed
        val localItems = listOf(
            local("k1", "IMG_001.jpg", 2456789L, dateAdded = 1790000000L),
            local("k2", "IMG_NEW.jpg", 12345L)
        )

        val plan = RecoveryMatchPlanner.buildPlan(parsed, localItems)
        assertEquals(1, plan.matchedCount)
        assertEquals("k1", plan.matchedCandidates.single().dedupKey)
        assertEquals(0, plan.notFoundCount)
        assertEquals(0, plan.ambiguousEntryCount)
        assertEquals(1, plan.localNotInJsonCount)
        assertEquals("k2", plan.localNotInJson.single().dedupKey)
    }

    @Test
    fun buildPlan_neverMarksSameNameDifferentSizeAsUploaded() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "IMG_001.jpg", "file_size": 2000 }
              ]
            }
        """.trimIndent()
        val parsed = (RecoveryJsonParser.parse(json) as RecoveryJsonValidation.Valid).parsed
        val localItems = listOf(local("k1", "IMG_001.jpg", 2048L))

        val plan = RecoveryMatchPlanner.buildPlan(parsed, localItems)
        assertEquals(0, plan.matchedCount)
        assertEquals(1, plan.sizeMismatchCount)
        assertEquals(RecoveryMatchStatus.SIZE_MISMATCH, plan.evaluations.single().status)
        assertEquals(1, plan.localNotInJsonCount)
    }

    @Test
    fun buildPlan_marksDuplicateLocalNameAndSizeAsAmbiguousAndNeverAutoUploads() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "DUP.jpg", "file_size": 5000 }
              ]
            }
        """.trimIndent()
        val parsed = (RecoveryJsonParser.parse(json) as RecoveryJsonValidation.Valid).parsed
        val localItems = listOf(
            local("k_dcim", "DUP.jpg", 5000L),
            local("k_dl", "DUP.jpg", 5000L),
            local("k_other", "OTHER.jpg", 7000L)
        )

        val plan = RecoveryMatchPlanner.buildPlan(parsed, localItems)
        assertEquals(0, plan.matchedCount)
        assertEquals(1, plan.ambiguousEntryCount)
        assertEquals(2, plan.ambiguousItems.size)
        assertEquals(1, plan.localNotInJsonCount)
        assertEquals("k_other", plan.localNotInJson.single().dedupKey)
    }

    @Test
    fun buildPlan_protectsAlreadyUploadedAndCurrentlyUploadingRows() {
        val json = """
            {
              "version": 1,
              "files": [
                { "file_name": "DONE.jpg", "file_size": 100 },
                { "file_name": "ACTIVE.jpg", "file_size": 200 },
                { "file_name": "MISSING.jpg", "file_size": 300 }
              ]
            }
        """.trimIndent()
        val parsed = (RecoveryJsonParser.parse(json) as RecoveryJsonValidation.Valid).parsed
        val localItems = listOf(
            local("k_done", "DONE.jpg", 100L),
            local("k_active", "ACTIVE.jpg", 200L),
            local("k_pending", "NEW.jpg", 400L)
        )
        val existing = mapOf(
            "k_done" to "UPLOADED",
            "k_active" to "UPLOADING",
            "k_pending" to "PENDING"
        )

        val plan = RecoveryMatchPlanner.buildPlan(parsed, localItems, existing)
        assertEquals(2, plan.matchedCount)
        assertEquals(1, plan.alreadyUploadedProtectedCount)
        assertEquals(1, plan.currentlyUploadingProtectedCount)
        assertEquals(1, plan.notFoundCount)
        assertEquals("MISSING.jpg", plan.notFoundEntries.single().fileName)
        assertEquals(1, plan.localNotInJsonCount)
        assertEquals("k_pending", plan.localNotInJson.single().dedupKey)
    }
}
