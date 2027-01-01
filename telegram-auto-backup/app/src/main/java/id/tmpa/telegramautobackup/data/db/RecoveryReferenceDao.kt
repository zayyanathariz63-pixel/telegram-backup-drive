package id.tmpa.telegramautobackup.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class RecoveryReferenceCounts(
    val total: Int = 0,
    val verified: Int = 0,
    val needsReview: Int = 0,
    val ambiguous: Int = 0,
    val uncertainSource: Int = 0,
    val possibleDuplicates: Int = 0
)

@Dao
interface RecoveryReferenceDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringDuplicates(items: List<RecoveryReferenceEntity>): List<Long>

    @Query("SELECT * FROM imported_recovery_references ORDER BY importedAtMillis DESC, id ASC")
    suspend fun getAll(): List<RecoveryReferenceEntity>

    @Query(
        """
        SELECT
            COUNT(*) AS total,
            COALESCE(SUM(CASE WHEN reviewStatus = 'VERIFIED_REFERENCE' OR reviewStatus = 'MATCHED_UPLOADED' THEN 1 ELSE 0 END), 0) AS verified,
            COALESCE(SUM(CASE WHEN reviewStatus = 'NEEDS_REVIEW' THEN 1 ELSE 0 END), 0) AS needsReview,
            COALESCE(SUM(CASE WHEN reviewStatus = 'AMBIGUOUS' THEN 1 ELSE 0 END), 0) AS ambiguous,
            COALESCE(SUM(CASE WHEN sourceList = 'uncertain' THEN 1 ELSE 0 END), 0) AS uncertainSource,
            COALESCE(SUM(CASE WHEN isPossibleDuplicate = 1 THEN 1 ELSE 0 END), 0) AS possibleDuplicates
        FROM imported_recovery_references
        """
    )
    fun observeCounts(): Flow<RecoveryReferenceCounts>

    @Query("SELECT * FROM imported_recovery_references ORDER BY updatedAtMillis DESC LIMIT :limit")
    fun observeRecent(limit: Int = 20): Flow<List<RecoveryReferenceEntity>>
}
