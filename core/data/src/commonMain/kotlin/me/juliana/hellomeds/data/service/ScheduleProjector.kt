// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.util.TimeProvider
import me.juliana.hellomeds.data.util.SystemTimeProvider
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.database.entities.ScheduleRevision
import me.juliana.hellomeds.data.model.ProjectedEvent
import me.juliana.hellomeds.data.model.enums.CycleType
import me.juliana.hellomeds.data.model.enums.FrequencyType
import me.juliana.hellomeds.data.model.getCycleDay
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Generates projected medication events on-the-fly from schedule definitions.
 * Combines with MedicationHistory to determine which events have been acted upon.
 *
 * Future events are NEVER stored in the database.
 *
 * Timezone-aware: each schedule's events are projected using the timezone resolved by
 * [ScheduleTimeZoneResolver], either system default (LOCAL mode) or the schedule's
 * origin timezone (FIXED mode). Callers can pass the device zone to project the past as the
 * user lived it, which the resolver needs after the device zone changed.
 *
 * Unlogged events before `Schedule.floor` that are older than
 * [UnloggedDoseResolver.RESOLVE_AFTER_MS] are left out, because the user asked to drop them.
 */
class ScheduleProjector(
    private val scheduleDao: ScheduleDao,
    private val historyDao: MedicationHistoryDao,
    private val medicationDao: MedicationDao,
    private val timeProvider: TimeProvider = SystemTimeProvider(),
) {

    companion object {
        private const val LEGACY_MATCH_MS = 12 * 60 * 60 * 1000L

        /** Maximum lookback for catch-up processing when an alarm fires late. */
        const val MAX_CATCH_UP_LOOKBACK_MS = 4 * 60 * 60 * 1000L // 4 hours

        // Progressive lookup windows for [findNextPendingEvent]. The first
        // window covers daily/twice-daily (the common case) at the same cost
        // as the previous hardcoded 48h. Subsequent steps are tried only when
        // no pending event was found in the prior window. 90d is the realistic
        // upper bound for prescribed dosing intervals (quarterly meds).
        private val NEXT_EVENT_LOOKUP_WINDOWS_MS = longArrayOf(
            48L * 60 * 60 * 1000L,
            7L * 24 * 60 * 60 * 1000L,
            30L * 24 * 60 * 60 * 1000L,
            90L * 24 * 60 * 60 * 1000L,
        )
    }

    /** Events whose time is in `[startTime, endTime)`. */
    suspend fun projectEvents(startTime: Long, endTime: Long): List<ProjectedEvent> {
        val (fromDate, toDate) = dateRange(startTime, endTime)
        return projectEventsWithHistory(
            schedules = scheduleDao.getAllForProjection(),
            startTime = startTime,
            endTime = endTime,
            history = historyDao.getForProjection(fromDate, toDate, startTime, endTime),
            medications = medicationDao.getAllSuspend().associateBy { it.id },
            revisions = scheduleDao.getRevisions(),
        )
    }

    /**
     * The doses a Take or Skip from a notification applies to: those at [scheduledTime], and for
     * a schedule with none there (its time or zone changed since), its dose of that date.
     */
    suspend fun eventsForAction(scheduledTime: Long, scheduleIds: Collection<Int>): List<ProjectedEvent> {
        val day = 24 * 60 * 60 * 1000L
        val tolerance = 60_000L
        val date = Instant.fromEpochMilliseconds(scheduledTime).toLocalDateTime(TimeZone.currentSystemDefault()).date
        val events = projectEvents(scheduledTime - day, scheduledTime + day)
            .filter { it.scheduleId in scheduleIds && it.isActionable }
        return scheduleIds.mapNotNull { id ->
            val ofSchedule = events.filter { it.scheduleId == id }
            ofSchedule.firstOrNull { kotlin.math.abs(it.scheduledTime - scheduledTime) < tolerance }
                ?: ofSchedule.firstOrNull { it.doseDate == date }
        }
    }

    /** Events whose dose date is in `[fromDate, toDate]`, plus undated records timed on those days. */
    suspend fun projectDates(fromDate: LocalDate, toDate: LocalDate): List<ProjectedEvent> {
        val zone = TimeZone.currentSystemDefault()
        val start = fromDate.atStartOfDayIn(zone).toEpochMilliseconds()
        val end = toDate.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone).toEpochMilliseconds()
        return project(
            schedules = scheduleDao.getAllForProjection(),
            revisions = scheduleDao.getRevisions(),
            history = historyDao.getForProjection(fromDate, toDate, start, end),
            medications = medicationDao.getAllSuspend().associateBy { it.id },
            fromDate = fromDate,
            toDate = toDate,
            deviceZone = zone,
        ).filter { event ->
            event.doseDate?.let { it in fromDate..toDate } ?: (event.scheduledTime in start until end)
        }
    }

    /**
     * Pure projection for the window `[startTime, endTime)`: every recorded dose, plus the
     * occurrences of each definition that have no record yet.
     *
     * History is matched by schedule and dose date, so a record stays the same dose when the
     * schedule's time or the device zone changes. Records take precedence over the cycle mask.
     */
    fun projectEventsWithHistory(
        schedules: List<Schedule>,
        startTime: Long,
        endTime: Long,
        history: List<MedicationHistory>,
        medications: Map<Int, Medication> = emptyMap(),
        deviceZone: TimeZone = TimeZone.currentSystemDefault(),
        revisions: List<ScheduleRevision> = emptyList(),
    ): List<ProjectedEvent> {
        val (fromDate, toDate) = dateRange(startTime, endTime)
        return project(schedules, revisions, history, medications, fromDate, toDate, deviceZone)
            .filter { it.scheduledTime >= startTime && it.scheduledTime < endTime }
    }

    /**
     * Occurrences in `[startTime, endTime)` with no record that may be recorded automatically,
     * because they are past both the schedule's floor and their definition's cutoff.
     */
    fun autoRecordCandidates(
        schedules: List<Schedule>,
        revisions: List<ScheduleRevision>,
        history: List<MedicationHistory>,
        medications: Map<Int, Medication>,
        startTime: Long,
        endTime: Long,
        deviceZone: TimeZone,
    ): List<ProjectedEvent> {
        val (fromDate, toDate) = dateRange(startTime, endTime)
        val records = RecordIndex(history)
        return occurrences(schedules, revisions, medications, fromDate, toDate, deviceZone)
            .filter { occurrence ->
                val event = occurrence.event
                event.scheduledTime >= startTime &&
                    event.scheduledTime < endTime &&
                    !occurrence.masked &&
                    records[event] == null &&
                    !records.coversByTime(event, occurrence.schedule) &&
                    !occurrence.isBefore(occurrence.schedule.floor) &&
                    !occurrence.isBefore(occurrence.autoFrom)
            }
            .map { it.event }
            .sortedBy { it.scheduledTime }
    }

    /**
     * The doses the definitions call for in `(startTime, endTime]`, logged or not. With
     * [sinceCreation], a schedule counts from when it was added.
     */
    fun scheduledDoses(
        schedules: List<Schedule>,
        revisions: List<ScheduleRevision>,
        medications: Map<Int, Medication>,
        startTime: Long,
        endTime: Long,
        sinceCreation: Boolean,
        deviceZone: TimeZone = TimeZone.currentSystemDefault(),
    ): List<DoseAt> {
        if (endTime <= startTime) return emptyList()
        val (fromDate, toDate) = dateRange(startTime, endTime)
        return occurrences(schedules, revisions, medications, fromDate, toDate, deviceZone)
            .filter { occurrence ->
                val time = occurrence.event.scheduledTime
                !occurrence.masked &&
                    time > startTime &&
                    time <= endTime &&
                    (!sinceCreation || time >= occurrence.schedule.createdAt)
            }
            .map { DoseAt(it.event.scheduledTime, it.event.dose) }
            .sortedBy { it.time }
    }

    /** A generated dose, with what is needed to decide whether it shows. */
    private class Occurrence(
        val event: ProjectedEvent,
        /** The current row of the schedule, which holds the floor and archive state. */
        val schedule: Schedule,
        val timeOfDay: LocalTime,
        val autoFrom: LocalDateTime?,
        /** True on a break day without placebos, where only a record shows. */
        val masked: Boolean,
    ) {
        fun isBefore(cutoff: LocalDateTime?): Boolean =
            cutoff != null && LocalDateTime(event.doseDate!!, timeOfDay) < cutoff
    }

    private fun occurrences(
        schedules: List<Schedule>,
        revisions: List<ScheduleRevision>,
        medications: Map<Int, Medication>,
        fromDate: LocalDate,
        toDate: LocalDate,
        deviceZone: TimeZone,
    ): List<Occurrence> {
        val tzCache = mutableMapOf<String, TimeZone>()
        val revisionsBySchedule = revisions.groupBy { it.scheduleId }
        return schedules.flatMap { current ->
            val medication = medications[current.medicationId]
            val past = revisionsBySchedule[current.id].orEmpty().map { revision ->
                Triple(revision.toSchedule(current), medication?.let(revision::applyTo), revision.untilDate)
            }
            (past + Triple(current, medication, null)).flatMap definitions@{ (definition, settings, untilDate) ->
                if (definition.isArchived) return@definitions emptyList()
                val first = definition.fromDate?.let { maxOf(it, fromDate) } ?: fromDate
                val last = untilDate?.let { minOf(it.plus(-1, DateTimeUnit.DAY), toDate) } ?: toDate
                if (first > last) return@definitions emptyList()

                val tz = resolveAndCache(settings, definition, tzCache, deviceZone)
                val timeOfDay = LocalTime.parse(definition.timeOfDay)
                generateEventsForSchedule(definition, first, last, tz).map { event ->
                    val masked = settings?.let { applyCycleMask(event, it, tz) }
                    Occurrence(
                        event = masked?.firstOrNull() ?: event,
                        schedule = current,
                        timeOfDay = timeOfDay,
                        autoFrom = definition.autoFrom,
                        masked = masked?.isEmpty() == true,
                    )
                }
            }
        }
    }

    /** Scheduled records by identity, and all of a schedule's record times. */
    private class RecordIndex(history: List<MedicationHistory>) {
        private val byDose = history
            .filter { it.scheduleId != null && it.doseDate != null }
            .associateBy { it.scheduleId!! to it.doseDate!! }
        private val timesBySchedule = history
            .filter { it.scheduleId != null && it.scheduledTime != null }
            .groupBy({ it.scheduleId!! }, { it.scheduledTime!! })

        operator fun get(event: ProjectedEvent): MedicationHistory? = byDose[event.scheduleId to event.doseDate!!]

        /**
         * Dose dates from before the upgrade were derived from a time and can be a day off, so
         * a record close in time also counts as this dose.
         */
        fun coversByTime(event: ProjectedEvent, schedule: Schedule): Boolean {
            val legacyUntil = schedule.legacyUntil ?: return false
            if (event.doseDate!! >= legacyUntil) return false
            return timesBySchedule[event.scheduleId].orEmpty()
                .any { kotlin.math.abs(it - event.scheduledTime) < LEGACY_MATCH_MS }
        }
    }

    private fun project(
        schedules: List<Schedule>,
        revisions: List<ScheduleRevision>,
        history: List<MedicationHistory>,
        medications: Map<Int, Medication>,
        fromDate: LocalDate,
        toDate: LocalDate,
        deviceZone: TimeZone,
    ): List<ProjectedEvent> {
        val settledBefore = timeProvider.nowMillis() - UnloggedDoseResolver.RESOLVE_AFTER_MS
        val records = RecordIndex(history)
        val matched = mutableSetOf<Int>()

        val generated = occurrences(schedules, revisions, medications, fromDate, toDate, deviceZone)
            .mapNotNull { occurrence ->
                val event = occurrence.event
                val record = records[event]
                val old = event.scheduledTime <= settledBefore
                when {
                    record == null -> event.takeUnless {
                        occurrence.masked ||
                            (old && occurrence.isBefore(occurrence.schedule.floor)) ||
                            records.coversByTime(event, occurrence.schedule)
                    }

                    record.status == MedicationHistory.STATUS_UNLOGGED -> {
                        matched.add(record.id)
                        val expired = old || occurrence.schedule.isArchived
                        event.copy(historyRecord = record, isExpired = expired).takeUnless {
                            occurrence.masked || (old && occurrence.isBefore(occurrence.schedule.floor))
                        }
                    }

                    // The record below stands for this occurrence.
                    else -> null
                }
            }

        val scheduleIds = schedules.mapTo(mutableSetOf()) { it.id }
        val recorded = history
            .filter { record ->
                record.scheduledTime != null &&
                    record.status != MedicationHistory.STATUS_UNLOGGED &&
                    record.id !in matched &&
                    (record.scheduleId == null || record.scheduleId in scheduleIds)
            }
            .map { record ->
                ProjectedEvent(
                    scheduleId = record.scheduleId ?: 0,
                    medicationId = record.medicationId,
                    scheduledTime = record.scheduledTime!!,
                    dose = record.scheduledDose,
                    historyRecord = record,
                    doseDate = record.doseDate,
                )
            }

        return (generated + recorded).sortedBy { it.scheduledTime }
    }

    /** Dates that can contain an instant of the window in any zone. */
    private fun dateRange(startTime: Long, endTime: Long): Pair<LocalDate, LocalDate> {
        fun date(millis: Long) = Instant.fromEpochMilliseconds(millis).toLocalDateTime(TimeZone.UTC).date
        return date(startTime).plus(-2, DateTimeUnit.DAY) to date(endTime).plus(2, DateTimeUnit.DAY)
    }

    /**
     * Resolve the timezone for a schedule and cache the result.
     */
    private fun resolveAndCache(
        medication: Medication?,
        schedule: Schedule,
        cache: MutableMap<String, TimeZone>,
        deviceZone: TimeZone,
    ): TimeZone {
        val tz = ScheduleTimeZoneResolver.resolve(medication, schedule, deviceZone)
        val id = tz.id
        return cache.getOrPut(id) { tz }
    }

    /**
     * Apply the cycle mask to a single event.
     *
     * Rules:
     * - Non-cyclic medications: pass through unchanged
     * - Events with history records: ALWAYS pass through (history overrides the mask)
     * - Active period: pass through unchanged
     * - Break period + placebos: mark as placebo
     * - Break period + no placebos: suppress (return empty)
     */
    fun applyCycleMask(
        event: ProjectedEvent,
        medication: Medication,
        tz: TimeZone = TimeZone.currentSystemDefault(),
    ): List<ProjectedEvent> {
        if (medication.cycleType != CycleType.CYCLIC) return listOf(event)

        // History overrides the mask — never suppress acted-upon events
        if (event.historyRecord != null) return listOf(event)

        val eventDate = Instant.fromEpochMilliseconds(event.scheduledTime)
            .toLocalDateTime(tz)
            .date

        val info = getCycleDay(medication, eventDate) ?: return listOf(event)

        return when {
            info.isActive -> listOf(event)
            medication.cycleHasPlacebos -> listOf(event.copy(isPlacebo = true))
            else -> emptyList()
        }
    }

    /**
     * Generate raw projected events for a single schedule over a date range.
     * Does NOT check history — returns all possible events.
     *
     * @param tz The timezone to use for converting time-of-day to epoch millis.
     */
    fun generateEventsForSchedule(
        schedule: Schedule,
        fromDate: LocalDate,
        toDate: LocalDate,
        tz: TimeZone = TimeZone.currentSystemDefault(),
    ): List<ProjectedEvent> {
        val timeOfDay = LocalTime.parse(schedule.timeOfDay)

        val dateZone = schedule.dateZone(tz)
        val scheduleStart = Instant.fromEpochMilliseconds(schedule.startDate)
            .toLocalDateTime(dateZone)
            .date

        val scheduleEnd = schedule.endDate?.let {
            Instant.fromEpochMilliseconds(it)
                .toLocalDateTime(dateZone)
                .date
        }

        return when (schedule.frequencyType) {
            FrequencyType.INTERVAL -> generateIntervalEvents(
                schedule,
                scheduleStart,
                scheduleEnd,
                fromDate,
                toDate,
                timeOfDay,
                tz,
            )

            FrequencyType.DAYS_OF_WEEK -> generateDaysOfWeekEvents(
                schedule,
                scheduleStart,
                scheduleEnd,
                fromDate,
                toDate,
                timeOfDay,
                tz,
            )
        }
    }

    /**
     * Find the next pending event across all active schedules from a given time.
     * Used for alarm scheduling. Finds the soonest event that hasn't been acted upon.
     *
     * Walks progressively wider windows so weekly/biweekly/monthly schedules still
     * produce a wakeup. Returns as soon as a pending event is found, so the common
     * (daily/twice-daily) case pays only the cost of the first 48h projection.
     */
    suspend fun findNextPendingEvent(fromTime: Long = Clock.System.now().toEpochMilliseconds()): ProjectedEvent? {
        for (windowMs in NEXT_EVENT_LOOKUP_WINDOWS_MS) {
            val events = projectEvents(fromTime, fromTime + windowMs)
            events.firstOrNull { it.isPending }?.let { return it }
        }
        return null
    }

    /**
     * Get all pending events at a specific time (1-minute tolerance).
     * Used for notification building. Groups all meds at the same time slot.
     */
    suspend fun getPendingEventsAtTime(scheduledTime: Long): List<ProjectedEvent> {
        val tolerance = 60_000L // 1 minute
        val events = projectEvents(scheduledTime - tolerance, scheduledTime + tolerance)
        return events.filter { it.isPending && kotlin.math.abs(it.scheduledTime - scheduledTime) < tolerance }
    }

    /**
     * Events at a time slot (1-minute tolerance) that a user Take/Skip action may still
     * apply to: pending ones plus auto-resolved ones. A notification can outlive the
     * resolver's 24h deadline. The user's answer must win over the automatic one.
     */
    suspend fun getActionableEventsAtTime(scheduledTime: Long): List<ProjectedEvent> {
        val tolerance = 60_000L // 1 minute
        val events = projectEvents(scheduledTime - tolerance, scheduledTime + tolerance)
        return events.filter { it.isActionable && kotlin.math.abs(it.scheduledTime - scheduledTime) < tolerance }
    }

    /**
     * Return all pending events in [startTime, endTime).
     */
    suspend fun getPendingEventsSince(startTime: Long, endTime: Long): List<ProjectedEvent> {
        return projectEvents(startTime, endTime).filter { it.isPending }
    }

    private fun generateIntervalEvents(
        schedule: Schedule,
        scheduleStart: LocalDate,
        scheduleEnd: LocalDate?,
        fromDate: LocalDate,
        toDate: LocalDate,
        timeOfDay: LocalTime,
        tz: TimeZone,
    ): List<ProjectedEvent> {
        // Defense in depth: validation should reject this at write-time, but
        // frequencyValue <= 0 here would throw ArithmeticException on the
        // modulo alignment below or produce an infinite loop (currentDate.plus(0)
        // never advances). Drop the schedule rather than propagate the crash.
        // A bad row can surface via backup import, manual DB edit, or partial migration.
        if (schedule.frequencyValue <= 0) return emptyList()

        val events = mutableListOf<ProjectedEvent>()

        var currentDate = maxOf(scheduleStart, fromDate)

        // Align to schedule interval if started before fromDate
        if (scheduleStart < fromDate) {
            val daysSinceStart = scheduleStart.daysUntil(fromDate).toLong()
            val remainder = daysSinceStart % schedule.frequencyValue
            if (remainder > 0) {
                currentDate = fromDate.plus((schedule.frequencyValue - remainder).toInt(), DateTimeUnit.DAY)
            }
        }

        while (currentDate <= toDate &&
            (scheduleEnd == null || currentDate <= scheduleEnd)
        ) {
            val scheduledTimestamp = LocalDateTime(currentDate, timeOfDay)
                .toInstant(tz)
                .toEpochMilliseconds()

            events.add(
                ProjectedEvent(
                    scheduleId = schedule.id,
                    medicationId = schedule.medicationId,
                    scheduledTime = scheduledTimestamp,
                    dose = schedule.dose,
                    doseDate = currentDate,
                ),
            )

            currentDate = currentDate.plus(schedule.frequencyValue, DateTimeUnit.DAY)
        }

        return events
    }

    private fun generateDaysOfWeekEvents(
        schedule: Schedule,
        scheduleStart: LocalDate,
        scheduleEnd: LocalDate?,
        fromDate: LocalDate,
        toDate: LocalDate,
        timeOfDay: LocalTime,
        tz: TimeZone,
    ): List<ProjectedEvent> {
        val events = mutableListOf<ProjectedEvent>()

        val daysOfWeek = schedule.daysOfWeek
            ?.split(",")
            ?.mapNotNull { token -> runCatching { DayOfWeek.valueOf(token.trim()) }.getOrNull() }
            ?.toSet()
            ?: return events

        var currentDate = maxOf(scheduleStart, fromDate)

        while (currentDate <= toDate &&
            (scheduleEnd == null || currentDate <= scheduleEnd)
        ) {
            if (daysOfWeek.contains(currentDate.dayOfWeek)) {
                val scheduledTimestamp = LocalDateTime(currentDate, timeOfDay)
                    .toInstant(tz)
                    .toEpochMilliseconds()

                events.add(
                    ProjectedEvent(
                        scheduleId = schedule.id,
                        medicationId = schedule.medicationId,
                        scheduledTime = scheduledTimestamp,
                        dose = schedule.dose,
                        doseDate = currentDate,
                    ),
                )
            }

            currentDate = currentDate.plus(1, DateTimeUnit.DAY)
        }

        return events
    }

    /**
     * Generate a dose overview for a given day.
     * Used by both BugReportService and debug ViewModels.
     * Returns medicationId only — callers resolve names as needed.
     */
    suspend fun getDoseOverview(
        dayStartMs: Long,
        dayEndMs: Long,
        nowMs: Long,
    ): me.juliana.hellomeds.data.support.DoseOverviewDiagnostic {
        val events = projectEvents(dayStartMs, dayEndMs).sortedBy { it.scheduledTime }

        val doses = events.map { event ->
            val med = medicationDao.getByIdSync(event.medicationId)
            me.juliana.hellomeds.data.support.DoseDiagnostic(
                medicationId = event.medicationId,
                dose = event.dose,
                strengthUnit = med?.strengthUnit?.value,
                scheduledTime = event.scheduledTime,
                status = event.historyRecord?.status ?: "PENDING",
                isOverdue = event.isPending && event.scheduledTime < nowMs,
            )
        }

        return me.juliana.hellomeds.data.support.DoseOverviewDiagnostic(
            totalCount = doses.size,
            takenCount = doses.count {
                it.status == MedicationHistory.STATUS_TAKEN || it.status == MedicationHistory.STATUS_AUTO_TAKEN
            },
            pendingCount = doses.count { it.status == "PENDING" },
            skippedCount = doses.count {
                it.status == MedicationHistory.STATUS_SKIPPED ||
                    it.status == MedicationHistory.STATUS_AUTO_SKIPPED
            },
            overdueCount = doses.count { it.isOverdue },
            doses = doses,
        )
    }

    /**
     * Count upcoming pending events in 24h and 7d windows, with timezone info.
     */
    suspend fun getUpcomingEventsDiagnostic(nowMs: Long): me.juliana.hellomeds.data.support.UpcomingEventsDiagnostic {
        val next24h = projectEvents(nowMs, nowMs + 24 * 3600_000L).count { it.isPending }
        val next7d = projectEvents(nowMs, nowMs + 7 * 24 * 3600_000L).count { it.isPending }
        val nextEvent = findNextPendingEvent(nowMs)
        val tz = TimeZone.currentSystemDefault()
        val nowInstant = Instant.fromEpochMilliseconds(nowMs)
        val localDt = nowInstant.toLocalDateTime(tz)
        val offsetSeconds = (
            (
                localDt.toInstant(
                    kotlinx.datetime.UtcOffset.ZERO,
                ).toEpochMilliseconds() - nowMs
                ) / 1000
            ).toInt()
        return me.juliana.hellomeds.data.support.UpcomingEventsDiagnostic(
            next24hCount = next24h,
            next7dCount = next7d,
            nextEventTime = nextEvent?.scheduledTime,
            timezoneId = tz.id,
            utcOffsetSeconds = offsetSeconds,
        )
    }
}
