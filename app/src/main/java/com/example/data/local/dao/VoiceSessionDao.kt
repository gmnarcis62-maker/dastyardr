package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.data.local.entity.VoiceSessionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface VoiceSessionDao {
    @Query("SELECT * FROM voice_sessions ORDER BY created_at DESC")
    fun observeAll(): Flow<List<VoiceSessionEntity>>

    @Query("SELECT COUNT(*) FROM voice_sessions")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(session: VoiceSessionEntity): Long

    @Update
    suspend fun update(session: VoiceSessionEntity)

    @Delete
    suspend fun delete(session: VoiceSessionEntity)
}
