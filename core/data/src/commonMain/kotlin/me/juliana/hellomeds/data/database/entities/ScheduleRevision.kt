// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import me.juliana.hellomeds.data.model.enums.CycleType
import me.juliana.hellomeds.data.model.enums.FrequencyType
import me.juliana.hellomeds.data.model.enums.TimeZoneMode

/**
 * A superseded definition of a schedule, which still describes the dose dates in
 * `[fromDate, untilDate)`. It carries the medication's cycle and zone settings of that time.
 */
@Entity(
    tableName = "schedule_revisions",
    foreignKeys = [
        ForeignKey(
            entity = Schedule::class,
            parentColumns = ["id"],
            childColumns = ["scheduleId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("scheduleId")],
)
data class ScheduleRevision(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val scheduleId: Int,
    val fromDate: LocalDate,
    val untilDate: LocalDate,
    val dose: Double,
    val startDate: Long,
    val endDate: Long?,
    val timeOfDay: String,
    val frequencyType: FrequencyType,
    val frequencyValue: Int,
    val daysOfWeek: String?,
    val isArchived: Boolean,
    val originTimeZone: String?,
    val autoFrom: LocalDateTime?,
    val cycleType: CycleType,
    val cycleDaysActive: Int?,
    val cycleDaysBreak: Int?,
    val cycleHasPlacebos: Boolean,
    val cycleStartDate: LocalDate?,
    val timeZoneMode: TimeZoneMode,
    val anchorTimeZone: String?,
) {
    fun toSchedule(current: Schedule): Schedule = current.copy(
        dose = dose,
        startDate = startDate,
        endDate = endDate,
        timeOfDay = timeOfDay,
        frequencyType = frequencyType,
        frequencyValue = frequencyValue,
        daysOfWeek = daysOfWeek,
        isArchived = isArchived,
        originTimeZone = originTimeZone,
        fromDate = fromDate,
        autoFrom = autoFrom,
    )

    fun applyTo(medication: Medication): Medication = medication.copy(
        cycleType = cycleType,
        cycleDaysActive = cycleDaysActive,
        cycleDaysBreak = cycleDaysBreak,
        cycleHasPlacebos = cycleHasPlacebos,
        cycleStartDate = cycleStartDate,
        timeZoneMode = timeZoneMode,
        anchorTimeZone = anchorTimeZone,
    )

    companion object {
        fun of(schedule: Schedule, medication: Medication, fromDate: LocalDate, untilDate: LocalDate) =
            ScheduleRevision(
                scheduleId = schedule.id,
                fromDate = fromDate,
                untilDate = untilDate,
                dose = schedule.dose,
                startDate = schedule.startDate,
                endDate = schedule.endDate,
                timeOfDay = schedule.timeOfDay,
                frequencyType = schedule.frequencyType,
                frequencyValue = schedule.frequencyValue,
                daysOfWeek = schedule.daysOfWeek,
                isArchived = schedule.isArchived,
                originTimeZone = schedule.originTimeZone,
                autoFrom = schedule.autoFrom,
                cycleType = medication.cycleType,
                cycleDaysActive = medication.cycleDaysActive,
                cycleDaysBreak = medication.cycleDaysBreak,
                cycleHasPlacebos = medication.cycleHasPlacebos,
                cycleStartDate = medication.cycleStartDate,
                timeZoneMode = medication.timeZoneMode,
                anchorTimeZone = medication.anchorTimeZone,
            )
    }
}
