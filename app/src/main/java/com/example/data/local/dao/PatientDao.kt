package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.data.local.entity.PatientEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PatientDao {
    @Query("SELECT * FROM patients ORDER BY updated_at DESC")
    fun observeAll(): Flow<List<PatientEntity>>

    @Query("SELECT COUNT(*) FROM patients")
    fun observeCount(): Flow<Int>

    @Query("SELECT * FROM patients WHERE id = :id LIMIT 1")
    fun observeById(id: Long): Flow<PatientEntity?>

    @Query("SELECT * FROM patients WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): PatientEntity?

    @Query("SELECT * FROM patients WHERE national_id = :nationalId AND id != :excludeId LIMIT 1")
    suspend fun findDuplicateByNationalId(nationalId: String, excludeId: Long = 0L): PatientEntity?

    @Query("SELECT * FROM patients WHERE file_code = :fileCode AND id != :excludeId LIMIT 1")
    suspend fun findDuplicateByFileCode(fileCode: String, excludeId: Long = 0L): PatientEntity?

    @Query(
        "SELECT * FROM patients " +
            "WHERE full_name = :fullName AND phone_number = :phoneNumber AND id != :excludeId LIMIT 1"
    )
    suspend fun findDuplicateByNameAndPhone(
        fullName: String,
        phoneNumber: String,
        excludeId: Long = 0L
    ): PatientEntity?

    @Query("SELECT COALESCE(MAX(id), 0) FROM patients")
    suspend fun getMaxId(): Long

    @Query(
        "SELECT * FROM patients " +
            "WHERE full_name LIKE '%' || :query || '%' " +
            "OR file_code LIKE '%' || :query || '%' " +
            "OR national_id LIKE '%' || :query || '%' " +
            "OR phone_number LIKE '%' || :query || '%' " +
            "ORDER BY updated_at DESC"
    )
    fun search(query: String): Flow<List<PatientEntity>>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(patient: PatientEntity): Long

    @Update
    suspend fun update(patient: PatientEntity)

    @Delete
    suspend fun delete(patient: PatientEntity)
}
