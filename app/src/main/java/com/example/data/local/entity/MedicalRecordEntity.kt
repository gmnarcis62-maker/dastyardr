package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "medical_records",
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
        Index(value = ["visit_date_jalali"])
    ]
)
data class MedicalRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "patient_id") val patientId: Long,
    @ColumnInfo(name = "visit_date_jalali") val visitDateJalali: String,
    @ColumnInfo(name = "visit_timestamp") val visitTimestamp: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "chief_complaint") val chiefComplaint: String,
    @ColumnInfo(name = "history_notes") val historyNotes: String = "",
    @ColumnInfo(name = "physical_exam") val physicalExam: String = "",
    @ColumnInfo(name = "diagnosis") val diagnosis: String = "",
    @ColumnInfo(name = "treatment_plan") val treatmentPlan: String = "",
    @ColumnInfo(name = "vitals_summary") val vitalsSummary: String = "",
    @ColumnInfo(name = "source_voice_session_id") val sourceVoiceSessionId: Long? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
)
