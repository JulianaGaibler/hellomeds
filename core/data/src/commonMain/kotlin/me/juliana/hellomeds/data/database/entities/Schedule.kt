// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import me.juliana.hellomeds.data.model.enums.FrequencyType
import me.juliana.hellomeds.data.util.currentTimeMillis
import me.juliana.hellomeds.data.util.startOfDayMillis

@Entity(
    tableName = "schedules",
    foreignKeys = [
        ForeignKey(
            entity = Medication::class,
            parentColumns = ["id"],
            childColumns = ["medicationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("medicationId"),
        Index(value = ["isArchived", "endDate"]),
    ],
)
data class Schedule(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val medicationId: Int,
    val dose: Double,
    val startDate: Long,
    val endDate: Long? = null,
    val timeOfDay: String,
    val frequencyType: FrequencyType,
    val frequencyValue: Int,
    val daysOfWeek: String? = null,
    val isArchived: Boolean = false,
    val originTimeZone: String? = null, // IANA timezone ID captured at creation (e.g., "America/New_York")
    val createdAt: Long = currentTimeMillis(),
    /** First dose date of the current definition. Null means no earlier definition exists. */
    val fromDate: LocalDate? = null,
    /**
     * Unlogged doses before this local date and time are never auto-recorded, and are hidden
     * once they are a day old. Raised when history is cleared, ignored or imported.
     */
    val floor: LocalDateTime? = null,
    /** Doses of the current definition before this local date and time are never auto-recorded. */
    val autoFrom: LocalDateTime? = null,
    /** Set when the user deletes the schedule. The row stays for the doses of past days. */
    val deletedAt: Long? = null,
    /** Dose dates before this were derived by the upgrade and also match records by time. */
    val legacyUntil: LocalDate? = null,
) {
    /**
     * Returns true if the schedule is effectively archived.
     * This includes both manually archived schedules (isArchived = true)
     * and schedules with an end date in the past (date-archived).
     */
    fun isEffectivelyArchived(): Boolean {
        return isArchived || isDateArchived()
    }

    /**
     * Returns true if the schedule has an end date that is in the past (before today).
     */
    fun isDateArchived(): Boolean {
        return endDate != null && endDate < startOfDayMillis()
    }

    /**
     * Returns true if this schedule was manually archived (isArchived flag set).
     */
    fun isManuallyArchived(): Boolean {
        return isArchived
    }

    /** The zone `startDate` and `endDate` were stored in as local midnight. */
    fun dateZone(fallback: TimeZone = TimeZone.currentSystemDefault()): TimeZone =
        originTimeZone?.let { runCatching { TimeZone.of(it) }.getOrNull() } ?: fallback

    /** True when changing from [old] to this changes what some day expects. */
    fun definitionDiffersFrom(old: Schedule): Boolean = timingDiffersFrom(old) ||
        dose != old.dose ||
        isArchived != old.isArchived

    /**
     * True when changing from [old] to this alters which past instants this schedule
     * projects to. An end-date change counts: extending a past end date makes days the
     * user was never reminded about look like unlogged doses.
     */
    fun timingDiffersFrom(old: Schedule): Boolean = timeOfDay != old.timeOfDay ||
        frequencyType != old.frequencyType ||
        frequencyValue != old.frequencyValue ||
        daysOfWeek != old.daysOfWeek ||
        startDate != old.startDate ||
        endDate != old.endDate ||
        originTimeZone != old.originTimeZone
}
