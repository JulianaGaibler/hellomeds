// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.model.enums.TimeZoneMode
import me.juliana.hellomeds.data.model.enums.UnloggedDoseAction
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The invariants of dose identity and versioned definitions, on a real database. */
class DoseTrackingTest {

    private val app = TrackingHarness()

    @AfterTest
    fun close() = app.database.close()

    private fun march(day: Int) = LocalDate(2026, 3, day)

    /** A daily 08:00 dose created on March 1 before it was due. Times shown are UTC, so 07:00. */
    private suspend fun dailyDose(): Int {
        app.travel(march(1), "06:00")
        return app.daily(app.medication(), march(1))
    }

    @Test
    fun movingTheTimeAfterLogging_keepsOneDosePerDay() = runTest {
        val id = dailyDose()
        app.travel(march(2), "08:05")
        app.log.markAsTaken(app.day(march(2)).single(), 1.0)

        app.travel(march(2), "09:00")
        app.edit(id) { it.copy(timeOfDay = "21:00") }
        app.travel(march(5), "23:00")
        app.resolver.resolve()

        assertEquals(listOf("07:00 1 TAKEN"), app.shown(march(2)))
        assertEquals(listOf("20:00 1 AUTO_SKIPPED"), app.shown(march(3)))
    }

    @Test
    fun pastDays_doNotChangeWithTheSchedule() = runTest {
        val id = dailyDose()
        app.travel(march(4), "07:00") // Before today's dose, so nothing is due and recorded yet.
        val before = app.shown(march(2))

        app.edit(id) { it.copy(timeOfDay = "12:00", dose = 2.0) }
        assertEquals(before, app.shown(march(2)))
        assertEquals(listOf("11:00 2 PENDING"), app.shown(march(4)), "Not due yet, so the new one takes today")

        app.edit(id) { it.copy(isArchived = true) }
        assertEquals(before, app.shown(march(2)))
        assertEquals(emptyList(), app.shown(march(4)))

        app.travel(march(6), "07:00")
        app.edit(id) { it.copy(isArchived = false) }
        assertEquals(emptyList(), app.shown(march(5)), "Archived days stay empty")
        assertEquals(listOf("11:00 2 PENDING"), app.shown(march(6)))
    }

    @Test
    fun aDueDose_keepsTheOldDefinition() = runTest {
        val id = dailyDose()
        app.travel(march(2), "10:00")

        app.edit(id) { it.copy(timeOfDay = "21:00") }

        assertEquals(listOf("07:00 1 PENDING"), app.shown(march(2)))
        assertEquals(listOf("20:00 1 PENDING"), app.shown(march(3)))
    }

    @Test
    fun aDueDose_canMoveToTheNewTime() = runTest {
        val id = dailyDose()
        app.travel(march(2), "10:00")
        val change = DefinitionChange(app.schedule(id).medicationId, listOf(id), { it.copy(timeOfDay = "21:00") })
        val today = app.editor.dueDoses(change).single { it.isToday }

        app.editor.apply(change, mapOf(today.key to DueDoseChoice.NOT_YET))

        assertEquals(true, today.canMoveToNewTime)
        assertEquals(listOf("20:00 1 PENDING"), app.shown(march(2)))
    }

    @Test
    fun answeringADueDose_recordsItOnce() = runTest {
        val id = dailyDose()
        app.travel(march(2), "07:00") // Yesterday's dose is 23h old, today's is not due.
        val change = DefinitionChange(app.schedule(id).medicationId, listOf(id), { it.copy(dose = 2.0) })
        val yesterday = app.editor.dueDoses(change).single()

        app.editor.apply(change, mapOf(yesterday.key to DueDoseChoice.TAKEN))

        assertEquals(listOf("07:00 1 TAKEN"), app.shown(march(1)))
        assertEquals(listOf("07:00 2 PENDING"), app.shown(march(2)))
    }

