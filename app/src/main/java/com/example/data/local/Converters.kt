package com.example.data.local

import androidx.room.TypeConverter
import com.example.data.local.entity.AccountingType
import com.example.data.local.entity.AppointmentStatus
import com.example.data.local.entity.BiologicalSex
import com.example.data.local.entity.DiagnosticType
import com.example.data.local.entity.VoiceSessionMode
import com.example.data.local.entity.VoiceSessionStatus

class Converters {
    @TypeConverter fun fromBiologicalSex(value: BiologicalSex): String = value.name
    @TypeConverter fun toBiologicalSex(value: String): BiologicalSex =
        runCatching { BiologicalSex.valueOf(value) }.getOrDefault(BiologicalSex.UNSPECIFIED)

    @TypeConverter fun fromAppointmentStatus(value: AppointmentStatus): String = value.name
    @TypeConverter fun toAppointmentStatus(value: String): AppointmentStatus =
        runCatching { AppointmentStatus.valueOf(value) }.getOrDefault(AppointmentStatus.SCHEDULED)

    @TypeConverter fun fromDiagnosticType(value: DiagnosticType): String = value.name
    @TypeConverter fun toDiagnosticType(value: String): DiagnosticType =
        runCatching { DiagnosticType.valueOf(value) }.getOrDefault(DiagnosticType.OTHER)

    @TypeConverter fun fromAccountingType(value: AccountingType): String = value.name
    @TypeConverter fun toAccountingType(value: String): AccountingType =
        runCatching { AccountingType.valueOf(value) }.getOrDefault(AccountingType.INCOME)

    @TypeConverter fun fromVoiceSessionMode(value: VoiceSessionMode): String = value.name
    @TypeConverter fun toVoiceSessionMode(value: String): VoiceSessionMode =
        runCatching { VoiceSessionMode.valueOf(value) }.getOrDefault(VoiceSessionMode.FREE_DICTATION)

    @TypeConverter fun fromVoiceSessionStatus(value: VoiceSessionStatus): String = value.name
    @TypeConverter fun toVoiceSessionStatus(value: String): VoiceSessionStatus =
        runCatching { VoiceSessionStatus.valueOf(value) }.getOrDefault(VoiceSessionStatus.DRAFT)
}
