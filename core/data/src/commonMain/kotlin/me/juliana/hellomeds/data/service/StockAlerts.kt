// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.interfaces.StockAlertPresenter
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.util.AppLogger
import me.juliana.hellomeds.data.util.SystemTimeProvider
import me.juliana.hellomeds.data.util.TimeProvider

/**
 * Keeps the low stock and "container may be empty" alerts equal to their conditions. The stored
 * flag says an alert was shown, so it is not repeated until the condition clears and recurs.
 */
class StockAlerts(
    private val medicationDao: MedicationDao,
    private val historyDao: MedicationHistoryDao,
    private val reader: StockReader,
    private val presenter: StockAlertPresenter,
    private val time: TimeProvider = SystemTimeProvider(),
) {
    private val mutex = Mutex()

    suspend fun reconcile() = mutex.withLock {
        for (medication in medicationDao.getAllSuspend()) {
            try {
                reconcile(medication)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Stock alerts failed for medicationId=${medication.id}", e)
            }
        }
    }

    /** Removes the alerts of a medication that no longer exists. */
    fun dismiss(medicationId: Int) {
        presenter.dismissLowStock(medicationId)
        presenter.dismissContainerEmpty(medicationId)
    }

    private suspend fun reconcile(medication: Medication) {
        val tracked = medication.stockTrackingEnabled && !medication.isArchived
        if (tracked) reader.settlePendingStart(medication)
        lowStock(medication, tracked)
        emptyContainer(medication, tracked)
    }

    private suspend fun lowStock(medication: Medication, tracked: Boolean) {
        val id = medication.id
        val threshold = medication.lowStockThreshold.takeIf { tracked }
        val level = threshold?.let { reader.level(medication) }
        val low = level != null && level.total <= threshold

        // A crossing that was scheduled and has passed counts as shown.
        var sent = medication.lowStockAlertSent
        val scheduled = medication.lowStockCrossingAt
        if (!sent && scheduled != null && scheduled <= time.nowMillis() && low) {
            medicationDao.updateLowStockAlertSent(id, true)
            sent = true
        }

        if (low && !sent && presenter.showLowStock(medication, level.total)) {
            medicationDao.updateLowStockAlertSent(id, true)
        } else if (!low && sent) {
            medicationDao.updateLowStockAlertSent(id, false)
            presenter.dismissLowStock(id)
        }

        val crossing = if (threshold != null && !low && presenter.schedulesAhead &&
            medication.trackingPrecision == TrackingPrecision.ESTIMATED
        ) {
            predictedCrossing(medication, threshold)
        } else {
            null
        }
        if (crossing != scheduled) {
            presenter.scheduleLowStock(medication, threshold ?: 0.0, crossing)
            medicationDao.updateLowStockCrossingAt(id, crossing)
        }
    }

    /** When the schedule will drain containers down to [threshold], if it will. */
    private suspend fun predictedCrossing(medication: Medication, threshold: Double): Long? {
        val capacity = medication.packagingQuantity ?: return null
        var doses = reader.level(medication).doses ?: return null
        for (use in reader.upcoming(medication)) {
            doses -= use.dose
            if (StockMath.containers(doses.coerceAtLeast(0.0), capacity) <= threshold) return use.time
        }
        return null
    }

    /** The reminder counts units logged as taken from the open container. */
    private suspend fun emptyContainer(medication: Medication, tracked: Boolean) {
        val id = medication.id
        val capacity = medication.packagingQuantity
        val openedAt = medication.containerStartedAt
        val enabled = tracked &&
            medication.depletionReminderEnabled &&
            medication.trackingPrecision == TrackingPrecision.ESTIMATED
        val units = if (enabled && openedAt != null) historyDao.unitsTakenSince(id, openedAt) else 0.0
        val overdue = capacity != null && units > capacity * CAPACITY_MARGIN

        if (overdue && !medication.depletionAlertSent && presenter.showContainerEmpty(medication, units)) {
            medicationDao.updateDepletionAlertSent(id, true)
        } else if (!overdue && medication.depletionAlertSent) {
            medicationDao.updateDepletionAlertSent(id, false)
            presenter.dismissContainerEmpty(id)
        }
    }

    private companion object {
        const val TAG = "StockAlerts"
        const val CAPACITY_MARGIN = 1.1
    }
}
