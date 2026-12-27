// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.createSchedule
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.model.enums.CycleType
import me.juliana.hellomeds.data.toEpochMillis
import kotlin.test.Test
import kotlin.test.assertEquals

class CycleTransitionPlannerTest {

    private val zone = TimeZone.of("Europe/Berlin")

    private fun date(day: Int, month: Int = 3) = LocalDate(2026, month, day)

    private fun cyclic(active: Int = 21, breakDays: Int = 7, start: LocalDate = date(1)) = createMedication(
        cycleType = CycleType.CYCLIC,
        cycleDaysActive = active,
        cycleDaysBreak = breakDays,
        cycleStartDate = start,
    )

    private fun schedule(start: LocalDate = date(1, 1), end: LocalDate? = null) = createSchedule(
        startDate = start.toEpochMillis(tz = zone),
        endDate = end?.toEpochMillis(tz = zone),
        originTimeZone = zone.id,
    )

    private fun find(
        medication: Medication,
        schedule: Schedule = schedule(),
        from: Long = date(1).toEpochMillis(tz = zone),
        to: Long = date(30).toEpochMillis(tz = zone),
    ) = CycleTransitionPlanner.findTransitions(listOf(medication), listOf(schedule), from, to, zone)
        .map { it.type to it.date }

    @Test
    fun startAndBreakDaysOf21And7() {
        assertEquals(
            listOf(
                CycleTransitionType.START to date(1),
                CycleTransitionType.END to date(22),
                CycleTransitionType.START to date(29),
            ),
            find(cyclic()),
        )
    }

    @Test
    fun continuousCycleOnlyStarts() {
        assertEquals(
            listOf(CycleTransitionType.START to date(1), CycleTransitionType.START to date(29)),
            find(cyclic(active = 28, breakDays = 0)),
        )
    }

    @Test
    fun onlyDatesCoveredByASchedule() {
        assertEquals(
            listOf(CycleTransitionType.END to date(22)),
            find(cyclic(), schedule(start = date(2), end = date(22))),
        )
    }
}
