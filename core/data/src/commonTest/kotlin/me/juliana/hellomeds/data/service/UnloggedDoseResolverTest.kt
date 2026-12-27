// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import me.juliana.hellomeds.data.backup.CountingReconciler
import me.juliana.hellomeds.data.backup.FakeHistoryDao
import me.juliana.hellomeds.data.backup.FakeMedicationDao
import me.juliana.hellomeds.data.backup.FakeResolverState
import me.juliana.hellomeds.data.backup.FakeScheduleDao
import me.juliana.hellomeds.data.backup.FakeStockAdjustmentDao
import me.juliana.hellomeds.data.backup.NoOpDepletionChecker
import me.juliana.hellomeds.data.backup.NoOpLowStockChecker
import me.juliana.hellomeds.data.backup.SnapshotTransactionRunner
import me.juliana.hellomeds.data.createHistory
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.createSchedule
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.model.enums.UnloggedDoseAction
import me.juliana.hellomeds.data.repository.StockTrackingRepository
import me.juliana.hellomeds.data.toEpochMillis
import me.juliana.hellomeds.data.util.TimeProvider
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

class UnloggedDoseResolverTest {

    private class MutableTime(var nowMs: Long = 0L) : TimeProvider {
        override fun now(): Instant = Instant.fromEpochMilliseconds(nowMs)
    }

    /** Throws on the [failOnInsert]-th insert; everything else delegates to [inner]. */
    private class FailingHistoryDao(
        private val inner: FakeHistoryDao,
        private val failOnInsert: Int,
    ) : MedicationHistoryDao by inner {
        private var inserts = 0
        override suspend fun insert(history: MedicationHistory): Long {
            if (++inserts == failOnInsert) error("disk full")
            return inner.insert(history)
        }
    }

    private lateinit var historyDao: FakeHistoryDao
    private lateinit var scheduleDao: FakeScheduleDao
    private lateinit var medicationDao: FakeMedicationDao
    private lateinit var stockDao: FakeStockAdjustmentDao
    private lateinit var state: FakeResolverState
    private lateinit var reconciler: CountingReconciler
    private lateinit var time: MutableTime
    private var deviceZone: TimeZone = TimeZone.currentSystemDefault()

    @BeforeTest
    fun setup() {
        historyDao = FakeHistoryDao()
        scheduleDao = FakeScheduleDao()
        medicationDao = FakeMedicationDao().apply { seed(createMedication(id = 1)) }
        stockDao = FakeStockAdjustmentDao()
        state = FakeResolverState()
        reconciler = CountingReconciler()
        time = MutableTime()
        deviceZone = TimeZone.currentSystemDefault()
    }

    private fun resolver(history: MedicationHistoryDao = historyDao): UnloggedDoseResolver {
        val transactionRunner = SnapshotTransactionRunner(historyDao, stockDao)
        return UnloggedDoseResolver(
            projector = ScheduleProjector(scheduleDao, history, medicationDao, time),
            scheduleDao = scheduleDao,
            medicationDao = medicationDao,
            historyDao = history,
            transactionRunner = transactionRunner,
            timeProvider = time,
            state = state,
            reconciler = reconciler,
            stockTracking = StockTrackingRepository(
                medicationDao = medicationDao,
                stockAdjustmentDao = stockDao,
                transactionRunner = transactionRunner,
                scheduleDao = scheduleDao,
                lowStockNotifier = NoOpLowStockChecker(),
                predictionEngine = StockPredictionEngine(),
                medicationHistoryDao = historyDao,
                depletionReminderNotifier = NoOpDepletionChecker(),
            ),
            stockAdjustmentDao = stockDao,
            lowStockNotifier = NoOpLowStockChecker(),
            depletionNotifier = NoOpDepletionChecker(),
            deviceTimeZone = { deviceZone },
        )
    }

    private val mar1 = LocalDate(2025, 3, 1)
    private fun day(n: Int) = mar1.plus(n - 1, DateTimeUnit.DAY)

    private fun daily(
        id: Int = 1,
        start: LocalDate = mar1,
        end: LocalDate? = null,
        time: String = "08:00",
        floor: LocalDate? = null,
    ) = createSchedule(
        id = id,
        startDate = start.toEpochMillis(),
        endDate = end?.toEpochMillis(),
        timeOfDay = time,
        floor = floor?.let { LocalDateTime(it, LocalTime(0, 0)) },
    )

    private fun autoRows() = historyDao.history.filter { it.status == MedicationHistory.STATUS_AUTO_SKIPPED }