    @Test
    fun archivingWithADueDose_neverRecordsItLater() = runTest {
        val id = dailyDose()
        app.travel(march(2), "10:00")

        app.edit(id) { it.copy(isArchived = true) }
        app.travel(march(6), "10:00")
        app.resolver.resolve()

        // March 1 was over a day old at the change, so it resolves. Today's dose was only due.
        assertEquals(MedicationHistory.STATUS_AUTO_SKIPPED, app.history.findByDose(1, march(1))?.status)
        assertEquals(MedicationHistory.STATUS_UNLOGGED, app.history.findByDose(1, march(2))?.status)
        assertNull(app.history.findByDose(1, march(3)))
    }

    @Test
    fun aDoseBeforeTheScheduleExisted_isLoggableButNeverAutoRecorded() = runTest {
        app.travel(march(2), "12:00")
        app.daily(app.medication(createMedication().copy(unloggedDoseAction = UnloggedDoseAction.TAKE)), march(2))
        assertEquals(listOf("07:00 1 PENDING"), app.shown(march(2)))

        app.travel(march(4), "12:00")
        app.resolver.resolve()

        assertEquals(listOf("07:00 1 AUTO_TAKEN"), app.shown(march(3)))
        assertNull(app.history.findByDose(1, march(2)))
    }

    @Test
    fun zoneChanges_neverRepeatAFixedZoneDate() = runTest {
        app.travel(march(1), "06:00")
        val medication = app.medication(
            createMedication(timeZoneMode = TimeZoneMode.FIXED, anchorTimeZone = "Pacific/Auckland"),
        )
        val id = app.daily(medication, march(1))
        app.travel(march(2), "12:00")
        app.resolver.resolve()
        val auckland = TimeZone.of("Pacific/Auckland")
        app.nowMs = app.at(march(3), "09:00", auckland)
        app.log.markAsTaken(app.day(march(2)).single { it.doseDate == march(3) }, 1.0)

        // Re-anchoring far to the west puts March 3 in the future again.
        app.editor.apply(
            DefinitionChange(medication, medication = { it.copy(anchorTimeZone = "Pacific/Honolulu") }),
        )

        assertEquals(march(4), app.schedule(id).fromDate)
    }

    /** Every run of the same seed replays the same actions, so a failure names its seed. */
    @Test
    fun randomSequences_keepOneRecordPerDoseAndResolveIdempotently() = runTest {
        repeat(40) { seed ->
            val random = Random(seed)
            val run = TrackingHarness()
            run.travel(march(1), "06:00")
            val medication = run.medication(
                createMedication().copy(unloggedDoseAction = UnloggedDoseAction.entries.random(random)),
            )
            val id = run.daily(medication, march(1))
            val undone = mutableSetOf<LocalDate>()
            var date = march(1)

            repeat(25) { step ->
                when (random.nextInt(8)) {
                    0 -> date = date.plus(1, DateTimeUnit.DAY)
                    1 -> run.day(date).firstOrNull()?.let {
                        run.log.markAsTaken(it, 1.0)
                        undone -= date
                    }

                    2 -> run.day(date).firstOrNull()?.let {
                        run.log.markAsSkipped(it)
                        undone -= date
                    }

                    3 -> run.day(date).firstOrNull { it.historyRecord != null }?.let {
                        run.log.deleteHistoryRecord(it)
                        undone += date
                    }

                    4 -> run.edit(id) { it.copy(timeOfDay = listOf("06:00", "08:00", "21:00").random(random)) }
                    5 -> run.edit(id) { it.copy(isArchived = !it.isArchived) }
                    6 -> run.zone = TimeZone.of(
                        listOf("Europe/Berlin", "Asia/Tokyo", "America/New_York").random(random),
                    )
                    else -> run.resolver.resolve(confirmed = true)
                }
                run.nowMs = maxOf(run.nowMs, run.at(date, "09:00")) + step
            }

            run.resolver.resolve(confirmed = true)
            val once = run.records()
            run.resolver.resolve(confirmed = true)

            assertEquals(once, run.records(), "seed $seed: resolving again changed records")
            assertEquals(once.size, once.map { it.doseDate }.toSet().size, "seed $seed: two records for one dose")
            val statuses = once.associate { it.doseDate to it.status }
            undone.forEach {
                assertEquals(MedicationHistory.STATUS_UNLOGGED, statuses[it], "seed $seed: undone $it came back")
            }
            run.database.close()
        }
    }

