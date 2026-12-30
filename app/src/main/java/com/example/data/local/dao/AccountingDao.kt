package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.data.local.entity.AccountingEntryEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountingDao {
    @Query("SELECT * FROM accounting_entries ORDER BY date_jalali DESC, created_at DESC")
    fun observeAll(): Flow<List<AccountingEntryEntity>>

    @Query("SELECT COALESCE(SUM(amount_toman), 0) FROM accounting_entries WHERE type = 'INCOME' AND date_jalali = :dateJalali")
    fun observeIncomeForDate(dateJalali: String): Flow<Long>

    @Query("SELECT COALESCE(SUM(amount_toman), 0) FROM accounting_entries WHERE type = 'EXPENSE' AND date_jalali = :dateJalali")
    fun observeExpenseForDate(dateJalali: String): Flow<Long>

    @Query("SELECT COUNT(*) FROM accounting_entries")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: AccountingEntryEntity): Long

    @Delete
    suspend fun delete(entry: AccountingEntryEntity)
}
