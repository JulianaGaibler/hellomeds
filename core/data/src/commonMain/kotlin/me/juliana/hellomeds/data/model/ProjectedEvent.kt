// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.model

import kotlinx.datetime.LocalDate
import me.juliana.hellomeds.data.database.entities.MedicationHistory

/**
 * An in-memory projected medication event generated from schedule definitions.
 * Never persisted to the database. Combined with MedicationHistory records
 * to determine completion status.
 */
data class ProjectedEvent(
    val scheduleId: Int,
    val medicationId: Int,
    val scheduledTime: Long,
    val dose: Double,
    /** Non-null when the user has already acted on this event (taken/skipped). */
    val historyRecord: MedicationHistory? = null,
    /** True when this event falls on a break day with placebo pills in a cyclic schedule. */
    val isPlacebo: Boolean = false,
    /** The date of the occurrence in its definition's zone. Null for as-needed and extra doses. */
    val doseDate: LocalDate? = null,
    /** True when an undone dose is too old to remind about. */
    val isExpired: Boolean = false,
) {
    /** True when this event corresponds to a real Schedule row (not a PRN dummy). */
    val isScheduled: Boolean get() = scheduleId != 0

    /** True when the user has not yet acted on this event. */
    val isPending: Boolean get() = historyRecord == null || (isUndone && !isExpired)

    /** True when the user undid the dose and has not logged it since. */
    private val isUndone: Boolean get() = historyRecord?.status == MedicationHistory.STATUS_UNLOGGED

    /** True for an undone dose that only shows on its day as not logged. */
    val isNotLogged: Boolean get() = isUndone && isExpired

    /** True when the event was taken, by the user or automatically. */
    val isTaken: Boolean
        get() = historyRecord?.status == MedicationHistory.STATUS_TAKEN ||
            historyRecord?.status == MedicationHistory.STATUS_AUTO_TAKEN

    /** True when the user confirmed the event was taken. */
    val isConfirmedTaken: Boolean
        get() = historyRecord?.status == MedicationHistory.STATUS_TAKEN

    /** True when the event was skipped (manually or auto). */
    val isSkipped: Boolean
        get() = historyRecord?.status == MedicationHistory.STATUS_SKIPPED ||
            historyRecord?.status == MedicationHistory.STATUS_AUTO_SKIPPED

    /** True when the app, not the user, resolved this event. */
    val isAutoResolved: Boolean
        get() = historyRecord?.status == MedicationHistory.STATUS_AUTO_SKIPPED ||
            historyRecord?.status == MedicationHistory.STATUS_AUTO_TAKEN

    /**
     * True when a user action (Take/Skip, e.g. from a lingering notification) should still
     * apply: nothing logged yet, or only an automatic resolution the user may override.
     */
    val isActionable: Boolean get() = isPending || isAutoResolved || isUndone

    /** Unique composite key for deduplication. */
    val compositeKey: String get() = "${medicationId}_${scheduleId}_${doseDate ?: scheduledTime}"
}
