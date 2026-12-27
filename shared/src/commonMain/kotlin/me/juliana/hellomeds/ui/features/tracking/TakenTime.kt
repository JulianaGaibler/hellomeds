// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.ui.features.tracking

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.model.ProjectedEvent
import kotlin.time.Instant

private const val EARLY_MINUTES = 4 * 60
private const val DAY_MINUTES = 24 * 60

/** The day a picked [time] most likely means: its occurrence from 4h before the dose to 20h after. */
internal fun defaultTakenDate(scheduled: LocalDateTime, time: LocalTime): LocalDate {
    val scheduledMinute = scheduled.hour * 60 + scheduled.minute
    val offset = time.hour * 60 + time.minute - scheduledMinute
    val days = when {
        offset < -EARLY_MINUTES -> 1
        offset >= DAY_MINUTES - EARLY_MINUTES -> -1
        else -> 0
    }
    return scheduled.date.plus(days, DateTimeUnit.DAY)
}

/**
 * The moment a dose was taken, from the picked [time] and [pickedDate]. Without a picked date, an
 * unchanged time keeps the logged day, and anything else gets [defaultTakenDate].
 */
internal fun takenAt(
    event: ProjectedEvent,
    time: LocalTime,
    pickedDate: LocalDate?,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): LocalDateTime {
    fun local(millis: Long) = Instant.fromEpochMilliseconds(millis).toLocalDateTime(zone)
    val logged = event.historyRecord?.takenTime?.let(::local)
        ?.takeIf { it.hour == time.hour && it.minute == time.minute }
    val date = pickedDate ?: logged?.date ?: defaultTakenDate(local(event.scheduledTime), time)
    return LocalDateTime(date, time)
}

internal fun LocalDateTime.isAfter(nowMillis: Long, zone: TimeZone = TimeZone.currentSystemDefault()): Boolean =
    toInstant(zone).toEpochMilliseconds() > nowMillis
