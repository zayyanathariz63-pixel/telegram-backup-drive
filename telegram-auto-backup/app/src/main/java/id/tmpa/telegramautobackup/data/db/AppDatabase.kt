package id.tmpa.telegramautobackup.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [UploadQueueEntity::class],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun uploadQueueDao(): UploadQueueDao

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

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "telegram_backup.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