    @Test
    fun dailyDose_staysLoggableFor24h_thenResolves() = runTest {
        scheduleDao.seed(daily())
        time.nowMs = day(2).toEpochMillis("07:59")
        resolver().resolve()
        assertTrue(autoRows().none { it.scheduledTime == day(1).toEpochMillis("08:00") })

        time.nowMs = day(2).toEpochMillis("08:00")
        resolver().resolve()
        assertTrue(autoRows().any { it.scheduledTime == day(1).toEpochMillis("08:00") })
        assertEquals(0, state.awaySkipped, "Routine runs do not raise the away banner")
    }

    @Test
    fun weeklyDose_resolvesAfter24h_notOnlyAfterNextOccurrence() = runTest {
        // The next occurrence is 7 days away, but the dose still resolves after 24h.
        scheduleDao.seed(createSchedule(id = 1, startDate = mar1.toEpochMillis(), frequencyValue = 7))
        time.nowMs = day(2).toEpochMillis("09:00")
        resolver().resolve()
        assertEquals(listOf(day(1).toEpochMillis("08:00")), autoRows().map { it.scheduledTime })
    }

    @Test
    fun courseThatEndedDuringGap_resolvesThroughFinalDay() = runTest {
        scheduleDao.seed(daily(end = day(5)))
        time.nowMs = day(20).toEpochMillis("12:00")
        resolver().resolve()
        assertEquals((1..5).map { day(it).toEpochMillis("08:00") }, autoRows().map { it.scheduledTime })
    }

    @Test
    fun hundredTwentyDayGap_isFullyResolvedAcrossChunks() = runTest {
        scheduleDao.seed(daily())
        time.nowMs = day(121).toEpochMillis("12:00")
        val result = resolver().resolve()
        // Days 1..120 are past their deadline; day 121's 08:00 dose is still loggable.
        assertEquals(120, autoRows().size)
        assertEquals(120, result.skipped)
        assertEquals(time.nowMs, state.watermark)
        assertEquals(120, state.awaySkipped)
    }

    @Test
    fun takeMedication_logsAutoTaken_andDeductsStockOnlyAfterLatestRecount() = runTest {
        medicationDao.medications.clear()
        medicationDao.seed(
            createMedication(id = 1, stockTrackingEnabled = true, trackingPrecision = TrackingPrecision.EXACT)
                .copy(unloggedDoseAction = UnloggedDoseAction.TAKE),
        )
        // The recount on day 3 already reflects whatever was taken on days 1 to 3.
        stockDao.insert(
            StockAdjustment(
                medicationId = 1,
                quantityChange = 30.0,
                timestamp = day(3).toEpochMillis("12:00"),
                adjustmentType = StockAdjustmentType.MANUAL_CORRECTION.value,
            ),
        )
        scheduleDao.seed(daily())
        time.nowMs = day(6).toEpochMillis("12:00")

        val result = resolver().resolve()

        assertEquals(5, result.taken)
        assertTrue(
            historyDao.history.all {
                it.status == MedicationHistory.STATUS_AUTO_TAKEN && it.takenTime == it.scheduledTime
            },
        )
        val intakes = stockDao.adjustments.filter { it.adjustmentType == StockAdjustmentType.INTAKE.value }
        assertEquals(listOf(day(4).toEpochMillis("08:00"), day(5).toEpochMillis("08:00")), intakes.map { it.timestamp })
    }

    @Test
    fun failedChunk_rollsBack_andNextRunResumesWithoutGaps() = runTest {
        scheduleDao.seed(daily())
        time.nowMs = day(61).toEpochMillis("12:00")
        // First chunk (30 days) commits; the second fails on its 5th insert.
        val failing = FailingHistoryDao(historyDao, failOnInsert = 35)
        assertFailsWith<IllegalStateException> { resolver(failing).resolve() }
        assertEquals(29, autoRows().size, "Second chunk rolled back entirely")
        val watermarkAfterFailure = state.watermark

        resolver().resolve(confirmed = true)
        assertEquals(60, autoRows().size)
        assertEquals(60, autoRows().map { it.scheduledTime }.toSet().size, "No duplicates")
        assertTrue(watermarkAfterFailure != null && watermarkAfterFailure <= state.watermark!!)
    }

    @Test
    fun eventsBeforeResolveFrom_areNeverResolved() = runTest {
        scheduleDao.seed(daily(floor = day(5)))
        time.nowMs = day(10).toEpochMillis("12:00")
        resolver().resolve()
        assertEquals((5..9).map { day(it).toEpochMillis("08:00") }, autoRows().map { it.scheduledTime })
    }

