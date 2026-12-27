// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.backup.CountingReconciler
import me.juliana.hellomeds.data.repository.MedicationRepository
import me.juliana.hellomeds.data.model.enums.CycleType
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.model.enums.UnloggedDoseAction
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class StockTrackingTest {

    private val mar1 = LocalDate(2026, 3, 1)
    private fun day(n: Int) = mar1.plus(n - 1, DateTimeUnit.DAY)

    private suspend fun TrackingHarness.tracked(id: Int): Medication = medications.getByIdSync(id)!!

    private suspend fun TrackingHarness.total(id: Int): Double = reader.level(tracked(id)).total

    private suspend fun TrackingHarness.enable(
        id: Int,
        quantity: Double,
        precision: TrackingPrecision = TrackingPrecision.EXACT,
        capacity: Double? = null,
        threshold: Double? = null,
        openedAt: Long? = null,
        reminder: Boolean = false,
    ) = stock.enableStockTracking(
        tracked(id),
        precision,
        quantity,
        threshold,
        capacity,
        null,
        depletionReminderEnabled = reminder,
        containerStartedAt = openedAt,
    )

    @Test
    fun logUndoAndAutoRecordInAnyOrder_keepStockEqualToTheModel() = runTest {
        repeat(20) { seed ->
            val app = TrackingHarness()
            val random = Random(seed)
            app.travel(day(1), "00:00")
            val med = app.medication(createMedication().copy(unloggedDoseAction = UnloggedDoseAction.TAKE))
            app.daily(med, day(1))
            app.enable(med, 100.0)
            var expected = 100.0
            // What each day's dose currently takes out of stock.
            val taken = mutableMapOf<LocalDate, Boolean>()
            var today = 2

            repeat(30) {
                when (random.nextInt(4)) {
                    0 -> today += 1
                    1 -> app.resolver.resolve(confirmed = true)
                    else -> {
                        app.travel(day(today), "12:00")
                        val date = day(random.nextInt(maxOf(1, today - 3), today + 1))
                        val event = app.day(date).single()
                        if (random.nextBoolean()) {
                            app.log.markAsTaken(event, 1.0)
                        } else {
                            app.log.deleteHistoryRecord(event)
                        }
                    }
                }
                app.travel(day(today), "12:00")
            }
            app.resolver.resolve(confirmed = true)
            app.history.getByMedicationIdSync(med).forEach { record ->
                taken[record.doseDate!!] = record.consumption > 0
            }
            expected -= taken.values.count { it }
            assertEquals(expected, app.total(med), "seed $seed")
        }
    }

    @Test
    fun aCount_includesWhatCameBefore() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication(createMedication().copy(unloggedDoseAction = UnloggedDoseAction.TAKE))
        app.daily(med, day(1))
        app.enable(med, 30.0)
        app.travel(day(3), "12:00")
        app.log.markAsTaken(app.day(day(3)).single(), 1.0)
        app.stock.recordCorrection(med, 20.0)

        // Days 1 and 2 are recorded now, for times the count already includes.
        app.resolver.resolve(confirmed = true)
        assertEquals(20.0, app.total(med))
        app.log.deleteHistoryRecord(app.day(day(1)).single())
        assertEquals(20.0, app.total(med))
        // Unmarking a dose logged before the count gives it back.
        app.log.deleteHistoryRecord(app.day(day(3)).single())
        assertEquals(21.0, app.total(med))
    }

    @Test
    fun containers_drainByScheduleAndAlertOnce() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        // Opened five days ago, and the schedule is added afterwards.
        app.enable(
            med,
            quantity = 2.0,
            precision = TrackingPrecision.ESTIMATED,
            capacity = 10.0,
            threshold = 1.0,
            openedAt = app.at(day(1).plus(-5, DateTimeUnit.DAY), "00:00"),
        )
        app.daily(med, day(1).plus(-5, DateTimeUnit.DAY))
        app.alerts.reconcile()
        assertEquals(15.0, app.reader.level(app.tracked(med)).doses)

        app.travel(day(5), "12:00")
        app.alerts.reconcile()
        app.alerts.reconcile()
        assertEquals(1.0, app.total(med))
        assertEquals(listOf("low 1"), app.alerted)

        // The estimate already dropped the first container, so finishing it keeps the other.
        app.stock.recordContainerDepleted(med)
        assertEquals(1.0, app.total(med))
        app.stock.recordRefill(med, 2.0)
        assertEquals(3.0, app.total(med))
        assertEquals(listOf("low 1", "low gone"), app.alerted)
    }

    @Test
    fun undoingADoseACountIncludes_changesNothingUntilItIsTakenAgain() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication(createMedication().copy(unloggedDoseAction = UnloggedDoseAction.TAKE))
        app.daily(med, day(1))
        app.enable(med, 30.0)
        app.travel(day(6), "12:00")
        app.stock.recordCorrection(med, 20.0)
        app.resolver.resolve(confirmed = true)
        assertEquals(20.0, app.total(med))

        app.log.deleteHistoryRecord(app.day(day(2)).single())
        assertEquals(20.0, app.total(med))
        app.log.markAsTaken(app.day(day(2)).single(), 1.0)
        assertEquals(19.0, app.total(med))
        // Changing the amount of an included dose moves stock by the difference.
        val included = app.day(day(3)).single().historyRecord!!
        app.log.updateTaken(included.id, 2.0, included.takenTime!!)
        assertEquals(18.0, app.total(med))

        // A count made while the clock was far ahead does not swallow later doses for good.
        app.travel(day(30), "12:00")
        app.stock.recordCorrection(med, 50.0)
        app.travel(day(8), "12:00")
        app.resolver.resolve(confirmed = true)
        app.travel(day(10), "12:00")
        app.resolver.resolve(confirmed = true)
        assertEquals(49.0, app.total(med))
    }

    @Test
    fun aRefill_replacesAContainerStartThatStillWaitsForASchedule() = runTest {
        val app = TrackingHarness()
        app.travel(day(10), "00:00")
        val med = app.medication()
        app.enable(med, 2.0, TrackingPrecision.ESTIMATED, capacity = 10.0, openedAt = app.at(day(5), "00:00"))
        app.stock.recordRefill(med, 1.0)
        app.daily(med, day(5))
        app.alerts.reconcile()

        assertEquals(30.0, app.reader.level(app.tracked(med)).doses)
    }

    @Test
    fun aBlockedAlert_isPostedOnceNotificationsAreAllowed() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        app.presenter.allowed = false
        app.enable(med, 3.0, threshold = 5.0)
        app.presenter.allowed = true
        app.alerts.reconcile()
        app.alerts.reconcile()

        assertEquals(listOf("low 3"), app.alerted)
    }

    @Test
    fun theAlertScheduledAhead_movesWithTheStockAndIsNotRepeated() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        app.presenter.schedulesAhead = true
        val med = app.medication()
        app.daily(med, day(1))
        app.enable(med, 2.0, TrackingPrecision.ESTIMATED, capacity = 10.0, threshold = 1.0)
        // The tenth dose leaves one container.
        assertEquals(app.at(day(10), "08:00"), app.presenter.crossing)
        app.stock.recordRefill(med, 1.0)
        assertEquals(app.at(day(20), "08:00"), app.presenter.crossing)

        // The system showed it while the app was closed.
        app.travel(day(21), "12:00")
        app.alerts.reconcile()
        assertEquals(emptyList(), app.alerted)
        assertEquals(true, app.tracked(med).lowStockAlertSent)
    }

    @Test
    fun runOut_isTheDayOfTheDoseThatEmptiesStock() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        app.daily(med, day(1), dose = 2.0)
        app.enable(med, 9.0)

        // Two a day from 9 runs out with the fifth dose.
        assertEquals(day(5), app.stock.calculateStockStatus(app.tracked(med)).runOutDate)
    }

    @Test
    fun theGraph_stepsThroughCountsAndEndsAtTheShownStock() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        app.daily(med, day(1))
        app.enable(med, 30.0)
        app.travel(day(1), "08:00")
        app.log.markAsTaken(app.day(day(1)).single(), 1.0)
        app.travel(day(3), "07:00")
        app.stock.recordCorrection(med, 20.0)
        app.travel(day(3), "08:00")
        app.log.markAsTaken(app.day(day(3)).single(), 1.0)
        app.travel(day(3), "09:00")
        app.stock.recordRefill(med, 10.0)

        val graph = StockMath.exactHistory(
            app.stockEvents.getByMedicationIdSync(med),
            app.history.getByMedicationIdSync(med),
            app.nowMs,
        )

        assertEquals(listOf(30.0, 29.0, 20.0, 19.0, 29.0, 29.0), graph.map { it.level })
        assertEquals(app.total(med), graph.last().level)
    }

    @Test
    fun containers_recountOnACapacityChangeAndRemindByWhatWasLogged() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        app.daily(med, day(1), dose = 2.0)
        app.enable(med, 3.0, TrackingPrecision.ESTIMATED, capacity = 4.0, reminder = true)

        // Logged late, and counted from when it was taken.
        app.travel(day(3), "12:00")
        app.log.markAsTaken(app.day(day(2)).single(), 2.0)
        app.log.markAsTaken(app.day(day(3)).single(), 2.0)
        app.alerts.reconcile()
        assertEquals(emptyList(), app.alerted, "Four units fit the container")
        app.log.markAsTaken(app.day(day(1)).single(), 2.0)
        app.alerts.reconcile()
        assertEquals(listOf("empty 6"), app.alerted)

        app.travel(day(3), "13:00")
        app.stock.recordContainerDepleted(med)
        assertEquals("empty gone", app.alerted.last())

        // Smaller packs: the sealed ones hold less, and so does the open one.
        val before = app.reader.level(app.tracked(med))
        app.stock.updatePackagingQuantity(med, 2.0)
        val after = app.reader.level(app.tracked(med))
        assertEquals(before.sealed, after.sealed)
        assertEquals(before.sealed * 2.0 + minOf(before.openRemaining!!, 2.0), after.doses)

        val graph = StockMath.containerHistory(
            app.stockEvents.getByMedicationIdSync(med),
            2.0,
            app.reader.uses(app.tracked(med), app.stockEvents.getByMedicationIdSync(med)),
            app.nowMs,
        )
        assertEquals(after.doses, graph.last().level)
    }

    @Test
    fun runOut_skipsCycleBreaks() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication(
            createMedication(
                cycleType = CycleType.CYCLIC,
                cycleDaysActive = 2,
                cycleDaysBreak = 2,
                cycleStartDate = day(1),
            ),
        )
        app.daily(med, day(1))
        app.enable(med, 5.0)

        // Taken on days 1, 2, 5, 6 and 9.
        assertEquals(day(9), app.stock.calculateStockStatus(app.tracked(med)).runOutDate)
    }

    @Test
    fun anAlertGoesAway_withItsThresholdOrItsMedication() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        app.enable(med, 3.0, threshold = 5.0)
        app.stock.updateLowStockThreshold(med, null)
        assertEquals(listOf("low 3", "low gone"), app.alerted)

        app.stock.updateLowStockThreshold(med, 5.0)
        app.alerted.clear()
        val repository = MedicationRepository(
            app.medications,
            app.schedules,
            app.transactions,
            CountingReconciler(),
            app.editor,
            app.alerts,
        )
        repository.delete(app.tracked(med))
        assertEquals(listOf("low gone", "empty gone"), app.alerted)
    }

    @Test
    fun recreatingASchedule_doesNotDrainContainersTwice() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        val old = app.daily(med, day(1))
        app.enable(med, 2.0, TrackingPrecision.ESTIMATED, capacity = 10.0)
        app.travel(day(4), "00:00")
        app.edit(old) { it.copy(isArchived = true, deletedAt = app.nowMs) }
        app.daily(med, day(1))

        app.travel(day(5), "12:00")
        // Three days of the old schedule, then two of the new one.
        assertEquals(15.0, app.reader.level(app.tracked(med)).doses)
    }

    @Test
    fun clearingHistoryThenLoggingLate_takesOnlyTheNewDoseFromStock() = runTest {
        val app = TrackingHarness()
        app.travel(day(1), "00:00")
        val med = app.medication()
        app.daily(med, day(1))
        app.enable(med, 30.0)
        app.travel(day(2), "12:00")
        app.log.markAsTaken(app.day(day(1)).single(), 1.0)
        app.stock.recordRefill(med, 10.0)

        val clearer = MedicationDataClearer(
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
        )
        clearer.clear(med, clearHistory = true, clearStock = false, range = ClearRange.OLDER_THAN_24_HOURS)
        assertEquals(39.0, app.total(med))
        app.log.markAsTaken(app.day(day(2)).single(), 1.0)
        assertEquals(38.0, app.total(med))
        app.log.deleteHistoryRecord(app.day(day(2)).single())
        assertEquals(39.0, app.total(med))
    }
}
