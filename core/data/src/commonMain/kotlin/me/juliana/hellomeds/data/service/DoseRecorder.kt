// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.model.ProjectedEvent

/** The one way a scheduled dose gets a record, so there is one record per dose. */
class DoseRecorder(
    private val historyDao: MedicationHistoryDao,
) {
    suspend fun find(event: ProjectedEvent): MedicationHistory? {
        val byDose = event.doseDate?.takeIf { event.isScheduled }
            ?.let { historyDao.findByDose(event.scheduleId, it) }
        return byDose ?: event.historyRecord?.id?.let { historyDao.getByIdSync(it) }
    }

    /**
     * [countedAt] is the time of the latest user count when the app records the dose by itself.
     * A dose from before it is already part of that number.
     */
    suspend fun record(
        event: ProjectedEvent,
        status: String,
        takenTime: Long? = null,
        actualDose: Double? = null,
        countedAt: Long? = null,
    ): Int {
        val existing = find(event)
        if (existing != null) {
            historyDao.update(existing.answered(status, takenTime, actualDose))
            return existing.id
        }
        val record = MedicationHistory(
            medicationId = event.medicationId,
            scheduleId = event.scheduleId,
            scheduledTime = event.scheduledTime,
            takenTime = takenTime,
            scheduledDose = event.dose,
            actualDose = actualDose,
            status = status,
            doseDate = event.doseDate,
        )
        val counted = countedAt != null && event.scheduledTime <= countedAt && record.consumption > 0
        return historyDao.insert(
            if (counted) record.copy(covered = record.consumption, exempt = true) else record,
        ).toInt()
    }
}
