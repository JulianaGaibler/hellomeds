// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.datetime.TimeZone
import me.juliana.hellomeds.data.database.migrations.Migration7To8
import me.juliana.hellomeds.data.database.migrations.Migration8To9
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class MigrationTest {

    @OptIn(ExperimentalForeignApi::class)
    private val schemas = checkNotNull(getenv("ROOM_SCHEMAS")) { "ROOM_SCHEMAS is not set" }.toKString()

    private val file = NSTemporaryDirectory() + NSUUID().UUIDString + ".db"

    private fun millis(iso: String) = Instant.parse(iso).toEpochMilliseconds()

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun upgradeFrom7_derivesDoseDatesAndKeepsShownStock() {
        val helper = MigrationTestHelper(
            schemaDirectoryPath = schemas,
            fileName = file,
            driver = BundledSQLiteDriver(),
            databaseClass = AppDatabase::class,
            databaseFactory = { AppDatabaseConstructor.initialize() },
        )
        val from = millis("2026-03-01T00:00:00Z")
        helper.createDatabase(7).use { db ->
            db.execSQL(
                "INSERT INTO importance_labels (id, name, shouldRemind, isCritical, isAlarm, hasFollowUps, " +
                    "followUpCount, followUpIntervalMinutes) VALUES (1, 'l', 1, 0, 0, 0, 0, 0)",
            )
            db.execSQL(
                "INSERT INTO medications (id, name, type, shape, importanceLabelId, isArchived, createdAt, " +
                    "foregroundShape, backgroundShape, stockTrackingEnabled, lowStockAlertSent, " +
                    "depletionReminderEnabled, depletionAlertSent, cycleType, cycleHasPlacebos, timeZoneMode, " +
                    "displayOrder) VALUES (1, 'm', 'TABLET', '', 1, 0, 0, 'CIRCLE', 'CIRCLE', 0, 0, 0, 0, " +
                    "'NONE', 0, 'LOCAL', 0)",
            )
            // Created in Tokyo, so 08:00 there is 23:00 UTC of the day before.
            db.execSQL(
                "INSERT INTO schedules (id, medicationId, dose, startDate, timeOfDay, frequencyType, " +
                    "frequencyValue, isArchived, originTimeZone, createdAt, resolveFrom) " +
                    "VALUES (1, 1, 1.0, $from, '08:00', 'INTERVAL', 1, 0, 'Asia/Tokyo', $from, $from)",
            )
            db.insertDose(1, "2026-03-04T23:00:00Z") // March 5 in Tokyo, matches its time there
            db.insertDose(2, "2026-03-06T08:00:00Z") // March 6, matches in the device zone
            db.insertDose(3, "2026-03-07T12:00:00Z") // The time was edited since, so the origin zone decides
            db.insertDose(4, "2026-03-07T13:00:00Z") // A second row for March 7

            // Exact tracking where only dose 1 ever deducted.
            db.execSQL("UPDATE medications SET stockTrackingEnabled = 1, trackingPrecision = 'EXACT'")
            db.insertLedgerRow(1, 30.0, "2026-03-02T00:00:00Z", "INITIAL_STOCK", historyId = null)
            db.insertLedgerRow(1, -1.0, "2026-03-05T00:00:00Z", "INTAKE", historyId = 1)
            // Two containers of 10, the first opened five days before the upgrade at one a day.
            db.execSQL(
                "INSERT INTO medications (id, name, type, shape, importanceLabelId, isArchived, createdAt, " +
                    "foregroundShape, backgroundShape, stockTrackingEnabled, trackingPrecision, " +
                    "packagingQuantity, containerStartedAt, lowStockAlertSent, depletionReminderEnabled, " +
                    "depletionAlertSent, cycleType, cycleHasPlacebos, timeZoneMode, displayOrder) VALUES " +
                    "(2, 'c', 'TABLET', '', 1, 0, 0, 'CIRCLE', 'CIRCLE', 1, 'ESTIMATED', 10.0, " +
                    "${millis("2026-03-05T12:00:00Z")}, 0, 0, 0, 'NONE', 0, 'LOCAL', 1)",
            )
            db.execSQL(
                "INSERT INTO schedules (id, medicationId, dose, startDate, timeOfDay, frequencyType, " +
                    "frequencyValue, isArchived, createdAt, resolveFrom) " +
                    "VALUES (2, 2, 1.0, $from, '08:00', 'INTERVAL', 1, 0, $from, $from)",
            )
            db.insertLedgerRow(2, 2.0, "2026-03-05T12:00:00Z", "INITIAL_STOCK", historyId = null)
        }

        val migration = Migration7To8(
            deviceZone = { TimeZone.UTC },
            now = { millis("2026-03-10T12:00:00Z") },
        )
        val stock = Migration8To9(now = { millis("2026-03-10T12:00:00Z") })
        helper.runMigrationsAndValidate(9, listOf(migration, stock)).use { db ->
            assertEquals(
                listOf("1 2026-03-05", "2 2026-03-06", "3 null", "4 2026-03-07"),
                db.rows("SELECT id || ' ' || COALESCE(doseDate, 'null') FROM medication_history ORDER BY id"),
            )
            assertEquals(
                listOf("2026-03-01T00:00 2026-03-01T00:00 2026-03-11"),
                db.rows("SELECT floor || ' ' || autoFrom || ' ' || legacyUntil FROM schedules WHERE id = 1"),
            )
            // The counts equal what was shown: 29 doses, and 15 doses in two containers.
            assertEquals(
                listOf("1 30.0 null", "1 29.0 null", "2 20.0 null", "2 15.0 2.0"),
                db.rows(
                    "SELECT medicationId || ' ' || quantity || ' ' || COALESCE(statedContainers, 'null') " +
                        "FROM stock_adjustments ORDER BY medicationId, id",
                ),
            )
            // A dose that never deducted stays without effect when undone.
            assertEquals(
                listOf("1 1.0 0", "2 1.0 1"),
                db.rows(
                    "SELECT id || ' ' || covered || ' ' || exempt FROM medication_history WHERE id < 3 ORDER BY id",
                ),
            )
        }
        NSFileManager.defaultManager.removeItemAtPath(file, null)
    }

    private fun SQLiteConnection.insertDose(id: Int, time: String) = execSQL(
        "INSERT INTO medication_history (id, medicationId, scheduleId, scheduledTime, scheduledDose, status, " +
            "createdAt) VALUES ($id, 1, 1, ${millis(time)}, 1.0, 'TAKEN', 0)",
    )

    private fun SQLiteConnection.insertLedgerRow(
        medicationId: Int,
        change: Double,
        time: String,
        type: String,
        historyId: Int?,
    ) = execSQL(
        "INSERT INTO stock_adjustments (medicationId, historyId, quantityChange, timestamp, adjustmentType) " +
            "VALUES ($medicationId, $historyId, $change, ${millis(time)}, '$type')",
    )

    private fun SQLiteConnection.rows(sql: String): List<String> = prepare(sql).use { statement ->
        buildList { while (statement.step()) add(statement.getText(0)) }
    }
}