    @Test
    fun crossingTheDateLine_neitherRepeatsNorBackfillsADose() = runTest {
        app.zone = TimeZone.of("Pacific/Auckland")
        app.travel(march(2), "12:00") // After today's dose, which is before the schedule existed.
        val medication = app.medication()
        app.daily(medication, march(2))
        app.travel(march(4), "12:00")
        app.resolver.resolve()

        app.zone = TimeZone.of("Pacific/Honolulu") // Local time jumps back to March 3.
        app.resolver.resolve()
        app.travel(march(6), "12:00")
        app.resolver.resolve()

        // March 2 stays unrecorded however the cutoff reads in the new zone.
        assertEquals(listOf(march(3), march(4), march(5)), app.records().map { it.doseDate })
    }

    @Test
    fun aDoseInADaylightSavingGapOrOverlap_isRecordedOnce() = runTest {
        for ((first, last) in listOf(march(28) to march(30), LocalDate(2026, 10, 24) to LocalDate(2026, 10, 26))) {
            val run = TrackingHarness()
            run.travel(first, "00:00")
            val medication = run.medication()
            run.daily(medication, first, time = "02:30")
            run.travel(last.plus(2, DateTimeUnit.DAY), "12:00")
            run.resolver.resolve()
            run.resolver.resolve()

            assertEquals(
                listOf(first, first.plus(1, DateTimeUnit.DAY), last, last.plus(1, DateTimeUnit.DAY)),
                run.history.getByMedicationIdSync(medication).mapNotNull { it.doseDate }.sorted(),
            )
            run.database.close()
        }
    }

    @Test
    fun aFixedZoneDoseAheadOfTheDevice_showsTodayAndCountsOnItsOwnDate() = runTest {
        app.zone = TimeZone.currentSystemDefault()
        app.travel(march(1), "00:00")
        val medication = app.medication(
            createMedication(timeZoneMode = TimeZoneMode.FIXED, anchorTimeZone = "Pacific/Kiritimati"),
        )
        // 01:00 there on March 3 is still March 2 on the device.
        app.daily(medication, march(1), time = "01:00")
        app.travel(march(2), "23:59")

        val today = app.log.getEventsForDateWithMedication(march(2), isToday = true).first()

        assertEquals(true, today.pending.any { it.event.doseDate == march(3) })
        assertEquals(listOf(march(2)), app.projector.projectDates(march(2), march(2)).map { it.doseDate })
    }

    /** What both platforms' alarm reconcilers ask: is a dose still due at this time, and what is next. */
    @Test
    fun alarmQueries_followUndoAndTimeChanges() = runTest {
        app.zone = TimeZone.currentSystemDefault()
        app.travel(march(1), "06:00")
        val medication = app.medication()
        val id = app.daily(medication, march(1))
        val eight = app.at(march(1), "08:00")
        suspend fun dueAtEight() = app.projector.getPendingEventsAtTime(eight).size

        app.travel(march(1), "09:00")
        app.log.markAsTaken(app.day(march(1)).single(), 1.0)
        assertEquals(0, dueAtEight())
        app.log.deleteHistoryRecord(app.day(march(1)).single())
        assertEquals(1, dueAtEight(), "Undone within a day, so its reminder stays")

        // A due dose keeps its time, so a snoozed reminder still finds it.
        app.edit(id) { it.copy(timeOfDay = "21:00") }
        assertEquals(1, dueAtEight())
        assertEquals(app.at(march(2), "21:00"), app.projector.findNextPendingEvent(app.nowMs)?.scheduledTime)

        app.travel(march(2), "09:00")
        assertEquals(0, dueAtEight(), "Undone over a day ago, so it never notifies")
    }

    private suspend fun TrackingHarness.records() = history
        .getForProjection(march(1), LocalDate(2026, 4, 30), 0, Long.MAX_VALUE)
        .sortedBy { it.doseDate }
}
