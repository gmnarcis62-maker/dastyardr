package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "prescriptions",
    foreignKeys = [
        ForeignKey(
            entity = PatientEntity::class,
            parentColumns = ["id"],
            childColumns = ["patient_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["patient_id"]),
        Index(value = ["date_jalali"])
    ]
)
data class PrescriptionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "patient_id") val patientId: Long,
    @ColumnInfo(name = "medical_record_id") val medicalRecordId: Long? = null,
    @ColumnInfo(name = "date_jalali") val dateJalali: String,
    @ColumnInfo(name = "medications_json") val medicationsJson: String = "[]",
    @ColumnInfo(name = "instructions") val instructions: String = "",
    @ColumnInfo(name = "refill_notes") val refillNotes: String = "",
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
)
