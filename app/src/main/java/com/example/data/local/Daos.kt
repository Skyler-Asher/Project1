package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TimerPresetDao {
    @Query("SELECT * FROM timer_presets ORDER BY lastUsedEpochMs DESC, id DESC")
    fun observeAll(): Flow<List<TimerPresetEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(preset: TimerPresetEntity): Long

    @Query("UPDATE timer_presets SET lastUsedEpochMs = :timestamp WHERE id = :id")
    suspend fun touchLastUsed(id: Long, timestamp: Long = System.currentTimeMillis())

    @Query("DELETE FROM timer_presets WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface SessionHistoryDao {
    @Query("SELECT * FROM session_history ORDER BY finishedAtEpochMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<SessionHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: SessionHistoryEntity): Long

    @Query("DELETE FROM session_history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM session_history")
    suspend fun clearAll()
}

@Dao
interface ActiveTimerStateDao {
    @Query("SELECT * FROM active_timer_state WHERE id = 1")
    fun observeState(): Flow<ActiveTimerStateEntity?>

    @Query("SELECT * FROM active_timer_state WHERE id = 1")
    suspend fun getState(): ActiveTimerStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveState(state: ActiveTimerStateEntity)

    @Query("DELETE FROM active_timer_state")
    suspend fun clear()
}
