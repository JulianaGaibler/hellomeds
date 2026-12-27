// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.model.ProjectedEvent
import me.juliana.hellomeds.data.repository.StockTrackingRepository
import me.juliana.hellomeds.data.util.AppLogger

/**
 * The one write path for dose records and the stock entries that follow them, used by the user's
 * actions, automatic recording and schedule changes. Callers provide the transaction.
 */
class DoseRecorder(
    private val historyDao: MedicationHistoryDao,
    private val stockTracking: StockTrackingRepository,
) {
    /** The record of this dose: by identity, or the row an extra or as-needed event came from. */
    suspend fun find(event: ProjectedEvent): MedicationHistory? {
        val byDose = event.doseDate?.takeIf { event.isScheduled }
            ?.let { historyDao.findByDose(event.scheduleId, it) }
        return byDose ?: event.historyRecord?.id?.let { historyDao.getByIdSync(it) }
    }

    /**
     * Writes the answer for a dose, replacing any earlier one. [takenTime] and [actualDose] are
     * null unless [status] means the dose was taken. Returns the record's id.
     */
    suspend fun record(
        event: ProjectedEvent,
        status: String,
        takenTime: Long? = null,
        actualDose: Double? = null,
        deductStock: Boolean = true,
    ): Int {
        val existing = find(event)
        val id = if (existing != null) {
            historyDao.update(existing.copy(status = status, takenTime = takenTime, actualDose = actualDose))
            existing.id
        } else {
            historyDao.insert(
                MedicationHistory(
                    medicationId = event.medicationId,
                    scheduleId = event.scheduleId,
                    scheduledTime = event.scheduledTime,
                    takenTime = takenTime,
                    scheduledDose = event.dose,
                    actualDose = actualDose,
                    status = status,
                    doseDate = event.doseDate,
                ),
            ).toInt()
        }
        if (deductStock) syncStock(event.medicationId, id, takenTime, actualDose)
        return id
    }

    /**
     * Brings the stock entry of a record in line with it. [takenTime], not now, is the entry's
     * timestamp, so a backdated log stays on its calendar day.
     */
    suspend fun syncStock(medicationId: Int, historyId: Int, takenTime: Long?, actualDose: Double?) {
        try {
            if (takenTime == null || actualDose == null) {
                stockTracking.reverseStockAdjustment(historyId)
                return
            }
            val entry = stockTracking.getAdjustmentByHistoryId(historyId)
            if (entry != null) {
                stockTracking.updateAdjustment(entry.id, -actualDose, takenTime)
            } else {
                stockTracking.recordDoseConsumption(medicationId, historyId, actualDose, takenTime)
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to update stock for history $historyId", e)
        }
    }

    private companion object {
        const val TAG = "DoseRecorder"
    }
}
