// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database.migrations

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.service.deriveDoseDate
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Gives every scheduled dose its date as identity and prepares schedules for versioned
 * definitions. `resolveFrom` becomes the floor and the cutoff of the current definition.
 */
class Migration7To8(
    private val deviceZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : Migration(7, 8) {

    private class ScheduleInfo(val timeOfDay: String, val originTimeZone: String?)

    override fun migrate(connection: SQLiteConnection) {
        val schedules = migrateSchedules(connection)
        migrateHistory(connection, schedules)
        createRevisions(connection)
    }

    private fun migrateSchedules(connection: SQLiteConnection): Map<Long, ScheduleInfo> {
        listOf("fromDate TEXT", "floor TEXT", "autoFrom TEXT", "deletedAt INTEGER", "legacyUntil TEXT")
            .forEach { connection.execSQL("ALTER TABLE schedules ADD COLUMN $it") }

        val schedules = mutableMapOf<Long, ScheduleInfo>()
        val updates = mutableListOf<Triple<Long, String, String>>()
        connection.prepare(
            """
            SELECT s.id, s.timeOfDay, s.originTimeZone, s.resolveFrom, s.createdAt,
                   m.timeZoneMode, m.anchorTimeZone
            FROM schedules s JOIN medications m ON m.id = s.medicationId
            """.trimIndent(),
        ).use { row ->
            while (row.step()) {
                val id = row.getLong(0)
                val origin = row.textOrNull(2)
                schedules[id] = ScheduleInfo(row.getText(1), origin)

                val anchor = row.textOrNull(6) ?: origin
                val zone = anchor
                    ?.takeIf { row.getText(5) == "FIXED" }
                    ?.let { runCatching { TimeZone.of(it) }.getOrNull() }
                    ?: deviceZone()
                val from = row.getLong(3).takeIf { it > 0 } ?: row.getLong(4)
                val cutoff = Instant.fromEpochMilliseconds(from).toLocalDateTime(zone)
                val tomorrow = Instant.fromEpochMilliseconds(now()).toLocalDateTime(zone).date
                    .plus(1, DateTimeUnit.DAY)
                updates += Triple(id, cutoff.toString(), tomorrow.toString())
            }
        }
        connection.prepare("UPDATE schedules SET floor = ?, autoFrom = ?, legacyUntil = ? WHERE id = ?")
            .use { update ->
                for ((id, cutoff, legacyUntil) in updates) {
                    update.reset()
                    update.bindText(1, cutoff)
                    update.bindText(2, cutoff)
                    update.bindText(3, legacyUntil)
                    update.bindLong(4, id)
                    update.step()
                }
            }
        connection.execSQL("ALTER TABLE schedules DROP COLUMN resolveFrom")
        return schedules
    }

    private fun migrateHistory(connection: SQLiteConnection, schedules: Map<Long, ScheduleInfo>) {
        connection.execSQL("ALTER TABLE medication_history ADD COLUMN doseDate TEXT")
        connection.execSQL("DROP INDEX IF EXISTS `index_medication_history_dedup`")

        // Newest first: a second row for one dose keeps no date and stays as an extra entry.
        val used = mutableSetOf<Pair<Long, LocalDate>>()
        val dates = mutableListOf<Pair<Long, LocalDate>>()
        connection.prepare(
            """
            SELECT id, scheduleId, scheduledTime FROM medication_history
            WHERE scheduleId IS NOT NULL AND scheduledTime IS NOT NULL
            ORDER BY id DESC
            """.trimIndent(),
        ).use { row ->
            while (row.step()) {
                val scheduleId = row.getLong(1)
                val schedule = schedules[scheduleId]
                val date = deriveDoseDate(
                    row.getLong(2),
                    schedule?.timeOfDay,
                    schedule?.originTimeZone,
                    deviceZone(),
                )
                if (used.add(scheduleId to date)) dates += row.getLong(0) to date
            }
        }
        connection.prepare("UPDATE medication_history SET doseDate = ? WHERE id = ?").use { update ->
            for ((id, date) in dates) {
                update.reset()
                update.bindText(1, date.toString())
                update.bindLong(2, id)
                update.step()
            }
        }
        connection.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_medication_history_dedup` " +
                "ON `medication_history` (`medicationId`, `scheduleId`, `doseDate`)",
        )
    }

    private fun createRevisions(connection: SQLiteConnection) {
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `schedule_revisions` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `scheduleId` INTEGER NOT NULL,
                `fromDate` TEXT NOT NULL, `untilDate` TEXT NOT NULL, `dose` REAL NOT NULL,
                `startDate` INTEGER NOT NULL, `endDate` INTEGER, `timeOfDay` TEXT NOT NULL,
                `frequencyType` TEXT NOT NULL, `frequencyValue` INTEGER NOT NULL, `daysOfWeek` TEXT,
                `isArchived` INTEGER NOT NULL, `originTimeZone` TEXT, `autoFrom` TEXT,
                `cycleType` TEXT NOT NULL, `cycleDaysActive` INTEGER, `cycleDaysBreak` INTEGER,
                `cycleHasPlacebos` INTEGER NOT NULL, `cycleStartDate` TEXT, `timeZoneMode` TEXT NOT NULL,
                `anchorTimeZone` TEXT,
                FOREIGN KEY(`scheduleId`) REFERENCES `schedules`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_schedule_revisions_scheduleId` " +
                "ON `schedule_revisions` (`scheduleId`)",
        )
    }

    private fun SQLiteStatement.textOrNull(column: Int): String? = if (isNull(column)) null else getText(column)
}
