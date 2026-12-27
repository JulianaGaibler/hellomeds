// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.database.entities.ScheduleRevision
import me.juliana.hellomeds.data.model.ProjectedEvent
import me.juliana.hellomeds.data.util.TimeProvider
import me.juliana.hellomeds.data.util.TransactionRunner
import kotlin.time.Instant

/** The user's answer for a due, unlogged dose of a schedule that is about to change. */
enum class DueDoseChoice {
    TAKEN,
    SKIPPED,

    /** Today's dose was not taken yet and moves to the new time. */
    NOT_YET,

    /** Not logged, and never recorded automatically. */
    UNLOGGED,

    /** Stays pending as it was. */
    KEEP,
}

/** Identifies one scheduled dose. */
data class DoseKey(val scheduleId: Int, val doseDate: LocalDate)

/** A due, unlogged dose the user can answer before a change. */
data class DueDose(
    val event: ProjectedEvent,
    val isToday: Boolean,
    /** True when the new definition has a dose today that this one can become. */
    val canMoveToNewTime: Boolean,
) {
    val key: DoseKey get() = DoseKey(event.scheduleId, event.doseDate!!)
}

/** A change to some schedules of a medication, to the medication, or both. */
data class DefinitionChange(
    val medicationId: Int,
    /** Null means every schedule of the medication. */
    val scheduleIds: List<Int>? = null,
    val schedule: (Schedule) -> Schedule = { it },
    val medication: (Medication) -> Medication = { it },
)

/**
 * The one place that changes what a schedule expects. The definition that applied so far is kept
 * as a [ScheduleRevision], so past days never change.
 *
 * Today belongs to the old definition if its dose is already due, and to the new one otherwise.
 */
