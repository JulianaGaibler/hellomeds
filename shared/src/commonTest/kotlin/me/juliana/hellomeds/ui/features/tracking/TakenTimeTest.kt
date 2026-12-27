// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.ui.features.tracking

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals

class TakenTimeTest {

    private fun date(dose: String, taken: String) =
        defaultTakenDate(LocalDateTime.parse(dose), LocalTime.parse(taken)).toString()

    @Test
    fun aPickedTime_landsFromFourHoursBeforeTheDoseToTwentyAfter() {
        assertEquals("2026-03-10", date("2026-03-10T08:00", "04:00"))
        assertEquals("2026-03-11", date("2026-03-10T08:00", "03:59"))
        assertEquals("2026-03-10", date("2026-03-10T08:00", "23:00"))
        // A late evening dose logged after midnight belongs to the next day.
        assertEquals("2026-03-11", date("2026-03-10T22:00", "00:30"))
        // An early dose taken the evening before.
        assertEquals("2026-03-09", date("2026-03-10T01:00", "23:00"))
    }
}
