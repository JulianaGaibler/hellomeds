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
import me.juliana.hellomeds.data.createImportanceLabel
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.createSchedule
import me.juliana.hellomeds.data.database.AppDatabase
import me.juliana.hellomeds.data.database.createTestDatabase
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.interfaces.StockAlertPresenter
import me.juliana.hellomeds.data.model.ProjectedEvent
import me.juliana.hellomeds.data.repository.MedicationHistoryRepository
import me.juliana.hellomeds.data.repository.StockTrackingRepository
import me.juliana.hellomeds.data.util.RoomTransactionRunner
import me.juliana.hellomeds.data.util.TimeProvider
import kotlin.time.Clock
import kotlin.time.Instant

/** The tracking services on a real database, with a settable clock and device zone. */
class TrackingHarness(val database: AppDatabase = createTestDatabase()) : TimeProvider, Clock {
    var zone: TimeZone = TimeZone.of("Europe/Berlin")
    var nowMs = 0L
    override fun now(): Instant = Instant.fromEpochMilliseconds(nowMs)

    val medications = database.medicationDao()
    val schedules = database.scheduleDao()
    val history = database.medicationHistoryDao()
    val state = FakeResolverState()
    val transactions = RoomTransactionRunner(database)

    val projector = ScheduleProjector(schedules, history, medications, this)
    val stockEvents = database.stockAdjustmentDao()
    val reader = StockReader(medications, stockEvents, history, schedules, projector, this)
    val alerted = mutableListOf<String>()
    val presenter = RecordingPresenter(alerted)
    val alerts = StockAlerts(medications, history, reader, presenter, this)
    val stock = StockTrackingRepository(
        medications, stockEvents, transactions, schedules, StockPredictionEngine(this), history, reader, alerts,
        this,
    )
    val resolver = UnloggedDoseResolver(
        projector, schedules, medications, history, transactions, this, state, CountingReconciler(), { zone },
    )
    val editor = ScheduleEditor(
        schedules, medications, history, projector, DoseRecorder(history), transactions, resolver, this,
        { zone },
    )
    val log = MedicationHistoryRepository(
        history,
        medications,
        schedules,
        transactions,
        projector,
        CountingReconciler(),
        this,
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
            createdAt = nowMs,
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

/** Keeps what was shown and dismissed, in order. */
class RecordingPresenter(private val log: MutableList<String>) : StockAlertPresenter {
    /** False when permission or the channel blocks notifications. */
    var allowed = true

    /** As on iOS, when set. */
    override var schedulesAhead = false
    var crossing: Long? = null

    override suspend fun scheduleLowStock(medication: Medication, total: Double, atMillis: Long?) {
        crossing = atMillis
    }

    override suspend fun showLowStock(medication: Medication, total: Double): Boolean {
        if (!allowed) return false
        log += "low ${total.toInt()}"
        return true
    }

    override fun dismissLowStock(medicationId: Int) {
        log += "low gone"
    }

    override suspend fun showContainerEmpty(medication: Medication, unitsTaken: Double): Boolean {
        log += "empty ${unitsTaken.toInt()}"
        return true
    }

    override fun dismissContainerEmpty(medicationId: Int) {
        log += "empty gone"
    }
}
