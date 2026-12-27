// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** A scheduled dose at a point in time. */
data class DoseAt(val time: Long, val dose: Double)

/** The level of containers: doses with a capacity, otherwise whole containers. */
data class ContainerState(
    val level: Double,
    /** Containers the user last said they have, plus refills since. */
    val expected: Double,
)

/** One step of the stock history, for the graph. */
data class StockPoint(val time: Long, val level: Double, val event: StockAdjustment? = null)

val MedicationHistory.consumption: Double
    get() = when (status) {
        MedicationHistory.STATUS_TAKEN, MedicationHistory.STATUS_AUTO_TAKEN -> actualDose ?: scheduledDose
        else -> 0.0
    }

/** The record with a new answer. An exempt dose that no longer consumes stock stops being one. */
fun MedicationHistory.answered(status: String, takenTime: Long?, actualDose: Double?): MedicationHistory {
    val updated = copy(status = status, takenTime = takenTime, actualDose = actualDose)
    return if (updated.exempt && updated.consumption == 0.0) updated.copy(covered = 0.0, exempt = false) else updated
}

val StockAdjustment.isCount: Boolean
    get() = adjustmentType != StockAdjustmentType.REFILL.value

/**
 * Stock is computed from what the user typed and the log. Events are ordered by insertion, so a
 * wrong clock cannot reorder them.
 */
object StockMath {

    /** Containers needed to hold [level], ignoring rounding noise. */
    fun containers(level: Double, capacity: Double?): Double {
        if (capacity == null || capacity <= 0) return level
        return ceil(round(level / capacity * 10_000) / 10_000)
    }

    /** Doses left: the last count, plus refills, minus what the log consumed beyond the count. */
    fun exactLevel(events: List<StockAdjustment>, records: List<MedicationHistory>): Double {
        val ordered = events.sortedBy { it.id }
        val count = ordered.indexOfLast { it.isCount }
        val typed = ordered.drop(max(count, 0)).sumOf { it.quantity }
        return typed - records.sumOf { it.consumption - it.covered }
    }

    /** Container level at [now], drained by the scheduled doses [uses] between events. */
    fun containerState(
        events: List<StockAdjustment>,
        capacity: Double?,
        uses: List<DoseAt>,
        now: Long,
    ): ContainerState {
        var level = 0.0
        var expected = 0.0
        walkContainers(events, capacity, uses, now) { _, newLevel, newExpected, _ ->
            level = newLevel
            expected = newExpected
        }
        return ContainerState(level, expected)
    }

    fun containerHistory(
        events: List<StockAdjustment>,
        capacity: Double?,
        uses: List<DoseAt>,
        now: Long,
    ): List<StockPoint> = buildList {
        walkContainers(events, capacity, uses, now) { time, level, _, event -> add(StockPoint(time, level, event)) }
    }

    private fun walkContainers(
        events: List<StockAdjustment>,
        capacity: Double?,
        uses: List<DoseAt>,
        now: Long,
        emit: (time: Long, level: Double, expected: Double, event: StockAdjustment?) -> Unit,
    ) {
        val doses = if (capacity == null) emptyList() else uses.sortedBy { it.time }
        var level = 0.0
        var expected = 0.0
        var from: Long? = null
        var next = 0

        fun drainTo(time: Long) {
            val start = from ?: return
            while (next < doses.size && doses[next].time <= time) {
                val dose = doses[next++]
                if (dose.time <= start) continue
                level = max(0.0, level - dose.dose)
                emit(dose.time, level, expected, null)
            }
        }

        for (event in events.sortedBy { it.id }) {
            drainTo(event.timestamp)
            if (event.isCount) {
                level = event.quantity
                expected = event.statedContainers ?: containers(level, capacity)
            } else {
                val added = containers(event.quantity, capacity)
                expected = if (level <= 0) added else expected + added
                level += event.quantity
            }
            from = max(from ?: event.timestamp, event.timestamp)
            emit(event.timestamp, level, expected, event)
        }
        drainTo(now)
        if (from != null) emit(now, level, expected, null)
    }

    /**
     * The level and container count after the open container is used up. When the estimate already
     * dropped it, nothing is removed unless [removeOne].
     */
    fun finishContainer(state: ContainerState, capacity: Double?, removeOne: Boolean = false): Pair<Double, Double> {
        val held = containers(state.level, capacity)
        val dropped = capacity != null && held < state.expected
        val left = if (dropped && !removeOne) held else max(0.0, held - 1)
        return left * (capacity ?: 1.0) to left
    }

    /** The level of [count] containers entered when the first was opened earlier and used since. */
    fun backdatedLevel(count: Double, capacity: Double, used: Double): Double =
        max(0.0, count * capacity - min(used, capacity))

    /** Exact stock over time, ending at the current level. */
    fun exactHistory(events: List<StockAdjustment>, records: List<MedicationHistory>, now: Long): List<StockPoint> {
        val first = events.minOfOrNull { it.timestamp } ?: return emptyList()
        val taken = records.filter { it.consumption > 0 && !it.exempt && (it.takenTime ?: 0) > first }
        val steps = events.sortedBy { it.id }.map { it.timestamp to (it as Any) } +
            taken.map { it.takenTime!! to (it as Any) }
        var level = 0.0
        val points = steps.sortedBy { it.first }.map { (time, step) ->
            when (step) {
                is StockAdjustment -> {
                    level = if (step.isCount) step.quantity else level + step.quantity
                    StockPoint(time, level, step)
                }

                else -> {
                    level -= (step as MedicationHistory).consumption
                    StockPoint(time, level)
                }
            }
        }
        // Changes to older records show up as a correction at the end.
        return points + StockPoint(now, exactLevel(events, records))
    }
}
