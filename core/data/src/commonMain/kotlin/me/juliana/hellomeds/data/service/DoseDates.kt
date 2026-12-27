// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * The dose date of a record written before dose dates existed. The schedule may have followed its
 * origin zone or the device zone, so the one where [scheduledTime] matches [timeOfDay] wins.
 */
fun deriveDoseDate(
    scheduledTime: Long,
    timeOfDay: String?,
    originTimeZone: String?,
    deviceZone: TimeZone = TimeZone.currentSystemDefault(),
): LocalDate {
    val instant = Instant.fromEpochMilliseconds(scheduledTime)
    val origin = originTimeZone?.let { runCatching { TimeZone.of(it) }.getOrNull() }
    val time = timeOfDay?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
    val match = listOfNotNull(origin, deviceZone).firstOrNull { instant.toLocalDateTime(it).time == time }
    return instant.toLocalDateTime(match ?: origin ?: deviceZone).date
}
