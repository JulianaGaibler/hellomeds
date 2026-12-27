// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.dao.StockAdjustmentDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.repository.StockTrackingRepository
import me.juliana.hellomeds.data.interfaces.ScheduleReconciler
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.util.TimeProvider
import me.juliana.hellomeds.data.util.TransactionRunner
import kotlin.time.Instant

enum class ClearRange(val keepDays: Int?) {
    OLDER_THAN_24_HOURS(null),
    OLDER_THAN_7(7),
    OLDER_THAN_30(30),
    OLDER_THAN_90(90),
}

/**
 * Removes a medication's old logged doses and folds its old stock ledger entries without changing
 * the current stock. Raising each schedule's floor keeps [UnloggedDoseResolver] from filling the gap.
 *
 * Nothing from the last [UnloggedDoseResolver.RESOLVE_AFTER_MS] is cleared, because those doses can
 * still be logged and a second log would deduct stock twice.
 *
 * Folding keeps the ledger sum and the newest anchor timestamp that the tracking mode reads.
 * Adjustments still linked to a kept dose are left alone so later edits to that dose find them.
 */
class MedicationDataClearer(
    private val medicationDao: MedicationDao,
    private val scheduleDao: ScheduleDao,
    private val historyDao: MedicationHistoryDao,
    private val stockAdjustmentDao: StockAdjustmentDao,
    private val reader: StockReader,
    private val stockTracking: StockTrackingRepository,
    private val transactionRunner: TransactionRunner,
    private val resolver: UnloggedDoseResolver,
    private val reconciler: ScheduleReconciler,
    private val timeProvider: TimeProvider,
    private val deviceTimeZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
) {
    suspend fun clear(medicationId: Int, clearHistory: Boolean, clearStock: Boolean, range: ClearRange) {
        if (!clearHistory && !clearStock) return
        withContext(NonCancellable) {
            // The resolver must not run between the delete and the resolveFrom bump.
            resolver.runExclusive {
                transactionRunner.run {
                    val medication = medicationDao.getByIdSync(medicationId) ?: return@run
                    val cutoff = cutoff(range)
                    // The level from before the change, which a new count then preserves.
                    val level = medication.takeIf { it.stockTrackingEnabled }?.let { reader.level(it) }
                    if (clearHistory) clearHistory(medication, cutoff)
                    if (clearStock) stockAdjustmentDao.deleteBefore(medication.id, cutoff)
                    if (level != null) {
                        stockTracking.syntheticCount(
                            medication,
                            level.doses ?: level.total,
                            level.expected.takeIf { medication.trackingPrecision == TrackingPrecision.ESTIMATED },
                        )
                    }
                }
            }
            reconciler.reconcile()
        }
    }

    private fun cutoff(range: ClearRange): Long {
        val now = timeProvider.nowMillis()
        val rangeCutoff = range.keepDays?.let { days ->
            val tz = deviceTimeZone()
            val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(tz).date
            today.minus(days, DateTimeUnit.DAY).atStartOfDayIn(tz).toEpochMilliseconds()
        } ?: now
        return minOf(rangeCutoff, now - UnloggedDoseResolver.RESOLVE_AFTER_MS)
    }

    private suspend fun clearHistory(medication: Medication, cutoff: Long) {
        // The depletion reminder counts doses logged since the current container was opened.
        val estimated = medication.trackingPrecision == TrackingPrecision.ESTIMATED
        val historyCutoff = if (estimated && medication.depletionReminderEnabled) {
            minOf(cutoff, medication.containerStartedAt ?: cutoff)
        } else {
            cutoff
        }
        val revisions = scheduleDao.getRevisions().groupBy { it.scheduleId }
        // Raising the floor keeps the resolver from filling what is deleted here.
        val schedules = scheduleDao.getAllForProjection()
            .filter { it.medicationId == medication.id }
            .associate { schedule ->
                val zone = ScheduleTimeZoneResolver.resolve(medication, schedule, deviceTimeZone())
                val floor = Instant.fromEpochMilliseconds(historyCutoff).toLocalDateTime(zone)
                val raised = schedule.withFloorAtLeast(floor)
                scheduleDao.update(raised)
                schedule.id to (raised to zone)
            }

        val doomed = historyDao.getByMedicationId(medication.id).first().filter { record ->
            val (schedule, zone) = schedules[record.scheduleId] ?: (null to null)
            val doseDate = record.doseDate
            if (schedule == null || doseDate == null) {
                (record.scheduledTime ?: record.takenTime ?: record.createdAt) < historyCutoff
            } else {
                // The same comparison that hides the dose, so no deleted row can reappear.
                val timeOfDay = revisions[schedule.id].orEmpty()
                    .firstOrNull { doseDate >= it.fromDate && doseDate < it.untilDate }
                    ?.timeOfDay ?: schedule.timeOfDay
                LocalDateTime(doseDate, LocalTime.parse(timeOfDay)) <
                    Instant.fromEpochMilliseconds(historyCutoff).toLocalDateTime(zone!!)
            }
        }
        for (record in doomed) {
            historyDao.deleteById(record.id)
        }
    }
}
