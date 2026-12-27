// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.model.StockDataPoint
import me.juliana.hellomeds.data.model.StockEvent
import me.juliana.hellomeds.data.model.enums.FrequencyType
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Single source of truth for all stock depletion predictions.
 *
 * Runs a container-aware step simulation that models:
 * - Per-dose depletion using schedule dose quantities
 * - Container transitions: when active container depletes, switches to next sealed container
 *
 * For EXACT medications, totalDoses = ledger sum.
 * For ESTIMATED medications, callers use [estimateContainerBreakdown] to compute totalDoses,
 * accounting for partial consumption of the current open container.
 *
 * Both the graph (StockLine points) and text predictions (StockStatus dates) consume the
 * same [StockPrediction] output, so they can never diverge.
 */
class StockPredictionEngine(
    private val clock: Clock = Clock.System,
) {

    private val TAG = "StockPrediction"
    private val farAheadMs = 700L * 24 * 60 * 60 * 1000

    // Uncertainty band constants
    private val minSpreadDays = 3.0 // Band never tighter than ±1.5 days
    private val maxSpreadDays = 21.0 // Band never wider than ±10.5 days
    private val spreadGrowthPerDay = 0.3 // Band widens by this many days per projected day

    /**
     * Generate a full stock prediction for a medication.
     *
     * @param medication The medication to predict for
     * @param totalDoses Total remaining doses (EXACT: ledger sum, ESTIMATED: containers × packagingQuantity)
     * @param schedules Active (non-archived) schedules for this medication
     * @return Prediction with graph points and date estimates, or empty prediction if insufficient data
     */
    /** Runs [totalDoses] down along the [upcoming] doses. */
    fun predict(
        medication: Medication,
        totalDoses: Double,
        schedules: List<Schedule>,
        upcoming: List<DoseAt>,
    ): StockPrediction {
        if (totalDoses <= 0 || schedules.isEmpty()) return StockPrediction.EMPTY

        val dailyConsumption = dailyConsumption(schedules)
        if (dailyConsumption <= 0) return StockPrediction.EMPTY

        val centerResult = simulateDepletion(totalDoses, medication, upcoming)

        val now = clock.now().toEpochMilliseconds()
        val centerRunOutMs = centerResult.runOutTimestamp
        val simulatedDaysRemaining = if (centerRunOutMs != null) {
            ((centerRunOutMs - now) / (24.0 * 60 * 60 * 1000)).toInt()
        } else {
            null
        }

        // Stock that outlasts two years of doses is extrapolated. Doses that end earlier never
        // use it up.
        val outlastsHorizon = centerRunOutMs == null &&
            upcoming.lastOrNull()?.let { it.time - now > farAheadMs } == true
        val centerDaysRemaining = simulatedDaysRemaining
            ?: kotlin.math.ceil(totalDoses / dailyConsumption).toInt().takeIf { outlastsHorizon }
        val runOutDate = centerRunOutMs?.let { msToLocalDate(it) }
            ?: centerDaysRemaining?.let { msToLocalDate(now).plus(it, DateTimeUnit.DAY) }

        // Compute uncertainty bounds for ESTIMATED mode
        val isEstimated = medication.trackingPrecision ==
            me.juliana.hellomeds.data.model.enums.TrackingPrecision.ESTIMATED
        if (isEstimated && centerResult.points.isNotEmpty() && dailyConsumption > 0) {
            val bounds = computeUncertaintyBounds(
                centerPoints = centerResult.points,
                dailyConsumption = dailyConsumption,
                maxStock = totalDoses,
                now = now,
            )
            val earlyRunOutDate = bounds.earlyRunOutMs?.let { msToLocalDate(it) }
            val lateRunOutDate = bounds.lateRunOutMs?.let { msToLocalDate(it) }

            return StockPrediction(
                centerDaysRemaining = centerDaysRemaining,
                runOutDate = runOutDate,
                centerPoints = centerResult.points,
                earlyRunOutDate = earlyRunOutDate,
                lateRunOutDate = lateRunOutDate,
                lowerBoundPoints = bounds.lowerPoints,
                upperBoundPoints = bounds.upperPoints,
            )
        }

        return StockPrediction(
            centerDaysRemaining = centerDaysRemaining,
            runOutDate = runOutDate,
            centerPoints = centerResult.points,
        )
    }

    /**
     * Compute uncertainty bounds from center prediction points.
     * The band widens as we project further into the future.
     */
    /**
     * Compute uncertainty bounds as two independent depletion lines:
     * - Lower (pessimistic): depletes faster → runs out sooner
     * - Upper (optimistic): depletes slower → runs out later
     *
     * The rate difference grows with projection distance so the band widens over time.
     * Min band width ~3 days, max ~21 days (3 weeks).
     */
    private fun computeUncertaintyBounds(
        centerPoints: List<StockDataPoint>,
        dailyConsumption: Double,
        maxStock: Double,
        now: Long,
    ): UncertaintyBounds {
        if (centerPoints.isEmpty() || dailyConsumption <= 0) {
            return UncertaintyBounds(emptyList(), emptyList(), null, null)
        }

        val lowerPoints = mutableListOf<StockDataPoint>()
        val upperPoints = mutableListOf<StockDataPoint>()
        var earlyRunOutMs: Long? = null
        var lateRunOutMs: Long? = null

        // Start both bounds at the same stock level as center
        val startStock = maxStock
        var lowerRemaining = startStock
        var upperRemaining = startStock

        // Run independent depletion lines day by day
        val tz = TimeZone.currentSystemDefault()
        val startDate = Instant.fromEpochMilliseconds(now).toLocalDateTime(tz).date
        var dayOffset = 0L
        val maxDays = 730L // 2-year cap, matching center prediction horizon

        while (dayOffset < maxDays && (upperRemaining > 0 || lowerRemaining > 0)) {
            dayOffset++
            val date = startDate.plus(dayOffset.toInt(), DateTimeUnit.DAY)
            val time =
                kotlinx.datetime.LocalDateTime(date, LocalTime(12, 0)).toInstant(tz).toEpochMilliseconds()

            // Spread grows with projection distance
            val spreadDays = (minSpreadDays + dayOffset * spreadGrowthPerDay)
                .coerceIn(minSpreadDays, maxSpreadDays)
            // Convert spread in days to a rate adjustment factor
            // spreadDays means the band is spreadDays wide at this point,
            // so the fast line is (spreadDays/2) days ahead and slow line is behind
            val rateFactor = spreadDays / (2.0 * (maxStock / dailyConsumption))

            val lowerRate = dailyConsumption * (1.0 + rateFactor) // faster depletion
            val upperRate = dailyConsumption * (1.0 - rateFactor).coerceAtLeast(0.1) // slower depletion

            lowerRemaining = (lowerRemaining - lowerRate).coerceAtLeast(0.0)
            upperRemaining = (upperRemaining - upperRate).coerceAtLeast(0.0)

            lowerPoints.add(StockDataPoint(time, lowerRemaining, isFuture = true))
            upperPoints.add(StockDataPoint(time, upperRemaining, isFuture = true))

            if (earlyRunOutMs == null && lowerRemaining <= 0.0) {
                earlyRunOutMs = time
            }
            if (lateRunOutMs == null && upperRemaining <= 0.0) {
                lateRunOutMs = time
            }

            if (lowerRemaining <= 0.0 && upperRemaining <= 0.0) break
        }

        return UncertaintyBounds(lowerPoints, upperPoints, earlyRunOutMs, lateRunOutMs)
    }

    private data class UncertaintyBounds(
        val lowerPoints: List<StockDataPoint>,
        val upperPoints: List<StockDataPoint>,
        val earlyRunOutMs: Long?,
        val lateRunOutMs: Long?,
    )

    /**
     * Derive virtual container buckets from total stock and packaging quantity.
     *
     * For discrete medications, containers are a display concept — not stored in the DB.
     * This function computes what the physical container layout looks like from just two numbers.
     */
    private fun buildVirtualContainers(totalStock: Double, packagingQty: Double?): List<ContainerBucket> {
        if (packagingQty == null || packagingQty <= 0.0) {
            return listOf(ContainerBucket(totalStock, 0))
        }
        val buckets = mutableListOf<ContainerBucket>()
        var remaining = totalStock
        val currentContent = if (remaining > 0 && remaining % packagingQty == 0.0) {
            packagingQty
        } else {
            remaining % packagingQty
        }
        if (currentContent > 0) {
            buckets.add(ContainerBucket(currentContent, 0))
            remaining -= currentContent
        }
        var seq = 1
        while (remaining >= packagingQty) {
            buckets.add(ContainerBucket(packagingQty, seq++))
            remaining -= packagingQty
        }
        return buckets
    }

    /**
     * Build a predicate that determines whether stock is consumed on a given date.
     * Encapsulates schedule frequency and cycle masking so the simulation stays generic.
     */
    /** One chart point per day with a dose. */
    private fun simulateDepletion(
        totalStock: Double,
        medication: Medication,
        upcoming: List<DoseAt>,
    ): SimulationResult {
        val containerQueue = ArrayDeque(buildVirtualContainers(totalStock, medication.packagingQuantity))
        if (containerQueue.isEmpty()) return SimulationResult(emptyList(), null)

        val tz = TimeZone.currentSystemDefault()
        var inCurrent = containerQueue.removeFirst().remaining
        var remaining = totalStock
        val points = mutableListOf<StockDataPoint>()

        for ((date, doses) in upcoming.groupBy { msToLocalDate(it.time) }.entries.sortedBy { it.key }) {
            val time = kotlinx.datetime.LocalDateTime(date, LocalTime(12, 0)).toInstant(tz).toEpochMilliseconds()
            var switched = false
            for (dose in doses) {
                inCurrent -= dose.dose
                remaining -= dose.dose
                if (inCurrent <= 0 && containerQueue.isNotEmpty()) {
                    inCurrent += containerQueue.removeFirst().remaining
                    switched = true
                }
            }
            val empty = remaining <= 0
            val event = when {
                switched -> StockEvent.ContainerSwitch(medication.medicationContainer)
                empty -> StockEvent.Adjustment("PREDICTED_EMPTY", "Predicted to run out")
                else -> null
            }
            points.add(StockDataPoint(time, remaining.coerceAtLeast(0.0), isFuture = true, event = event))
            if (empty) return SimulationResult(points, time)
        }

        return SimulationResult(points, null)
    }

    private data class ContainerBucket(val remaining: Double, val sequence: Int)

    private data class SimulationResult(
        val points: List<StockDataPoint>,
        val runOutTimestamp: Long?,
    )

    private fun msToLocalDate(ms: Long): LocalDate {
        return Instant.fromEpochMilliseconds(ms)
            .toLocalDateTime(TimeZone.currentSystemDefault())
            .date
    }

    companion object {
        /**
         * Derive the virtual container breakdown from total stock and packaging quantity.
         *
         * Returns (currentContainerRemaining, sealedContainerCount).
         * Handles the modulo-zero case: if totalStock is an exact multiple of packagingQuantity,
         * the current container is full (not empty).
         */
        fun deriveContainerBreakdown(totalStock: Double, packagingQuantity: Double?): Pair<Double, Int> {
            if (packagingQuantity == null || packagingQuantity <= 0 || totalStock <= 0) {
                return totalStock to 0
            }
            val currentContent = if (totalStock % packagingQuantity == 0.0) {
                packagingQuantity
            } else {
                totalStock % packagingQuantity
            }
            val sealedCount = ((totalStock - currentContent) / packagingQuantity).toInt()
            return currentContent to sealedCount
        }

        /**
         * Calculate doses per day from active schedules (count of doses, ignoring dose quantity).
         */
        fun dosesPerDay(schedules: List<Schedule>): Double {
            return schedules.sumOf { schedule ->
                when (schedule.frequencyType) {
                    FrequencyType.INTERVAL -> 1.0 / schedule.frequencyValue
                    FrequencyType.DAYS_OF_WEEK -> (schedule.daysOfWeek?.split(",")?.size ?: 0) / 7.0
                }
            }
        }

        /**
         * Calculate total daily consumption in units (dose quantity × frequency per day).
         * Accounts for varying dose sizes across schedules.
         */
        fun dailyConsumption(schedules: List<Schedule>): Double {
            return schedules.sumOf { schedule ->
                val scheduleDpd = when (schedule.frequencyType) {
                    FrequencyType.INTERVAL -> 1.0 / schedule.frequencyValue
                    FrequencyType.DAYS_OF_WEEK -> (schedule.daysOfWeek?.split(",")?.size ?: 0) / 7.0
                }
                schedule.dose * scheduleDpd
            }
        }
    }
}

data class StockPrediction(
    val centerDaysRemaining: Int?,
    val runOutDate: LocalDate?,
    val centerPoints: List<StockDataPoint>,
    val earlyRunOutDate: LocalDate? = null,
    val lateRunOutDate: LocalDate? = null,
    val lowerBoundPoints: List<StockDataPoint> = emptyList(),
    val upperBoundPoints: List<StockDataPoint> = emptyList(),
) {
    companion object {
        val EMPTY = StockPrediction(
            centerDaysRemaining = null,
            runOutDate = null,
            centerPoints = emptyList(),
        )
    }
}
