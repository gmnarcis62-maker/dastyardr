package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class DiagnosticType {
    LAB_RESULT,
    RADIOLOGY_IMAGE,
    PATHOLOGY,
    ECG,
    OTHER
}

@Entity(
    tableName = "diagnostic_items",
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
data class DiagnosticItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "patient_id") val patientId: Long,
    @ColumnInfo(name = "type") val type: DiagnosticType,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "summary_text") val summaryText: String = "",
    @ColumnInfo(name = "local_file_path") val localFilePath: String? = null,
    @ColumnInfo(name = "date_jalali") val dateJalali: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
)
