// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlin.time.Clock
import me.juliana.hellomeds.data.backup.FakeStock
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import me.juliana.hellomeds.data.backup.CountingReconciler
import me.juliana.hellomeds.data.backup.FakeHistoryDao
import me.juliana.hellomeds.data.backup.FakeMedicationDao
import me.juliana.hellomeds.data.backup.FakeResolverState
import me.juliana.hellomeds.data.backup.FakeScheduleDao
import me.juliana.hellomeds.data.backup.FakeStockAdjustmentDao
import me.juliana.hellomeds.data.backup.SnapshotTransactionRunner
import me.juliana.hellomeds.data.createHistory
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.createSchedule
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.toEpochMillis
import me.juliana.hellomeds.data.util.TimeProvider
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class MedicationDataClearerTest {

    private val mar1 = LocalDate(2025, 3, 1)
    private fun day(n: Int) = mar1.plus(n - 1, DateTimeUnit.DAY)
    private val now = day(20).toEpochMillis("12:00")
    private val time = object : TimeProvider, Clock {
        override fun now() = Instant.fromEpochMilliseconds(now)
    }

    private lateinit var historyDao: FakeHistoryDao
    private lateinit var stockDao: FakeStockAdjustmentDao
    private lateinit var medicationDao: FakeMedicationDao
    private lateinit var state: FakeResolverState
    private lateinit var resolver: UnloggedDoseResolver
    private lateinit var clearer: MedicationDataClearer
    private lateinit var stock: FakeStock

    @BeforeTest
    fun setup() {
        historyDao = FakeHistoryDao()
        stockDao = FakeStockAdjustmentDao()
        val scheduleDao = FakeScheduleDao().apply {
            seed(createSchedule(id = 1, startDate = mar1.toEpochMillis(), timeOfDay = "08:00"))
        }
        medicationDao = FakeMedicationDao().apply {
            seed(createMedication(id = 1, stockTrackingEnabled = true, trackingPrecision = TrackingPrecision.EXACT))
        }
        state = FakeResolverState()
        val transactionRunner = SnapshotTransactionRunner(historyDao, stockDao)
        stock = FakeStock(medicationDao, stockDao, historyDao, scheduleDao, transactionRunner, time)
        resolver = UnloggedDoseResolver(
            projector = ScheduleProjector(scheduleDao, historyDao, medicationDao, time),
            scheduleDao = scheduleDao,
            medicationDao = medicationDao,
            historyDao = historyDao,
            transactionRunner = transactionRunner,
            timeProvider = time,
            state = state,
            reconciler = CountingReconciler(),
        )
        clearer = MedicationDataClearer(
            medicationDao = medicationDao,
            scheduleDao = scheduleDao,
            historyDao = historyDao,
            stockAdjustmentDao = stockDao,
            reader = stock.reader,
            stockTracking = stock.repository,
            transactionRunner = transactionRunner,
            resolver = resolver,
            reconciler = CountingReconciler(),
            timeProvider = time,
            deviceTimeZone = { TimeZone.currentSystemDefault() },
        )
    }

    private suspend fun logged(day: Int): Int =
        historyDao.insert(createHistory(scheduledTime = day(day).toEpochMillis("08:00"))).toInt()

    private suspend fun level() = stock.reader.level(medicationDao.medications.single()).total

    @Test
    fun clearingHistoryAndStock_keepsTheStockLevel() = runTest {
        stock.repository.recordCorrection(1, 50.0)
        logged(3)
        val recentId = logged(18)

        clearer.clear(1, clearHistory = true, clearStock = true, range = ClearRange.OLDER_THAN_7)

        assertEquals(48.0, level())
        assertEquals(listOf(recentId), historyDao.history.map { it.id })
    }

    @Test
    fun clearingOlderThan24Hours_resolverDoesNotRefill() = runTest {
        (1..20).forEach { logged(it) }
        state.setWatermark(day(19).toEpochMillis("08:00"))

        clearer.clear(1, clearHistory = true, clearStock = false, range = ClearRange.OLDER_THAN_24_HOURS)
        resolver.resolve()

        assertEquals(listOf(day(20).toEpochMillis("08:00")), historyDao.history.map { it.scheduledTime })
    }
}
