package id.tmpa.telegramautobackup.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        UploadQueueEntity::class,
        RecoveryReferenceEntity::class
    ],
    version = 4,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun uploadQueueDao(): UploadQueueDao
    abstract fun recoveryReferenceDao(): RecoveryReferenceDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        /**
         * Migrasi non-destruktif v1 -> v2:
         * mempertahankan seluruh record antrean (termasuk 1.700+ item UPLOADED),
         * hanya menambahkan kolom metadata retry/error dan indeks performa.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN errorCategory TEXT")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN nextRetryAtMillis INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN lastAttemptAtMillis INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_upload_queue_nextRetryAtMillis ON upload_queue (nextRetryAtMillis)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_upload_queue_status_nextRetryAtMillis_dateAddedSeconds " +
                        "ON upload_queue (status, nextRetryAtMillis, dateAddedSeconds)"
                )
            }
        }

        /**
         * Migrasi non-destruktif v2 -> v3:
         * menambahkan tabel imported_recovery_references untuk menyimpan referensi JSON
         * ("files" dan "uncertain") tanpa mengubah/menghapus upload_queue atau status UPLOADED.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `imported_recovery_references` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `referenceKey` TEXT NOT NULL,
                        `fileName` TEXT NOT NULL,
                        `fileSizeBytes` INTEGER,
                        `estimatedSizeBytes` INTEGER,
                        `isSizeEstimated` INTEGER NOT NULL,
                        `displayedSize` TEXT,
                        `uploadDate` TEXT,
                        `screenshot` INTEGER,
                        `row` INTEGER,
                        `reason` TEXT,
                        `sourceList` TEXT NOT NULL,
                        `reviewStatus` TEXT NOT NULL,
                        `isTruncatedName` INTEGER NOT NULL,
                        `isPossibleDuplicate` INTEGER NOT NULL,
                        `matchedDedupKey` TEXT,
                        `importedAtMillis` INTEGER NOT NULL,
                        `updatedAtMillis` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_imported_recovery_references_referenceKey` " +
                        "ON `imported_recovery_references` (`referenceKey`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_imported_recovery_references_fileName` " +
                        "ON `imported_recovery_references` (`fileName`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_imported_recovery_references_reviewStatus` " +
                        "ON `imported_recovery_references` (`reviewStatus`)"
                )
            }
        }

        /**
         * Migrasi non-destruktif v3 -> v4:
         * menambahkan metadata file universal (fileExtension, sourceType, lastModifiedSeconds)
         * tanpa menghapus atau mengubah baris upload_queue maupun status UPLOADED.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN fileExtension TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN sourceType TEXT NOT NULL DEFAULT 'MEDIA_STORE'")
                db.execSQL("ALTER TABLE upload_queue ADD COLUMN lastModifiedSeconds INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "telegram_backup.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
