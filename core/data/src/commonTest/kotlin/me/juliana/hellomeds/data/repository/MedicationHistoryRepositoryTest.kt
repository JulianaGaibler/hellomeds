// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.repository

import kotlinx.coroutines.test.runTest
import me.juliana.hellomeds.data.backup.FakeHistoryDao
import me.juliana.hellomeds.data.backup.FakeMedicationDao
import me.juliana.hellomeds.data.backup.FakeScheduleDao
import me.juliana.hellomeds.data.backup.FakeStockAdjustmentDao
import me.juliana.hellomeds.data.backup.FakeTransactionRunner
import me.juliana.hellomeds.data.backup.NoOpDepletionChecker
import me.juliana.hellomeds.data.backup.NoOpLowStockChecker
import me.juliana.hellomeds.data.backup.NoOpReconciler
import me.juliana.hellomeds.data.createHistory
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.createProjectedEvent
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.service.ScheduleProjector
import me.juliana.hellomeds.data.service.StockPredictionEngine
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MedicationHistoryRepositoryTest {

    private lateinit var historyDao: FakeHistoryDao
    private lateinit var medicationDao: FakeMedicationDao
    private lateinit var scheduleDao: FakeScheduleDao
    private lateinit var stockAdjustmentDao: FakeStockAdjustmentDao
    private lateinit var stockTrackingRepository: StockTrackingRepository
    private lateinit var repository: MedicationHistoryRepository

    @BeforeTest
    fun setup() {
        historyDao = FakeHistoryDao()
        medicationDao = FakeMedicationDao()
        scheduleDao = FakeScheduleDao()
        stockAdjustmentDao = FakeStockAdjustmentDao()

        val transactionRunner = FakeTransactionRunner()

        stockTrackingRepository = StockTrackingRepository(
            medicationDao = medicationDao,
            stockAdjustmentDao = stockAdjustmentDao,
            transactionRunner = transactionRunner,
            scheduleDao = scheduleDao,
            lowStockNotifier = NoOpLowStockChecker(),
            predictionEngine = StockPredictionEngine(),
            medicationHistoryDao = historyDao,
            depletionReminderNotifier = NoOpDepletionChecker(),
        )

        repository = MedicationHistoryRepository(
            historyDao = historyDao,
            medicationDao = medicationDao,
            scheduleDao = scheduleDao,
            transactionRunner = transactionRunner,
            projector = ScheduleProjector(scheduleDao, historyDao, medicationDao),
            stockTrackingRepository = stockTrackingRepository,
            reconciler = NoOpReconciler(),
            lowStockNotifier = NoOpLowStockChecker(),
            depletionReminderNotifier = NoOpDepletionChecker(),
        )
    }

    @Test
    fun markAsSkipped_overATakenRecord_clearsDoseAndTakenTime() = runTest {
        medicationDao.insert(createMedication(id = 1, stockTrackingEnabled = true))
        val event = createProjectedEvent(medicationId = 1, scheduleId = 10, scheduledTime = 1_000_000L, dose = 1.0)
        repository.markAsTaken(event, actualDose = 1.0, takenTime = 2_000_000L)

        repository.markAsSkipped(event)

        val record = historyDao.history.single()
        assertEquals(MedicationHistory.STATUS_SKIPPED, record.status)
        assertEquals(null, record.actualDose)
        assertEquals(null, record.takenTime)
    }

    // "Double Tap" — duplicate insert becomes update, stock only decremented once.
    @Test
    fun markAsTaken_calledTwice_createsOnlyOneRecord() = runTest {
        val medication = createMedication(id = 1, stockTrackingEnabled = true)
        medicationDao.insert(medication)

        val event = createProjectedEvent(
            medicationId = 1,
            scheduleId = 10,
            scheduledTime = 1_000_000L,
            dose = 1.0,
        )

        // Act: mark as taken twice with the same composite key
        repository.markAsTaken(event, actualDose = 1.0, takenTime = 2_000_000L)
        repository.markAsTaken(event, actualDose = 1.0, takenTime = 3_000_000L)

        // Assert: exactly 1 history record exists
        val records = historyDao.history
        assertEquals(1, records.size, "Should have exactly 1 history record, not 2")

        // Assert: exactly 1 stock adjustment (not double-decremented)
        val adjustments = stockAdjustmentDao.adjustments.filter {
            it.medicationId == 1 && it.adjustmentType == StockAdjustmentType.INTAKE.value
        }
        assertEquals(1, adjustments.size, "Should have exactly 1 stock adjustment, not 2")
    }

    // Undo keeps the row, so the dose cannot be recorded automatically again.
    @Test
    fun undo_keepsTheRowAsUnloggedAndReturnsStock() = runTest {
        medicationDao.insert(
            createMedication(id = 1, stockTrackingEnabled = true, trackingPrecision = TrackingPrecision.EXACT),
        )
        val event = createProjectedEvent(medicationId = 1, scheduleId = 10, scheduledTime = 1_000_000L)
        repository.markAsTaken(event, actualDose = 1.0, takenTime = 2_000_000L)

        // By event, with a record id that a long-lived dialog captured and that no longer matches.
        repository.deleteHistoryRecord(event.copy(historyRecord = createHistory(id = 99999)))

        val record = historyDao.history.single()
        assertEquals(MedicationHistory.STATUS_UNLOGGED, record.status)
        assertEquals(null, record.takenTime)
        assertTrue(stockAdjustmentDao.adjustments.isEmpty())
    }

    @Test
    fun markAsTaken_withoutATime_keepsWhatTheAppRecorded() = runTest {
        val event = createProjectedEvent(medicationId = 1, scheduleId = 10, scheduledTime = 1_000_000L)
        historyDao.insert(
            createHistory(
                scheduleId = 10,
                scheduledTime = 1_000_000L,
                takenTime = 1_000_000L,
                actualDose = 2.0,
                status = MedicationHistory.STATUS_AUTO_TAKEN,
            ),
        )

        repository.markAsTaken(event, actualDose = 1.0)

        val record = historyDao.history.single()
        assertEquals(MedicationHistory.STATUS_TAKEN, record.status)
        assertEquals(1_000_000L, record.takenTime)
        assertEquals(2.0, record.actualDose)
    }
}
