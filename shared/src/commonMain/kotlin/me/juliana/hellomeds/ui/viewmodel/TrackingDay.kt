// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.ui.viewmodel

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.datetime.LocalDate
import me.juliana.hellomeds.data.model.TrackingDayEvents

/**
 * The events of one day, together with the day they belong to.
 *
 * The lists are published as one value. Collected separately they can mix two days
 * during a date switch, which gives the list duplicate keys.
 */
data class TrackingDay(val date: LocalDate, val events: TrackingDayEvents)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun trackingDays(
    selectedDate: Flow<LocalDate>,
    events: (LocalDate) -> Flow<TrackingDayEvents>,
): Flow<TrackingDay> = selectedDate.flatMapLatest { date ->
    events(date).map { TrackingDay(date, it) }
}
