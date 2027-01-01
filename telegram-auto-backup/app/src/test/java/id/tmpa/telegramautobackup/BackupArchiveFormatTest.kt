package id.tmpa.telegramautobackup

import id.tmpa.telegramautobackup.data.migration.BackupArchiveFormat
import id.tmpa.telegramautobackup.data.migration.BackupFileEntry
import id.tmpa.telegramautobackup.data.migration.BackupManifest
import id.tmpa.telegramautobackup.data.migration.BackupRecordCounts
import id.tmpa.telegramautobackup.data.migration.BackupValidationResult
import id.tmpa.telegramautobackup.data.migration.RestoreMergeAction
import id.tmpa.telegramautobackup.data.migration.SafeBackupSettingsPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupArchiveFormatTest {

    private fun sampleManifest(
        formatVersion: Int = BackupArchiveFormat.FORMAT_VERSION,
        appPackage: String = BackupArchiveFormat.EXPECTED_PACKAGE,
        roomSchemaVersion: Int = 2,
        files: List<BackupFileEntry>? = null
    ): BackupManifest {
        val dbBytes = "sqlite-sample".toByteArray(Charsets.UTF_8)
        val settingsBytes = """{"networkMode":"WIFI_ONLY"}""".toByteArray(Charsets.UTF_8)
        return BackupManifest(
            formatVersion = formatVersion,
            appPackage = appPackage,
            appVersionCode = 4,
            appVersionName = "0.2.2",
            roomSchemaVersion = roomSchemaVersion,
            exportedAtMillis = 1700000000000L,
            counts = BackupRecordCounts(
                total = 10,
                pending = 3,
                uploading = 1,
                uploaded = 4,
                failed = 1,
                skipped = 1
            ),
            tdlibSessionIncluded = false,
            tdlibSessionNote = BackupArchiveFormat.TDLIB_SESSION_NOTE,
            files = files ?: listOf(
                BackupFileEntry(
                    path = BackupArchiveFormat.DATABASE_ENTRY,
                    sha256 = BackupArchiveFormat.sha256Hex(dbBytes),
                    sizeBytes = dbBytes.size.toLong()
                ),
                BackupFileEntry(
                    path = BackupArchiveFormat.SETTINGS_ENTRY,
                    sha256 = BackupArchiveFormat.sha256Hex(settingsBytes),
                    sizeBytes = settingsBytes.size.toLong()
                )
            )
        )
    }

    @Test
    fun manifestRoundTripAndValidation_succeedsForSupportedSchema() {
        val original = sampleManifest(roomSchemaVersion = 2)
        val json = BackupArchiveFormat.serializeManifest(original)
        val result = BackupArchiveFormat.parseAndValidateManifest(json, supportedMaxSchemaVersion = 2)

        assertTrue(result is BackupValidationResult.Valid)
        val parsed = (result as BackupValidationResult.Valid).manifest
        assertEquals(original.formatVersion, parsed.formatVersion)
        assertEquals(original.appPackage, parsed.appPackage)
        assertEquals(original.appVersionCode, parsed.appVersionCode)
        assertEquals(original.appVersionName, parsed.appVersionName)
        assertEquals(original.roomSchemaVersion, parsed.roomSchemaVersion)
        assertEquals(original.counts, parsed.counts)
        assertFalse(parsed.tdlibSessionIncluded)
        assertEquals(2, parsed.files.size)
    }

    @Test
    fun manifestValidation_acceptsOlderRoomSchemaVersion() {
        val json = BackupArchiveFormat.serializeManifest(sampleManifest(roomSchemaVersion = 1))
        val result = BackupArchiveFormat.parseAndValidateManifest(json, supportedMaxSchemaVersion = 2)
        assertTrue(result is BackupValidationResult.Valid)
        assertEquals(1, (result as BackupValidationResult.Valid).manifest.roomSchemaVersion)
    }

    @Test
    fun manifestValidation_rejectsFutureSchemaVersion() {
        val json = BackupArchiveFormat.serializeManifest(sampleManifest(roomSchemaVersion = 9))
        val result = BackupArchiveFormat.parseAndValidateManifest(json, supportedMaxSchemaVersion = 2)
        assertTrue(result is BackupValidationResult.Invalid)
    }

    @Test
    fun manifestValidation_rejectsWrongPackageOrFormatVersion() {
        val wrongPkg = BackupArchiveFormat.serializeManifest(sampleManifest(appPackage = "com.example.other"))
        assertTrue(BackupArchiveFormat.parseAndValidateManifest(wrongPkg, 2) is BackupValidationResult.Invalid)

        val wrongFmt = BackupArchiveFormat.serializeManifest(sampleManifest(formatVersion = 99))
        assertTrue(BackupArchiveFormat.parseAndValidateManifest(wrongFmt, 2) is BackupValidationResult.Invalid)
    }

    @Test
    fun manifestValidation_rejectsMissingDbEntryOrBadChecksum() {
        val noDb = BackupArchiveFormat.serializeManifest(
            sampleManifest(
                files = listOf(
                    BackupFileEntry(
                        path = BackupArchiveFormat.SETTINGS_ENTRY,
                        sha256 = "0".repeat(64),
                        sizeBytes = 5L
                    )
                )
            )
        )
        assertTrue(BackupArchiveFormat.parseAndValidateManifest(noDb, 2) is BackupValidationResult.Invalid)

        val badSha = BackupArchiveFormat.serializeManifest(
            sampleManifest(
                files = listOf(
                    BackupFileEntry(
                        path = BackupArchiveFormat.DATABASE_ENTRY,
                        sha256 = "not-a-valid-sha256",
                        sizeBytes = 10L
                    )
                )
            )
        )
        assertTrue(BackupArchiveFormat.parseAndValidateManifest(badSha, 2) is BackupValidationResult.Invalid)
    }

    @Test
    fun verifyFileEntry_detectsTamperedBytesAndSizeMismatch() {
        val bytes = "telegram-backup-db-payload".toByteArray(Charsets.UTF_8)
        val entry = BackupFileEntry(
            path = BackupArchiveFormat.DATABASE_ENTRY,
            sha256 = BackupArchiveFormat.sha256Hex(bytes),
            sizeBytes = bytes.size.toLong()
        )
        assertTrue(BackupArchiveFormat.verifyFileEntry(entry, bytes))
        assertFalse(BackupArchiveFormat.verifyFileEntry(entry, "telegram-backup-db-payloaX".toByteArray(Charsets.UTF_8)))
        assertFalse(BackupArchiveFormat.verifyFileEntry(entry, bytes + 0x01))
    }

    @Test
    fun isSafeEntryPath_allowsOnlyWhitelistedEntriesAndBlocksZipSlip() {
        assertTrue(BackupArchiveFormat.isSafeEntryPath(BackupArchiveFormat.MANIFEST_ENTRY))
        assertTrue(BackupArchiveFormat.isSafeEntryPath(BackupArchiveFormat.DATABASE_ENTRY))
        assertTrue(BackupArchiveFormat.isSafeEntryPath(BackupArchiveFormat.SETTINGS_ENTRY))

        assertFalse(BackupArchiveFormat.isSafeEntryPath(""))
        assertFalse(BackupArchiveFormat.isSafeEntryPath("../database/telegram_backup.db"))
        assertFalse(BackupArchiveFormat.isSafeEntryPath("/database/telegram_backup.db"))
        assertFalse(BackupArchiveFormat.isSafeEntryPath("database\\telegram_backup.db"))
        assertFalse(BackupArchiveFormat.isSafeEntryPath("tdlib/td.binlog"))
        assertFalse(BackupArchiveFormat.isSafeEntryPath("secrets.json"))
    }

    @Test
    fun decideMergeAction_neverDowngradesUploadedAndPromotesLocalWhenIncomingUploaded() {
        assertEquals(RestoreMergeAction.INSERT_NEW, BackupArchiveFormat.decideMergeAction(null, "PENDING"))
        assertEquals(RestoreMergeAction.KEEP_LOCAL, BackupArchiveFormat.decideMergeAction("UPLOADED", "PENDING"))
        assertEquals(RestoreMergeAction.KEEP_LOCAL, BackupArchiveFormat.decideMergeAction("UPLOADED", "FAILED"))
        assertEquals(RestoreMergeAction.PROMOTE_TO_UPLOADED, BackupArchiveFormat.decideMergeAction("PENDING", "UPLOADED"))
        assertEquals(RestoreMergeAction.PROMOTE_TO_UPLOADED, BackupArchiveFormat.decideMergeAction("FAILED", "UPLOADED"))
        assertEquals(RestoreMergeAction.KEEP_LOCAL, BackupArchiveFormat.decideMergeAction("PENDING", "FAILED"))
    }

    @Test
    fun normalizeRestoredStatus_convertsUploadingToPending() {
        assertEquals("UPLOADED", BackupArchiveFormat.normalizeRestoredStatus("UPLOADED"))
        assertEquals("RETRY", BackupArchiveFormat.normalizeRestoredStatus("RETRY"))
        assertEquals("FAILED", BackupArchiveFormat.normalizeRestoredStatus("FAILED"))
        assertEquals("SKIPPED", BackupArchiveFormat.normalizeRestoredStatus("SKIPPED"))
        assertEquals("PENDING", BackupArchiveFormat.normalizeRestoredStatus("UPLOADING"))
        assertEquals("PENDING", BackupArchiveFormat.normalizeRestoredStatus("UNKNOWN"))
    }

    @Test
    fun settingsRoundTrip_preservesOnlySafeNonSecretFields() {
        val payload = SafeBackupSettingsPayload(
            networkMode = "WIFI_AND_MOBILE",
            isPaused = true,
            lastScanAtMillis = 1700001234000L,
            lastScanFoundCount = 120,
            lastScanNewCount = 14,
            floodWaitUntilMillis = 1700001299000L
        )
        val json = BackupArchiveFormat.serializeSettings(payload)
        assertFalse(json.contains("password", ignoreCase = true))
        assertFalse(json.contains("apiHash", ignoreCase = true))
        assertFalse(json.contains("token", ignoreCase = true))
        assertFalse(json.contains("keystore", ignoreCase = true))

        val parsed = BackupArchiveFormat.parseSettings(json)
        assertNotNull(parsed)
        assertEquals(payload, parsed)
    }
}
