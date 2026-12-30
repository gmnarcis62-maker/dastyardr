package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class AccountingType {
    INCOME,
    EXPENSE
}

@Entity(
    tableName = "accounting_entries",
    foreignKeys = [
        ForeignKey(
            entity = PatientEntity::class,
            parentColumns = ["id"],
            childColumns = ["patient_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["patient_id"]),
        Index(value = ["date_jalali"]),
        Index(value = ["type"])
    ]
)
data class AccountingEntryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "patient_id") val patientId: Long? = null,
    @ColumnInfo(name = "type") val type: AccountingType,
    @ColumnInfo(name = "category") val category: String,
    @ColumnInfo(name = "amount_toman") val amountToman: Long,
    @ColumnInfo(name = "payment_method") val paymentMethod: String = "",
    @ColumnInfo(name = "description") val description: String = "",
    @ColumnInfo(name = "date_jalali") val dateJalali: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
)
