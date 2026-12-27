// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.dao.StockAdjustmentDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.util.SystemTimeProvider
import me.juliana.hellomeds.data.util.TimeProvider
import kotlin.math.max
import kotlin.time.Instant

/** What a tracked medication has left. */
data class StockLevel(
    /** Doses for exact tracking, containers for container tracking. */
    val total: Double,
    /** Doses left. Null for containers of unknown capacity. */
    val doses: Double?,
    /** Doses in the open container, when the capacity is known. */
    val openRemaining: Double?,
    val sealed: Int,
    /** Containers last entered plus refills. Only meaningful for container tracking. */
    val expected: Double,
)

/** Computes stock from the stock events and the log or, for containers, the schedules. */
class StockReader(
    private val medicationDao: MedicationDao,
    private val stockDao: StockAdjustmentDao,
    private val historyDao: MedicationHistoryDao,
    private val scheduleDao: ScheduleDao,
    private val projector: ScheduleProjector,
    private val time: TimeProvider = SystemTimeProvider(),
) {

    suspend fun level(medication: Medication): StockLevel {
        val events = stockDao.getByMedicationIdSync(medication.id)
        val capacity = medication.packagingQuantity?.takeIf { it > 0 }

        if (medication.trackingPrecision != TrackingPrecision.ESTIMATED) {
            val doses = StockMath.exactLevel(events, historyDao.getByMedicationIdSync(medication.id))
            val (open, sealed) = StockPredictionEngine.deriveContainerBreakdown(doses, capacity)
            return StockLevel(doses, doses, open.takeIf { capacity != null }, sealed, 0.0)
        }

        val state = StockMath.containerState(events, capacity, uses(medication, events), time.nowMillis())
        val containers = StockMath.containers(state.level, capacity)
        val sealed = max(0.0, containers - 1).toInt()
        return StockLevel(
            total = containers,
            doses = state.level.takeIf { capacity != null },
            openRemaining = capacity?.let { max(0.0, state.level - sealed * it) },
            sealed = sealed,
            expected = state.expected,
        )
    }

    /** Scheduled doses from the first stock event until now, which drain containers. */
    suspend fun uses(
        medication: Medication,
        events: List<me.juliana.hellomeds.data.database.entities.StockAdjustment>,
    ): List<DoseAt> {
        val first = events.minOfOrNull { it.timestamp } ?: return emptyList()
        return scheduled(medication, first, time.nowMillis(), sinceCreation = true)
    }

    suspend fun scheduled(medication: Medication, start: Long, end: Long, sinceCreation: Boolean): List<DoseAt> =
        projector.scheduledDoses(
            schedules = scheduleDao.getAllForProjection().filter { it.medicationId == medication.id },
            revisions = scheduleDao.getRevisions(),
            medications = mapOf(medication.id to medication),
            startTime = start,
            endTime = end,
            sinceCreation = sinceCreation,
        )

    /** Doses still to come: today's unlogged ones, then everything scheduled ahead. */
    suspend fun upcoming(medication: Medication): List<DoseAt> {
        val now = time.nowMillis()
        val zone = TimeZone.currentSystemDefault()
        val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
        val due = if (medication.trackingPrecision == TrackingPrecision.ESTIMATED) {
            emptyList()
        } else {
            projector.projectEvents(today.atStartOfDayIn(zone).toEpochMilliseconds(), now + 1)
                .filter { it.medicationId == medication.id && it.isPending }
                .map { DoseAt(it.scheduledTime, it.dose) }
        }
        return due + scheduled(medication, now, now + PREDICTION_HORIZON_MS, sinceCreation = false)
    }

    /** The level, updated as the log, the schedules or the clock change it. */
    fun observe(medicationId: Int): Flow<StockLevel?> = changes(medicationId)
        .map { medication -> medication?.takeIf { it.stockTrackingEnabled }?.let { level(it) } }
        .distinctUntilChanged()

    /** Emits the medication whenever anything its stock depends on may have changed. */
    fun changes(medicationId: Int): Flow<Medication?> = combine(
        medicationDao.getById(medicationId),
        stockDao.getByMedicationId(medicationId),
        historyDao.getByMedicationId(medicationId),
        combine(scheduleDao.observeAllForProjection(), scheduleDao.observeRevisions()) { _, _ -> },
        ticks(),
    ) { medication, _, _, _, _ -> medication }

    private fun ticks(): Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(TICK_MS)
        }
    }

    /** Drains a container that was opened before its medication had a schedule. */
    suspend fun settlePendingStart(medication: Medication) {
        val capacity = medication.packagingQuantity ?: return
        val pending = stockDao.getByMedicationIdSync(medication.id).lastOrNull { it.backdatedFrom != null } ?: return
        if (scheduleDao.getByMedicationId(medication.id).first().isEmpty()) return
        val used = scheduled(medication, pending.backdatedFrom!!, pending.timestamp, sinceCreation = false)
            .sumOf { it.dose }
        stockDao.update(
            pending.copy(
                quantity = StockMath.backdatedLevel(pending.statedContainers ?: 0.0, capacity, used),
                backdatedFrom = null,
            ),
        )
    }

    private companion object {
        const val TICK_MS = 60_000L
        const val PREDICTION_HORIZON_MS = 730L * 24 * 60 * 60 * 1000
    }
}