    @Test
    fun refill_doesNotStopEarlierUnloggedDosesFromDeductingStock() = runTest {
        medicationDao.medications.clear()
        medicationDao.seed(
            createMedication(id = 1, stockTrackingEnabled = true, trackingPrecision = TrackingPrecision.EXACT)
                .copy(unloggedDoseAction = UnloggedDoseAction.TAKE),
        )
        stockDao.insert(
            StockAdjustment(
                medicationId = 1,
                quantityChange = 30.0,
                timestamp = day(1).toEpochMillis("00:00"),
                adjustmentType = StockAdjustmentType.INITIAL_STOCK.value,
            ),
        )
        stockDao.insert(
            StockAdjustment(
                medicationId = 1,
                quantityChange = 30.0,
                timestamp = day(3).toEpochMillis("10:00"),
                adjustmentType = StockAdjustmentType.REFILL.value,
            ),
        )
        scheduleDao.seed(daily())
        time.nowMs = day(6).toEpochMillis("12:00")

        resolver().resolve()

        // Day 3's 08:00 dose came before the refill but still left the old stock.
        assertEquals(60.0 - 5, stockDao.getCurrentStock(1))
    }

    @Test
    fun rerunning_neverRecordsADoseTwice_evenAfterATimeZoneChangeOrAClockThatWentBack() = runTest {
        scheduleDao.seed(daily())
        time.nowMs = day(10).toEpochMillis("12:00")
        resolver().resolve()
        val rows = historyDao.history.toList()

        deviceZone = TimeZone.of("Pacific/Auckland")
        resolver().resolve()
        deviceZone = TimeZone.of("America/Anchorage")
        resolver().resolve()
        time.nowMs = day(3).toEpochMillis("12:00")
        resolver().resolve()

        assertEquals(rows.map { it.doseDate }, historyDao.history.map { it.doseDate }.distinct())
        assertEquals(rows.size, historyDao.history.size)
    }

    @Test
    fun undoneDose_isNotRecordedAgain() = runTest {
        scheduleDao.seed(daily())
        historyDao.insert(
            createHistory(scheduledTime = day(2).toEpochMillis("08:00"), status = MedicationHistory.STATUS_UNLOGGED),
        )
        time.nowMs = day(4).toEpochMillis("12:00")
        resolver().resolve()
        val atDay2 = historyDao.history.single { it.doseDate == day(2) }
        assertEquals(MedicationHistory.STATUS_UNLOGGED, atDay2.status)
    }

    @Test
    fun firstRunAfterTheUpgrade_leavesEverythingBeforeTheOldWatermarkAlone() = runTest {
        // A dose undone before the upgrade has no row, and the old watermark was already past it.
        scheduleDao.seed(daily().copy(legacyUntil = day(11)))
        state.baselineSet = false
        state.watermark = day(9).toEpochMillis("08:00")
        time.nowMs = day(10).toEpochMillis("12:00")

        resolver().resolve()

        assertEquals(listOf(day(9)), historyDao.history.map { it.doseDate })
    }

    @Test
    fun longGap_waitsForConfirmationBeforeWriting() = runTest {
        scheduleDao.seed(daily())
        state.watermark = day(1).toEpochMillis("00:00")
        time.nowMs = day(45).toEpochMillis("12:00")

        val paused = resolver().resolve()

        assertEquals(ResolveResult.EMPTY, paused)
        assertTrue(historyDao.history.isEmpty())
        assertEquals(44, state.backfillPendingDays)

        resolver().resolve(confirmed = true)

        assertEquals(44, autoRows().size)
        assertEquals(null, state.backfillPendingDays)
    }

    @Test
    fun discardingALongGap_hidesItWithoutWritingAnything() = runTest {
        scheduleDao.seed(daily())
        state.watermark = day(1).toEpochMillis("00:00")
        time.nowMs = day(45).toEpochMillis("12:00")
        resolver().resolve()

        resolver().discardBackfill()
        resolver().resolve()

        assertTrue(historyDao.history.isEmpty())
        assertEquals(null, state.backfillPendingDays)
        assertEquals(time.nowMs, state.watermark)
        assertEquals(day(45), scheduleDao.schedules.single().floor?.date)
    }

    @Test
    fun reconcile_onlyWhenRowsWereWritten() = runTest {
        time.nowMs = day(5).toEpochMillis("12:00")
        resolver().resolve()
        assertEquals(0, reconciler.count)

        scheduleDao.seed(daily())
        state.watermark = null
        resolver().resolve()
        assertEquals(1, reconciler.count)
    }
}
