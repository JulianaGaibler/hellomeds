// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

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

    private suspend fun TrackingHarness.records() = history
        .getForProjection(march(1), LocalDate(2026, 4, 30), 0, Long.MAX_VALUE)
        .sortedBy { it.doseDate }
}
