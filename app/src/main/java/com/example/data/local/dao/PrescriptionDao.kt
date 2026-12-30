package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.data.local.entity.PrescriptionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PrescriptionDao {
    @Query("SELECT * FROM prescriptions WHERE patient_id = :patientId ORDER BY created_at DESC")
    fun observeForPatient(patientId: Long): Flow<List<PrescriptionEntity>>

    @Query("SELECT COUNT(*) FROM prescriptions")
    fun observeCount(): Flow<Int>

    @Query("SELECT * FROM prescriptions ORDER BY date_jalali DESC, created_at DESC")
    fun observeAll(): Flow<List<PrescriptionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(prescription: PrescriptionEntity): Long

    @Update
    suspend fun update(prescription: PrescriptionEntity)

    @Delete
    suspend fun delete(prescription: PrescriptionEntity)
}
