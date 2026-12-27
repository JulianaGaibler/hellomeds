// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.model.getCycleDay
import kotlin.time.Instant

enum class CycleTransitionType {
    /** First active day of a cycle. */
    START,

    /** First break day. */
    END,
}

data class CycleTransition(
    val medicationId: Int,
    val type: CycleTransitionType,
    val date: LocalDate,
    val atMillis: Long,
)

/** Finds the days on which cyclic medications start a cycle or a break. */
class CycleTransitionPlanner(
    private val medicationDao: MedicationDao,
    private val scheduleDao: ScheduleDao,
) {

    suspend fun transitionsBetween(
        fromExclusive: Long,
        toInclusive: Long,
        zone: TimeZone = TimeZone.currentSystemDefault(),
    ): List<CycleTransition> = findTransitions(
        medicationDao.getAllSuspend(),
        scheduleDao.getNonArchived(),
        fromExclusive,
        toInclusive,
        zone,
    )

    companion object {
        /** Local time of day at which a transition is announced. */
        val NOTICE_TIME = LocalTime(9, 0)

        /** Transitions announced in `(fromExclusive, toInclusive]`, soonest first. */
        fun findTransitions(
            medications: List<Medication>,
            schedules: List<Schedule>,
            fromExclusive: Long,
            toInclusive: Long,
            zone: TimeZone,
        ): List<CycleTransition> {
            fun dateOf(millis: Long, dateZone: TimeZone) =
                Instant.fromEpochMilliseconds(millis).toLocalDateTime(dateZone).date

            val firstDate = dateOf(fromExclusive, zone)
            val lastDate = dateOf(toInclusive, zone)
            val schedulesByMedication = schedules.filterNot { it.isArchived }.groupBy { it.medicationId }
            val transitions = mutableListOf<CycleTransition>()

            for (medication in medications) {
                if (medication.isArchived) continue
                val ranges = schedulesByMedication[medication.id].orEmpty().map { schedule ->
                    val dateZone = schedule.dateZone(zone)
                    dateOf(schedule.startDate, dateZone) to schedule.endDate?.let { dateOf(it, dateZone) }
                }
                if (ranges.isEmpty()) continue

                var date = firstDate
                while (date <= lastDate) {
                    val info = getCycleDay(medication, date) ?: break
                    val type = when {
                        info.dayInCycle == 0 -> CycleTransitionType.START
                        // A break of 0 days never reaches this index
                        info.dayInCycle == medication.cycleDaysActive -> CycleTransitionType.END
                        else -> null
                    }
                    if (type != null && ranges.any { (start, end) -> date >= start && (end == null || date <= end) }) {
                        val at = LocalDateTime(date, NOTICE_TIME).toInstant(zone).toEpochMilliseconds()
                        if (at > fromExclusive && at <= toInclusive) {
                            transitions.add(CycleTransition(medication.id, type, date, at))
                        }
                    }
                    date = date.plus(1, DateTimeUnit.DAY)
                }
            }
            return transitions.sortedBy { it.atMillis }
        }
    }
}
