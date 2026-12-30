package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class BiologicalSex {
    MALE,
    FEMALE,
    UNSPECIFIED
}

@Entity(
    tableName = "patients",
    indices = [
        Index(value = ["file_code"], unique = true),
        Index(value = ["national_id"]),
        Index(value = ["phone_number"]),
        Index(value = ["full_name"])
    ]
)
data class PatientEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "file_code") val fileCode: String,
    @ColumnInfo(name = "full_name") val fullName: String,
    @ColumnInfo(name = "national_id") val nationalId: String = "",
    @ColumnInfo(name = "phone_number") val phoneNumber: String = "",
    @ColumnInfo(name = "birth_date_jalali") val birthDateJalali: String = "",
    @ColumnInfo(name = "sex") val sex: BiologicalSex = BiologicalSex.UNSPECIFIED,
    @ColumnInfo(name = "address") val address: String = "",
    @ColumnInfo(name = "blood_type") val bloodType: String = "",
    @ColumnInfo(name = "allergies") val allergies: String = "",
    @ColumnInfo(name = "chronic_conditions") val chronicConditions: String = "",
    @ColumnInfo(name = "emergency_contact") val emergencyContact: String = "",
    @ColumnInfo(name = "notes") val notes: String = "",
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis()
)
