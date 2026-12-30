package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.data.local.entity.MedicalRecordEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface MedicalRecordDao {
    @Query("SELECT * FROM medical_records ORDER BY visit_timestamp DESC")
    fun observeAll(): Flow<List<MedicalRecordEntity>>

    @Query("SELECT * FROM medical_records WHERE patient_id = :patientId ORDER BY visit_date_jalali DESC, visit_timestamp DESC")
    fun observeForPatient(patientId: Long): Flow<List<MedicalRecordEntity>>

    @Query("SELECT * FROM medical_records WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): MedicalRecordEntity?

    @Query("SELECT * FROM medical_records WHERE source_voice_session_id = :sessionId LIMIT 1")
    suspend fun findBySourceVoiceSessionId(sessionId: Long): MedicalRecordEntity?

    @Query("SELECT COUNT(*) FROM medical_records")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM medical_records WHERE patient_id = :patientId")
    fun observeCountForPatient(patientId: Long): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: MedicalRecordEntity): Long

    @Update
    suspend fun update(record: MedicalRecordEntity)

    @Delete
    suspend fun delete(record: MedicalRecordEntity)
}
