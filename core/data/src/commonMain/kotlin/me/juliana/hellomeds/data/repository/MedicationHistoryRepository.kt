// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.interfaces.DepletionChecker
import me.juliana.hellomeds.data.interfaces.LowStockChecker
import me.juliana.hellomeds.data.interfaces.ScheduleReconciler
import me.juliana.hellomeds.data.model.ProjectedEvent
import me.juliana.hellomeds.data.model.ProjectedEventWithMedication
import me.juliana.hellomeds.data.model.TrackingDayEvents
import me.juliana.hellomeds.data.service.DoseRecorder
import me.juliana.hellomeds.data.service.ScheduleProjector
import me.juliana.hellomeds.data.util.AppLogger
import me.juliana.hellomeds.data.util.TransactionRunner
import kotlin.time.Clock

/**
 * Repository for medication history (taken/skipped/auto-skipped actions).
 * Combines ScheduleProjector output with history records for the tracking UI.
 *
 * Future events are never stored. They come from ScheduleProjector, and only past
 * actions are persisted here.
 */
class MedicationHistoryRepository(
    private val historyDao: MedicationHistoryDao,
    private val medicationDao: MedicationDao,
    private val scheduleDao: ScheduleDao,
    private val transactionRunner: TransactionRunner,
    private val projector: ScheduleProjector,
    private val stockTrackingRepository: StockTrackingRepository,
    private val reconciler: ScheduleReconciler,
    private val lowStockNotifier: LowStockChecker,
    private val depletionReminderNotifier: DepletionChecker,
    private val clock: Clock = Clock.System,
) {

    private val recorder = DoseRecorder(historyDao, stockTrackingRepository)

    /**
     * Mark a projected event as taken. A dose the app already recorded as taken keeps its time and
     * amount unless [takenTime] is given.
     */
    suspend fun markAsTaken(event: ProjectedEvent, actualDose: Double, takenTime: Long? = null): Int {
        AppLogger.d(TAG, "markAsTaken: scheduleId=${event.scheduleId}, doseDate=${event.doseDate}")

        return transactionRunner.run {
            val existing = recorder.find(event)
            val automatic = existing?.takeIf {
                takenTime == null && it.status == MedicationHistory.STATUS_AUTO_TAKEN
            }
            recorder.record(
                event = event,
                status = MedicationHistory.STATUS_TAKEN,
                takenTime = automatic?.takenTime ?: takenTime ?: clock.now().toEpochMilliseconds(),
                actualDose = automatic?.actualDose ?: actualDose,
            )
        }.also { afterWrite(event.medicationId) }
    }

    /** Mark a projected event as skipped. */
    suspend fun markAsSkipped(event: ProjectedEvent) {
        AppLogger.d(TAG, "markAsSkipped: scheduleId=${event.scheduleId}, doseDate=${event.doseDate}")
        transactionRunner.run { recorder.record(event, MedicationHistory.STATUS_SKIPPED) }
        afterWrite(event.medicationId)
    }

    /** Edit an existing record to taken. */
    suspend fun updateTaken(historyId: Int, actualDose: Double, takenTime: Long) =
        rewrite(historyId, MedicationHistory.STATUS_TAKEN, takenTime, actualDose)

    /** Edit an existing record to skipped. */
    suspend fun updateSkipped(historyId: Int) = rewrite(historyId, MedicationHistory.STATUS_SKIPPED)

    /**
     * Undo a logged dose. The row stays as [MedicationHistory.STATUS_UNLOGGED], so the dose shows
     * as not logged and is never recorded automatically again.
     */
    suspend fun deleteHistoryRecord(historyId: Int) = rewrite(historyId, MedicationHistory.STATUS_UNLOGGED)

    /** Undo by event, which survives a stale record id held by a long-lived dialog. */
    suspend fun deleteHistoryRecord(event: ProjectedEvent) {
        val record = transactionRunner.run { recorder.find(event) }
        if (record == null) {
            AppLogger.w(TAG, "deleteHistoryRecord: nothing logged for scheduleId=${event.scheduleId}")
            return
        }
        deleteHistoryRecord(record.id)
    }

    private suspend fun rewrite(historyId: Int, status: String, takenTime: Long? = null, actualDose: Double? = null) {
        val medicationId = transactionRunner.run {
            val existing = historyDao.getByIdSync(historyId)
            if (existing == null) {
                AppLogger.e(TAG, "History $historyId not found, nothing changed")
                return@run null
            }
            historyDao.update(existing.copy(status = status, takenTime = takenTime, actualDose = actualDose))
            recorder.syncStock(existing.medicationId, historyId, takenTime, actualDose)
            existing.medicationId
        } ?: return
        afterWrite(medicationId)
    }

    private suspend fun afterWrite(medicationId: Int) {
        reconciler.reconcile()
        try {
            lowStockNotifier.checkAndNotify(medicationId)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Low stock check failed (non-fatal)", e)
        }
        try {
            depletionReminderNotifier.checkAndNotify(medicationId)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Depletion check failed (non-fatal)", e)
        }
    }

    /**
     * Create a manual dose record for "as needed" medications.
     */
    suspend fun createManualDose(
        medicationId: Int,
        dose: Double,
        takenTime: Long = clock.now().toEpochMilliseconds(),
        notes: String? = null,
    ): Long {
        return transactionRunner.run {
            val history = MedicationHistory(
                medicationId = medicationId,
                scheduleId = null,
                scheduledTime = null,
                takenTime = takenTime,
                scheduledDose = dose,
                actualDose = dose,
                status = MedicationHistory.STATUS_TAKEN,
                notes = notes,
            )

            val id = historyDao.insert(history)

            try {
                stockTrackingRepository.recordDoseConsumption(
                    medicationId = medicationId,
                    historyId = id.toInt(),
                    doseQuantity = dose,
                    takenTime = takenTime,
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to record stock adjustment for manual dose", e)
            }

            AppLogger.i(TAG, "createManualDose: Created manual history id=$id")
            id
        }.also { afterWrite(medicationId) }
    }

    /**
     * The doses of a date, with medication information, split for the tracking UI.
     *
     * Scheduled doses belong to their dose date. When [isToday] is true the list also has any
     * other dose already due or timed today (a medication fixed to a zone ahead), and pending
     * doses of the last 24h move to [TrackingDayEvents.overdue].
     */
    fun getEventsForDateWithMedication(date: LocalDate, isToday: Boolean = false): Flow<TrackingDayEvents> {
        val tz = TimeZone.currentSystemDefault()
        val startOfDay = date.atStartOfDayIn(tz).toEpochMilliseconds()
        val endOfDay = date.plus(1, DateTimeUnit.DAY).atStartOfDayIn(tz).toEpochMilliseconds()

        val windowStart = startOfDay - DAY_MS
        val windowEnd = endOfDay + DAY_MS

        val definitions = combine(
            scheduleDao.observeAllForProjection(),
            scheduleDao.observeRevisions(),
            ::Pair,
        )

        return combine(
            historyDao.getInTimeRange(windowStart - DAY_MS, windowEnd + DAY_MS),
            medicationDao.getAll(),
            definitions,
        ) { history, medications, (schedules, revisions) ->
            val medicationMap = medications.associateBy { it.id }

            val projected = projector.projectEventsWithHistory(
                schedules = schedules,
                startTime = windowStart,
                endTime = windowEnd,
                history = history,
                medications = medicationMap,
                deviceZone = tz,
                revisions = revisions,
            )
            fun ProjectedEvent.timedToday() = scheduledTime >= startOfDay && scheduledTime < endOfDay

            val todayEvents = projected.filter { event ->
                val doseDate = event.doseDate ?: return@filter event.timedToday()
                doseDate == date || (isToday && doseDate > date && event.scheduledTime < endOfDay)
            }
            val overdueEvents = if (isToday) {
                projected.filter { event ->
                    event.isPending &&
                        event.scheduledTime >= windowStart &&
                        event.scheduledTime < endOfDay &&
                        (event.doseDate?.let { it < date } ?: false)
                }
            } else {
                emptyList()
            }

            // As-needed records have no slot, so the projector leaves them out.
            val asNeededEvents = history
                .filter {
                    it.scheduledTime == null &&
                        it.status != MedicationHistory.STATUS_UNLOGGED &&
                        (it.takenTime ?: it.createdAt) in startOfDay until endOfDay
                }
                .map { record ->
                    ProjectedEvent(
                        scheduleId = 0,
                        medicationId = record.medicationId,
                        scheduledTime = record.takenTime ?: record.createdAt,
                        dose = record.actualDose ?: record.scheduledDose,
                        historyRecord = record,
                    )
                }

            fun List<ProjectedEvent>.withMedication() = mapNotNull { event ->
                medicationMap[event.medicationId]?.let { ProjectedEventWithMedication(event, it) }
            }
            val all = (todayEvents + asNeededEvents).withMedication()

            TrackingDayEvents(
                pending = all.filter { it.event.isPending || it.event.isNotLogged },
                taken = all.filter { it.event.isTaken },
                skipped = all.filter { it.event.isSkipped },
                overdue = overdueEvents.withMedication(),
            )
        }
    }

    /**
     * Get all history records in a time range (for completion status calculation).
     */
    fun getHistoryInTimeRange(startTime: Long, endTime: Long): Flow<List<MedicationHistory>> {
        return historyDao.getInTimeRange(startTime, endTime)
    }

    /**
     * Get all history records (reactive flow for UI triggers).
     */
    fun getAll(): Flow<List<MedicationHistory>> = historyDao.getAll()

    companion object {
        private const val TAG = "MedicationHistoryRepo"
        private const val DAY_MS = 24L * 60 * 60 * 1000L
    }
}
