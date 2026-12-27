// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.ui.viewmodel

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import me.juliana.hellomeds.data.model.TrackingDayEvents
import me.juliana.hellomeds.ui.test.testEventWithMedication
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TrackingDayTest {

    @Test
    fun `every value carries the events of its own date during a switch`() = runTest {
        val yesterday = LocalDate(2025, 6, 14)
        val today = LocalDate(2025, 6, 15)
        val eventsByDate = mapOf(
            yesterday to TrackingDayEvents(listOf(testEventWithMedication()), emptyList(), emptyList()),
            today to TrackingDayEvents(
                emptyList(),
                emptyList(),
                emptyList(),
                overdue = listOf(testEventWithMedication()),
            ),
        )
        val selectedDate = MutableStateFlow(yesterday)
        val days = mutableListOf<TrackingDay>()

        val job = launch {
            trackingDays(selectedDate) { date ->
                flow {
                    delay(500)
                    emit(eventsByDate.getValue(date))
                }
            }.collect { days += it }
        }
        advanceUntilIdle()
        selectedDate.value = today
        advanceUntilIdle()
        job.cancel()

        assertEquals(listOf(yesterday, today), days.map { it.date })
        days.forEach { assertEquals(eventsByDate.getValue(it.date), it.events) }
    }
}
