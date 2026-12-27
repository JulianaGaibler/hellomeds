// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toInstant
import me.juliana.hellomeds.data.backup.CountingReconciler
import me.juliana.hellomeds.data.backup.FakeResolverState
import me.juliana.hellomeds.data.backup.NoOpDepletionChecker
import me.juliana.hellomeds.data.backup.NoOpLowStockChecker
import me.juliana.hellomeds.data.createImportanceLabel
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.createSchedule
import me.juliana.hellomeds.data.database.createTestDatabase
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.model.ProjectedEvent
import me.juliana.hellomeds.data.repository.MedicationHistoryRepository
import me.juliana.hellomeds.data.repository.StockTrackingRepository
import me.juliana.hellomeds.data.util.RoomTransactionRunner
import me.juliana.hellomeds.data.util.TimeProvider
import kotlin.time.Clock
import kotlin.time.Instant

/** The tracking services on a real database, with a settable clock and device zone. */
class TrackingHarness : TimeProvider, Clock {
    var zone: TimeZone = TimeZone.of("Europe/Berlin")
    var nowMs = 0L
    override fun now(): Instant = Instant.fromEpochMilliseconds(nowMs)

    val database = createTestDatabase()
    val medications = database.medicationDao()
    val schedules = database.scheduleDao()
    val history = database.medicationHistoryDao()
    val state = FakeResolverState()
    private val transactions = RoomTransactionRunner(database)

    private val stock = StockTrackingRepository(
        medicationDao = medications,
        stockAdjustmentDao = database.stockAdjustmentDao(),
        transactionRunner = transactions,
        scheduleDao = schedules,
        lowStockNotifier = NoOpLowStockChecker(),
        predictionEngine = StockPredictionEngine(),
        medicationHistoryDao = history,
        depletionReminderNotifier = NoOpDepletionChecker(),
        clock = this,
    )
    val projector = ScheduleProjector(schedules, history, medications, this)
    val resolver = UnloggedDoseResolver(
        projector, schedules, medications, history, transactions, this, state, CountingReconciler(), stock,
        database.stockAdjustmentDao(), NoOpLowStockChecker(), NoOpDepletionChecker(), { zone },
    )
    val editor = ScheduleEditor(
        schedules, medications, history, projector, DoseRecorder(history, stock), transactions, resolver, this,
        { zone },
    )
    val log = MedicationHistoryRepository(
        history, medications, schedules, transactions, projector, stock, CountingReconciler(),
        NoOpLowStockChecker(), NoOpDepletionChecker(), this,
    )

    fun at(date: LocalDate, time: String, timeZone: TimeZone = zone): Long =
        LocalDateTime(date, LocalTime.parse(time)).toInstant(timeZone).toEpochMilliseconds()

    fun travel(date: LocalDate, time: String) {
        nowMs = at(date, time)
    }

    suspend fun medication(medication: Medication = createMedication()): Int {
        val label = database.importanceLabelDao().insert(createImportanceLabel(id = 0)).toInt()
        return medications.insert(medication.copy(id = 0, importanceLabelId = label)).toInt()
    }

    suspend fun daily(medicationId: Int, from: LocalDate, time: String = "08:00", dose: Double = 1.0): Int {
        val schedule = createSchedule(
            id = 0,
            medicationId = medicationId,
            dose = dose,
            startDate = from.atStartOfDayIn(zone).toEpochMilliseconds(),
            timeOfDay = time,
        )
        return editor.create(schedule).toInt()
    }

    suspend fun schedule(id: Int): Schedule = schedules.getAllForProjection().single { it.id == id }

    suspend fun edit(
        scheduleId: Int,
        choices: Map<DoseKey, DueDoseChoice> = emptyMap(),
        change: (Schedule) -> Schedule,
    ) {
        editor.apply(DefinitionChange(schedule(scheduleId).medicationId, listOf(scheduleId), change), choices)
    }

    suspend fun day(date: LocalDate): List<ProjectedEvent> = projector.projectEventsWithHistory(
        schedules.getAllForProjection(),
        at(date, "00:00"),
        at(date, "23:59"),
        history.getForProjection(date, date, at(date, "00:00"), at(date, "23:59")),
        medications.getAllSuspend().associateBy { it.id },
        zone,
        schedules.getRevisions(),
    )

    /** What a day shows, as "time dose status". */
    suspend fun shown(date: LocalDate): List<String> = day(date).map { event ->
        val time = Instant.fromEpochMilliseconds(event.scheduledTime).toString().substring(11, 16)
        "$time ${event.dose.toInt()} ${event.historyRecord?.status ?: "PENDING"}"
    }
}
