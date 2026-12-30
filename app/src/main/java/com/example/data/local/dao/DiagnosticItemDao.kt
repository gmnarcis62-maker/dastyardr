package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.data.local.entity.DiagnosticItemEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DiagnosticItemDao {
    @Query("SELECT * FROM diagnostic_items WHERE patient_id = :patientId ORDER BY created_at DESC")
    fun observeForPatient(patientId: Long): Flow<List<DiagnosticItemEntity>>

    @Query("SELECT COUNT(*) FROM diagnostic_items")
    fun observeCount(): Flow<Int>

    @Query("SELECT * FROM diagnostic_items ORDER BY date_jalali DESC, created_at DESC")
    fun observeAll(): Flow<List<DiagnosticItemEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: DiagnosticItemEntity): Long

    @Delete
    suspend fun delete(item: DiagnosticItemEntity)
}
