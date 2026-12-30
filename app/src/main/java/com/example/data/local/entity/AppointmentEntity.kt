package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class AppointmentStatus {
    SCHEDULED,
    CHECKED_IN,
    COMPLETED,
    CANCELLED,
    NO_SHOW
}

@Entity(
    tableName = "appointments",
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
        Index(value = ["status"])
    ]
)
data class AppointmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "patient_id") val patientId: Long? = null,
    @ColumnInfo(name = "patient_name_snapshot") val patientNameSnapshot: String,
    @ColumnInfo(name = "date_jalali") val dateJalali: String,
    @ColumnInfo(name = "time_slot") val timeSlot: String,
    @ColumnInfo(name = "duration_minutes") val durationMinutes: Int = 20,
    @ColumnInfo(name = "reason") val reason: String = "",
    @ColumnInfo(name = "status") val status: AppointmentStatus = AppointmentStatus.SCHEDULED,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
)
