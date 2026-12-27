// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.datetime.LocalDate
import me.juliana.hellomeds.data.util.currentTimeMillis

/**
 * Records past medication actions (taken, skipped, and their auto-resolved variants).
 * Future events are never stored. ScheduleProjector projects them on the fly.
 */
@Entity(
    tableName = "medication_history",
    foreignKeys = [
        ForeignKey(
            entity = Medication::class,
            parentColumns = ["id"],
            childColumns = ["medicationId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = Schedule::class,
            parentColumns = ["id"],
            childColumns = ["scheduleId"],
            onDelete = ForeignKey.SET_NULL, // History survives schedule deletion
        ),
    ],
    indices = [
        Index("medicationId"),
        Index("scheduleId"),
        Index("scheduledTime"),
        // One record per dose occurrence. As-needed rows have no schedule or date, and SQLite
        // treats NULL values in unique indexes as distinct.
        Index(
            value = ["medicationId", "scheduleId", "doseDate"],
            unique = true,
            name = "index_medication_history_dedup",
        ),
    ],
)
data class MedicationHistory(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val medicationId: Int,
    val scheduleId: Int? = null,
    val scheduledTime: Long?, // When was this scheduled? null for as-needed doses
    val takenTime: Long? = null, // When was it actually taken? null for skipped
    val scheduledDose: Double,
    val actualDose: Double? = null,
    val status: String, // TAKEN, SKIPPED, AUTO_SKIPPED, AUTO_TAKEN, UNLOGGED
    val notes: String? = null,
    val createdAt: Long = currentTimeMillis(),
    /**
     * The date of the scheduled occurrence in its definition's zone. Together with [scheduleId]
     * it identifies the dose. Null for as-needed doses and for extra rows that lost their slot.
     */
    val doseDate: LocalDate? = null,
    /** Consumption already included in the latest stock count. */
    @ColumnInfo(defaultValue = "0")
    val covered: Double = 0.0,
    /** Recorded by the app for a time the latest count includes, so undoing it changes nothing. */
    @ColumnInfo(defaultValue = "0")
    val exempt: Boolean = false,
) {
    companion object {
        const val STATUS_TAKEN = "TAKEN"
        const val STATUS_SKIPPED = "SKIPPED"
        const val STATUS_AUTO_SKIPPED = "AUTO_SKIPPED"
        const val STATUS_AUTO_TAKEN = "AUTO_TAKEN"

        /** The user undid the dose. It shows as not logged and is never auto-recorded. */
        const val STATUS_UNLOGGED = "UNLOGGED"
    }
}
