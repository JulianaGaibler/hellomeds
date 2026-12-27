// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.ui.util

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.dao.StockAdjustmentDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.StockDataPoint
import me.juliana.hellomeds.data.model.StockEvent
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.service.StockPrediction
import me.juliana.hellomeds.data.service.StockMath
import me.juliana.hellomeds.data.service.StockPredictionEngine
import me.juliana.hellomeds.data.service.StockReader
import me.juliana.hellomeds.ui.components.graph.models.StockLine
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Builds [StockLine] graph data. Kept out of the data layer, which stays free of Compose.
 */
class StockGraphBuilder(
    private val reader: StockReader,
    private val stockAdjustmentDao: StockAdjustmentDao,
    private val historyDao: MedicationHistoryDao,
    private val scheduleDao: ScheduleDao,
    private val predictionEngine: StockPredictionEngine,
    private val clock: Clock = Clock.System,
) {

    /** The stock history up to now and the prediction from there, in doses where they are known. */
    fun getStockGraphLine(medication: Medication): Flow<StockLine> {
        return reader.changes(medication.id).map {
            val medication = it ?: medication
            val isEstimated = medication.trackingPrecision == TrackingPrecision.ESTIMATED
            val events = stockAdjustmentDao.getByMedicationIdSync(medication.id)
            val now = clock.now().toEpochMilliseconds()

            val history = if (isEstimated) {
                val capacity = medication.packagingQuantity
                StockMath.containerHistory(events, capacity, reader.uses(medication, events), now)
            } else {
                StockMath.exactHistory(events, historyDao.getByMedicationIdSync(medication.id), now)
            }
            val dayAlignedPoints = history.map { point ->
                StockDataPoint(
                    timestamp = alignToDay(point.time),
                    value = point.level,
                    isFuture = false,
                    event = point.event?.let { event -> graphEvent(medication, event) },
                )
            }
            val maxValue = history.maxOfOrNull { point -> point.level } ?: 0.0
            val minValue = minOf(history.minOfOrNull { point -> point.level } ?: 0.0, 0.0)

            val schedules = scheduleDao.getByMedicationId(medication.id).first()
                .filter { schedule -> !schedule.isEffectivelyArchived() }
            val totalDoses = reader.level(medication).doses
            val prediction = if (totalDoses != null) {
                predictionEngine.predict(medication, totalDoses, schedules, reader.upcoming(medication))
            } else {
                StockPrediction.EMPTY
            }

            val alignedCenter =
                prediction.centerPoints.map { it.copy(timestamp = alignToDay(it.timestamp)) }
            val alignedLower =
                prediction.lowerBoundPoints.map { it.copy(timestamp = alignToDay(it.timestamp)) }
            val alignedUpper =
                prediction.upperBoundPoints.map { it.copy(timestamp = alignToDay(it.timestamp)) }

            val allPoints = dayAlignedPoints + alignedCenter
            val futureMax = alignedCenter.maxOfOrNull { it.value } ?: 0.0
            val yMin = if (minValue < 0) minValue * 1.1 else 0.0
            val yMax = maxOf(maxValue, futureMax, medication.packagingQuantity ?: 0.0) * 1.1
            StockLine(
                medicationId = medication.id,
                medicationName = medication.displayName ?: medication.name,
                dataPoints = allPoints,
                medicationType = medication.type,
                isEstimatedTracking = isEstimated,
                color = Color.Unspecified,
                yAxisRange = yMin to if (yMax > yMin) yMax else yMin + 1.0,
                lowerBoundPoints = alignedLower,
                upperBoundPoints = alignedUpper,
            )
        }.flowOn(Dispatchers.Default)
    }

    private fun graphEvent(medication: Medication, event: StockAdjustment): StockEvent? =
        when (val type = StockAdjustmentType.fromValue(event.adjustmentType)) {
            StockAdjustmentType.REFILL -> StockEvent.Refill(event.quantity)

            StockAdjustmentType.MANUAL_CORRECTION, StockAdjustmentType.INITIAL_STOCK ->
                StockEvent.Adjustment(type.value, event.notes, event.quantity)

            StockAdjustmentType.CONTAINER_DEPLETED -> StockEvent.ContainerSwitch(medication.medicationContainer)

            else -> null
        }

    /**
     * Round a timestamp to noon of its calendar day for day-level graph alignment.
     */
    private fun alignToDay(timestamp: Long): Long {
        val tz = TimeZone.currentSystemDefault()
        val date = Instant.fromEpochMilliseconds(timestamp)
            .toLocalDateTime(tz)
            .date
        return kotlinx.datetime.LocalDateTime(date, LocalTime(12, 0))
            .toInstant(tz)
            .toEpochMilliseconds()
    }
}