class ScheduleEditor(
    private val scheduleDao: ScheduleDao,
    private val medicationDao: MedicationDao,
    private val historyDao: MedicationHistoryDao,
    private val projector: ScheduleProjector,
    private val recorder: DoseRecorder,
    private val transactionRunner: TransactionRunner,
    private val resolver: UnloggedDoseResolver,
    private val timeProvider: TimeProvider,
    private val deviceTimeZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
) {

    /** Inserts a schedule. Doses before this moment are never recorded automatically. */
    suspend fun create(schedule: Schedule): Long = resolver.runExclusive {
        val zone = zoneOf(medicationDao.getByIdSync(schedule.medicationId), schedule)
        val now = now(zone)
        scheduleDao.insert(
            schedule.copy(floor = LocalDateTime(now.date, LocalTime(0, 0)), autoFrom = now),
        )
    }

    /** The doses the user should be asked about before applying [change]. */
    suspend fun dueDoses(change: DefinitionChange): List<DueDose> = resolver.runExclusive {
        affected(change).flatMap { plan ->
            if (!plan.asksAboutDueDoses) return@flatMap emptyList()
            val today = now(plan.oldZone).date
            val newToday = occurrenceOn(plan.new, plan.newMedication, now(plan.newZone).date)
            due(plan).map { event ->
                val isToday = event.doseDate == today
                DueDose(event, isToday, canMoveToNewTime = isToday && !plan.removes && newToday != null)
            }
        }
    }

    suspend fun apply(change: DefinitionChange, choices: Map<DoseKey, DueDoseChoice> = emptyMap()) {
        resolver.runExclusive {
            transactionRunner.run {
                for (plan in affected(change)) apply(plan, choices)
                val medication = medicationDao.getByIdSync(change.medicationId) ?: return@run
                val changed = change.medication(medication)
                if (changed != medication) medicationDao.update(changed)
            }
        }
    }

    private class Plan(
        val old: Schedule,
        val new: Schedule,
        val oldMedication: Medication,
        val newMedication: Medication,
        val oldZone: TimeZone,
        val newZone: TimeZone,
    ) {
        val removes = new.isArchived && !old.isArchived

        /** False when nothing any day expects changes, or the schedule generates nothing anyway. */
        val changesDefinition = !(old.isArchived && new.isArchived) &&
            (new.definitionDiffersFrom(old) || newMedication.projectionDiffersFrom(oldMedication))

        /** A pure zone change leaves due doses pending without asking. */
        val asksAboutDueDoses = !old.isArchived &&
            (
                removes || new.definitionDiffersFrom(old.copy(originTimeZone = new.originTimeZone)) ||
                    newMedication.projectionDiffersFrom(
                        oldMedication.copy(
                            timeZoneMode = newMedication.timeZoneMode,
                            anchorTimeZone = newMedication.anchorTimeZone,
                        ),
                    )
                )
    }

    private suspend fun affected(change: DefinitionChange): List<Plan> {
        val oldMedication = medicationDao.getByIdSync(change.medicationId) ?: return emptyList()
        val newMedication = change.medication(oldMedication)
        return scheduleDao.getAllForProjection()
            .filter { it.medicationId == change.medicationId && it.deletedAt == null }
            .filter { change.scheduleIds == null || it.id in change.scheduleIds }
            .map { old ->
                // An edit form rebuilds the whole entity, so bookkeeping comes from the stored row.
                val new = change.schedule(old).copy(
                    createdAt = old.createdAt,
                    fromDate = old.fromDate,
                    floor = old.floor,
                    autoFrom = old.autoFrom,
                    legacyUntil = old.legacyUntil,
                )
                Plan(old, new, oldMedication, newMedication, zoneOf(oldMedication, old), zoneOf(newMedication, new))
            }
    }

    private suspend fun apply(plan: Plan, choices: Map<DoseKey, DueDoseChoice>) {
        if (!plan.changesDefinition) {
            scheduleDao.update(plan.new)
            return
        }
        val old = plan.old
        if (!old.isArchived) answerDueDoses(plan, choices)

        val oldNow = now(plan.oldZone)
        val newNow = now(plan.newZone)
        val today = oldNow.date
        val newToday = occurrenceOn(plan.new, plan.newMedication, newNow.date)
        val moveToday = choices[DoseKey(old.id, today)] == DueDoseChoice.NOT_YET && newToday != null
        val todayIsDue = !old.isArchived &&
            occurrenceOn(old, plan.oldMedication, today)
                ?.let { it.scheduledTime <= timeProvider.nowMillis() } == true

        var boundary = if (todayIsDue && !plan.removes && !moveToday) today.plus(1, DateTimeUnit.DAY) else today
        if (plan.oldZone != plan.newZone) {
            // Dose dates already used in the old zone must not come up again in the new one.
            historyDao.latestDoseDate(old.id)?.let { boundary = maxOf(boundary, it.plus(1, DateTimeUnit.DAY)) }
        }
        val oldFrom = old.fromDate
        if (oldFrom != null) boundary = maxOf(boundary, oldFrom)

        // Several changes on one day leave an empty range, which is dropped.
        if (oldFrom == null || oldFrom < boundary) {
            scheduleDao.insertRevision(
                ScheduleRevision.of(old, plan.oldMedication, fromDate = oldFrom ?: BEGINNING, untilDate = boundary),
            )
        }
        val autoFrom = if (moveToday) {
            minOf(newNow, LocalDateTime(newNow.date, LocalTime.parse(plan.new.timeOfDay)))
        } else {
            newNow
        }
        scheduleDao.update(plan.new.copy(fromDate = boundary, autoFrom = autoFrom))
    }

    private suspend fun answerDueDoses(plan: Plan, choices: Map<DoseKey, DueDoseChoice>) {
        val now = timeProvider.nowMillis()
        for (event in due(plan)) {
            val choice = choices[DoseKey(event.scheduleId, event.doseDate!!)]
            when {
                choice == DueDoseChoice.TAKEN -> recorder.record(
                    event,
                    MedicationHistory.STATUS_TAKEN,
                    takenTime = minOf(event.scheduledTime, now),
                    actualDose = event.dose,
                )

                choice == DueDoseChoice.SKIPPED -> recorder.record(event, MedicationHistory.STATUS_SKIPPED)

                // An archived or deleted schedule must not record or remind about it later.
                choice == DueDoseChoice.UNLOGGED || plan.removes ->
                    recorder.record(event, MedicationHistory.STATUS_UNLOGGED)
            }
        }
    }

    /** Unrecorded doses of the current definition that came due in the last 24h. */
    private suspend fun due(plan: Plan): List<ProjectedEvent> {
        val now = timeProvider.nowMillis()
        val start = now - UnloggedDoseResolver.RESOLVE_AFTER_MS
        val today = now(plan.oldZone).date
        val history = historyDao.getForProjection(
            today.minus(3, DateTimeUnit.DAY),
            today.plus(1, DateTimeUnit.DAY),
            start,
            now + 1,
        )
        return projector.projectEventsWithHistory(
            schedules = listOf(plan.old),
            startTime = start,
            endTime = now + 1,
            history = history,
            medications = mapOf(plan.oldMedication.id to plan.oldMedication),
            deviceZone = deviceTimeZone(),
        ).filter { event ->
            event.scheduleId == plan.old.id && event.historyRecord == null && event.doseDate != null
        }
    }

    private fun occurrenceOn(schedule: Schedule, medication: Medication, date: LocalDate): ProjectedEvent? {
        val zone = zoneOf(medication, schedule)
        return projector.generateEventsForSchedule(schedule, date, date, zone)
            .flatMap { projector.applyCycleMask(it, medication, zone) }
            .firstOrNull()
    }

    private fun zoneOf(medication: Medication?, schedule: Schedule): TimeZone =
        ScheduleTimeZoneResolver.resolve(medication, schedule, deviceTimeZone())

    private fun now(zone: TimeZone): LocalDateTime =
        Instant.fromEpochMilliseconds(timeProvider.nowMillis()).toLocalDateTime(zone)

    private companion object {
        /** Start of the first revision of a schedule. */
        val BEGINNING = LocalDate(1970, 1, 1)
    }
}
