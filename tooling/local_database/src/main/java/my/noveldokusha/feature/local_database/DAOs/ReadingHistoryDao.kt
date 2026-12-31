package my.noveldokusha.feature.local_database.DAOs

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import my.noveldokusha.feature.local_database.tables.ReadingHistory

@Dao
interface ReadingHistoryDao {

    @Upsert
    suspend fun upsert(history: ReadingHistory)

    @Upsert
    suspend fun upsert(histories: List<ReadingHistory>)

    @Query("SELECT * FROM ReadingHistory ORDER BY lastReadEpochTimeMilli DESC")
    fun getAllFlow(): Flow<List<ReadingHistory>>

    @Query("SELECT * FROM ReadingHistory LIMIT :limit OFFSET :offset")
    suspend fun getChunk(limit: Int, offset: Int): List<ReadingHistory>

    @Query("UPDATE OR IGNORE ReadingHistory SET bookUrl = :newUrl WHERE bookUrl = :oldUrl")
    suspend fun updateBookUrlIgnoreConflicts(oldUrl: String, newUrl: String)

    @Query("DELETE FROM ReadingHistory WHERE bookUrl = :bookUrl")
    suspend fun delete(bookUrl: String)

    @Query("DELETE FROM ReadingHistory")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM ReadingHistory")
    suspend fun count(): Int
}
