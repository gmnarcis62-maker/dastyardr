package com.example.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class VoiceSessionMode {
    FREE_DICTATION,
    VOICE_COMMAND,
    ASSISTANT_QUERY
}

enum class VoiceSessionStatus {
    DRAFT,
    TRANSCRIBED,
    ATTACHED_TO_RECORD,
    FAILED
}

@Entity(
    tableName = "voice_sessions",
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
        Index(value = ["date_jalali"])
    ]
)
data class VoiceSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "patient_id") val patientId: Long? = null,
    @ColumnInfo(name = "engine_type") val engineType: String,
    @ColumnInfo(name = "mode") val mode: VoiceSessionMode,
    @ColumnInfo(name = "transcript_text") val transcriptText: String = "",
    @ColumnInfo(name = "local_audio_path") val localAudioPath: String? = null,
    @ColumnInfo(name = "duration_ms") val durationMs: Long = 0L,
    @ColumnInfo(name = "status") val status: VoiceSessionStatus = VoiceSessionStatus.DRAFT,
    @ColumnInfo(name = "external_processing_consented") val externalProcessingConsented: Boolean = false,
    @ColumnInfo(name = "date_jalali") val dateJalali: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis()
)
