// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import kotlin.test.Test
import kotlin.test.assertEquals

class StockMathTest {

    private fun count(id: Int, quantity: Double, time: Long = id.toLong(), stated: Double? = null) = StockAdjustment(
        id = id,
        medicationId = 1,
        quantity = quantity,
        timestamp = time,
        adjustmentType = StockAdjustmentType.MANUAL_CORRECTION.value,
        statedContainers = stated,
    )

    private fun refill(id: Int, quantity: Double, time: Long = id.toLong()) =
        count(id, quantity, time).copy(adjustmentType = StockAdjustmentType.REFILL.value)

    private fun taken(dose: Double = 1.0, covered: Double = 0.0, exempt: Boolean = false) = MedicationHistory(
        medicationId = 1,
        scheduledTime = 1,
        takenTime = 1,
        scheduledDose = dose,
        actualDose = dose,
        status = MedicationHistory.STATUS_TAKEN,
        covered = covered,
        exempt = exempt,
    )

    private fun MedicationHistory.undone() = answered(MedicationHistory.STATUS_UNLOGGED, null, null)
    private fun MedicationHistory.retaken() = answered(MedicationHistory.STATUS_TAKEN, 2, 1.0)

    @Test
    fun exactLevel_followsTheLogAroundACount() {
        val events = listOf(count(1, 10.0))
        fun level(record: MedicationHistory) = StockMath.exactLevel(events, listOf(record))

        assertEquals(9.0, level(taken()))
        // Counted while taken: the count includes it, so unmarking gives it back.
        val counted = taken(covered = 1.0)
        assertEquals(10.0, level(counted))
        assertEquals(11.0, level(counted.undone()))
        assertEquals(10.0, level(counted.undone().retaken()))
        assertEquals(9.0, level(counted.answered(counted.status, 1, 2.0)))
        // Recorded by the app for a time before the count: undoing changes nothing.
        val exempt = taken(covered = 1.0, exempt = true)
        assertEquals(10.0, level(exempt))
        assertEquals(10.0, level(exempt.undone()))
        assertEquals(9.0, level(exempt.undone().retaken()))
    }

    @Test
    fun exactLevel_usesTheLatestCountAndLaterRefills() {
        // The second count was typed with a clock set back, and still wins.
        val events = listOf(count(1, 10.0, time = 100), count(2, 5.0, time = 50), refill(3, 30.0, time = 60))
        assertEquals(35.0, StockMath.exactLevel(events, emptyList()))
    }

    @Test
    fun containers_drainByScheduleAndSurviveEvents() {
        val daily = (1..40).map { DoseAt(it * 10L, 1.0) }
        fun state(vararg events: StockAdjustment, now: Long) =
            StockMath.containerState(events.toList(), 10.0, daily, now)

        // Exactly on a boundary: one full container has been used.
        assertEquals(10.0, state(count(1, 20.0, time = 0, stated = 2.0), now = 100).level)
        // A refill after running empty starts over, without the days in between.
        assertEquals(
            ContainerState(level = 8.0, expected = 1.0),
            state(count(1, 10.0, time = 0, stated = 1.0), refill(2, 10.0, time = 200), now = 220),
        )
        // Rounding noise must not count as another container.
        assertEquals(1.0, StockMath.containers(10.000001, 10.0))
    }

    @Test
    fun finishingAContainer_removesItOnlyOnce() {
        fun finish(level: Double, expected: Double, removeOne: Boolean = false) =
            StockMath.finishContainer(ContainerState(level, expected), 10.0, removeOne).second

        // Finished early: the estimate still holds both.
        assertEquals(1.0, finish(level = 12.0, expected = 2.0))
        // The estimate already used the first one up.
        assertEquals(1.0, finish(level = 8.0, expected = 2.0))
        assertEquals(0.0, finish(level = 8.0, expected = 2.0, removeOne = true))
        assertEquals(0.0, finish(level = 0.0, expected = 1.0))
    }
}
