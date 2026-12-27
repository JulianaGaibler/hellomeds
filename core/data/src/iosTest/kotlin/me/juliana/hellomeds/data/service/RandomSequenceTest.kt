// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import me.juliana.hellomeds.data.backup.CountingReconciler
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.model.enums.UnloggedDoseAction
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Random user actions against a model that keeps stock as one number. A failure names its seed,
 * and the same seed replays the same actions.
 */
class RandomSequenceTest {

    private val start = LocalDate(2026, 3, 1)

    private class Run(val app: TrackingHarness, val medication: Int, val random: Random) {
        var stock = 0.0
        var countedAt = 0L

        /** Records the app made for a time a typed number already includes. */
        val exempt = mutableSetOf<Int>()
        val seen = mutableSetOf<Int>()
        val undone = mutableSetOf<Pair<Int, LocalDate>>()

        suspend fun records() = app.history.getByMedicationIdSync(medication)

        fun counted(number: Double) {
            stock = number
            countedAt = app.nowMs
            exempt.clear()
        }

        /** Takes what the resolver wrote into the model. */
        suspend fun resolve() {
            app.resolver.resolve(confirmed = true)
            for (record in records().filter { seen.add(it.id) }) {
                if (record.status != MedicationHistory.STATUS_AUTO_TAKEN) continue
                if (record.scheduledTime!! <= countedAt) exempt += record.id else stock -= record.consumption
            }
        }

        /** Takes, skips or undoes a dose of the last few days. */
        suspend fun answer(today: LocalDate) {
            val date = today.plus(-random.nextInt(4), DateTimeUnit.DAY)
            val event = app.day(date).randomOrNull(random) ?: return
            val before = event.historyRecord
            val key = event.scheduleId to event.doseDate!!
            when (random.nextInt(3)) {
                0 -> app.log.markAsTaken(event, event.dose)
                1 -> app.log.markAsSkipped(event)
                else -> if (before != null) app.log.deleteHistoryRecord(event) else return
            }
            val after = records().single { it.scheduleId == key.first && it.doseDate == key.second }
            seen += after.id
            if (after.status == MedicationHistory.STATUS_UNLOGGED) undone += key else undone -= key
            if (after.id in exempt && after.consumption == 0.0) {
                exempt -= after.id
            } else {
                stock -= after.consumption - (before?.consumption ?: 0.0)
            }
        }
    }

    @Test
    fun anyOrderOfActions_keepsStockAndOneRecordPerDose() = runTest(timeout = 5.minutes) {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val app = TrackingHarness()
            app.travel(start, "06:00")
            val medication = app.medication(
                createMedication().copy(unloggedDoseAction = UnloggedDoseAction.entries.random(random)),
            )
            app.daily(medication, start)
            val run = Run(app, medication, random)
            app.stock.enableStockTracking(
                app.medications.getByIdSync(medication)!!,
                TrackingPrecision.EXACT,
                INITIAL,
                null,
                null,
                null,
            )
            run.counted(INITIAL)
            var today = start

            repeat(STEPS) { step ->
                val schedules = app.schedules.getAllForProjection().filter { it.deletedAt == null }
                val schedule = schedules.randomOrNull(random)
                when (random.nextInt(14)) {
                    0, 1 -> today = today.plus(1 + random.nextInt(2), DateTimeUnit.DAY)
                    2, 3, 4 -> run.answer(today)
                    5 -> run.resolve()
                    6 -> schedule?.let { s ->
                        app.edit(s.id) { it.copy(timeOfDay = listOf("06:00", "08:00", "21:00").random(random)) }
                    }
                    7 -> schedule?.let { s -> app.edit(s.id) { it.copy(dose = 1.0 + random.nextInt(3)) } }
                    8 -> schedule?.let { s -> app.edit(s.id) { it.copy(isArchived = !it.isArchived) } }
                    9 -> {
                        // Delete, or add another.
                        if (schedules.size > 1 || (schedule != null && random.nextBoolean())) {
                            app.edit(schedule!!.id) { it.copy(isArchived = true, deletedAt = app.nowMs) }
                        } else {
                            app.daily(medication, today, time = listOf("07:00", "20:00").random(random))
                        }
                    }
                    10 -> app.zone = TimeZone.of(ZONES.random(random))
                    11 -> {
                        val number = random.nextInt(20, 200).toDouble()
                        if (random.nextBoolean()) {
                            app.stock.recordCorrection(medication, number)
                            run.counted(number)
                        } else {
                            app.stock.recordRefill(medication, number)
                            run.stock += number
                        }
                    }
                    12 -> {
                        MedicationDataClearer(
                            app.medications,
                            app.schedules,
                            app.history,
                            app.stockEvents,
                            app.reader,
                            app.stock,
                            app.transactions,
                            app.resolver,
                            CountingReconciler(),
                            app,
                            { app.zone },
                        ).clear(
                            medication,
                            clearHistory = true,
                            clearStock = random.nextBoolean(),
                            ClearRange.entries.random(random),
                        )
                    }
                    else -> if (random.nextBoolean()) {
                        app.resolver.discardBackfill()
                    } else {
                        app.stock.deleteAllTrackingData(medication)
                        val number = random.nextInt(20, 200).toDouble()
                        app.stock.enableStockTracking(
                            app.medications.getByIdSync(medication)!!,
                            TrackingPrecision.EXACT,
                            number,
                            null,
                            null,
                            null,
                        )
                        run.counted(number)
                    }
                }
                app.nowMs = maxOf(app.nowMs, app.at(today, "09:00")) + step
                val level = app.reader.level(app.medications.getByIdSync(medication)!!).total
                assertEquals(run.stock, level, "seed $seed, step $step")
            }

            run.resolve()
            val once = run.records()
            app.resolver.resolve(confirmed = true)

            assertEquals(once, run.records(), "seed $seed: resolving again changed records")
            val doses = once.map { it.scheduleId to it.doseDate }
            assertEquals(doses.size, doses.toSet().size, "seed $seed: two records for one dose")
            once.filter { it.scheduleId to it.doseDate in run.undone }.forEach {
                assertEquals(
                    MedicationHistory.STATUS_UNLOGGED,
                    it.status,
                    "seed $seed: undone ${it.doseDate} came back",
                )
            }
            assertTrue(app.reader.level(app.medications.getByIdSync(medication)!!).total == run.stock, "seed $seed")
            app.database.close()
        }
    }

    private companion object {
        const val SEEDS = 200
        const val STEPS = 30
        const val INITIAL = 100.0
        val ZONES = listOf("Europe/Berlin", "Asia/Tokyo", "America/New_York", "Pacific/Auckland", "Pacific/Honolulu")
    }
}
