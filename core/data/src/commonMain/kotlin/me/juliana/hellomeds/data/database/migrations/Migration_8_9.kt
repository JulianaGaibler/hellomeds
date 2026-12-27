// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database.migrations

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import me.juliana.hellomeds.data.service.LegacyStock
import kotlin.time.Clock

/**
 * Replaces the stock ledger with events. Each tracked medication gets a count equal to the number
 * it showed before, and every logged dose counts as part of it.
 */
class Migration8To9(
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : Migration(8, 9) {

    private class Tracked(
        val id: Long,
        val enabled: Boolean,
        val estimated: Boolean,
        val capacity: Double?,
        val startedAt: Long?,
    )

    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE medications ADD COLUMN lastUserCountAt INTEGER")
        connection.execSQL("ALTER TABLE medications ADD COLUMN lowStockCrossingAt INTEGER")
        connection.execSQL("ALTER TABLE medication_history ADD COLUMN covered REAL NOT NULL DEFAULT 0")
        connection.execSQL("ALTER TABLE medication_history ADD COLUMN exempt INTEGER NOT NULL DEFAULT 0")

        val events = mutableListOf<StockAdjustment>()
        for (medication in medications(connection)) {
            events += convert(connection, medication)
        }
        coverHistory(connection)
        connection.execSQL(
            """
            UPDATE medications SET lastUserCountAt = (
                SELECT MAX(timestamp) FROM stock_adjustments
                WHERE medicationId = medications.id
                    AND adjustmentType IN ('INITIAL_STOCK', 'MANUAL_CORRECTION')
            )
            """.trimIndent(),
        )
        replaceAdjustments(connection, events)
        connection.execSQL("ALTER TABLE medications DROP COLUMN currentStockQuantity")
    }

    private fun medications(connection: SQLiteConnection): List<Tracked> = buildList {
        connection.prepare(
            """
            SELECT id, stockTrackingEnabled, trackingPrecision, packagingQuantity, containerStartedAt
            FROM medications
            """.trimIndent(),
        ).use { row ->
            while (row.step()) {
                add(
                    Tracked(
                        id = row.getLong(0),
                        enabled = row.getLong(1) != 0L,
                        estimated = !row.isNull(2) && row.getText(2) == "ESTIMATED",
                        capacity = if (row.isNull(3)) null else row.getDouble(3).takeIf { it > 0 },
                        startedAt = if (row.isNull(4)) null else row.getLong(4),
                    ),
                )
            }
        }
    }

    private fun convert(connection: SQLiteConnection, medication: Tracked): List<StockAdjustment> {
        val rows = mutableListOf<LegacyStock.Row>()
        connection.prepare(
            """
            SELECT quantityChange, timestamp, adjustmentType, notes FROM stock_adjustments
            WHERE medicationId = ? ORDER BY timestamp, id
            """.trimIndent(),
        ).use { row ->
            row.bindLong(1, medication.id)
            while (row.step()) {
                rows += LegacyStock.Row(row.getDouble(0), row.getLong(1), row.getText(2), row.textOrNull(3))
            }
        }
        val scale = if (medication.estimated) medication.capacity ?: 1.0 else 1.0
        val history = LegacyStock.events(medication.id.toInt(), rows, scale)
        if (!medication.enabled) return history

        val shown = rows.sumOf { it.change }
        val time = now()
        val level = if (medication.estimated && medication.capacity != null) {
            val anchor = rows.filter {
                it.type != StockAdjustmentType.INTAKE.value && it.type != StockAdjustmentType.MANUAL_CORRECTION.value
            }.maxOfOrNull { it.time }
            LegacyStock.containerDoses(
                containers = shown,
                capacity = medication.capacity,
                startedAt = medication.startedAt ?: anchor,
                dailyDoses = dailyDoses(connection, medication.id, time),
                at = time,
            )
        } else {
            shown
        }
        return history + StockAdjustment(
            medicationId = medication.id.toInt(),
            quantity = level,
            timestamp = time,
            adjustmentType = StockAdjustmentType.MANUAL_CORRECTION.value,
            statedContainers = shown.takeIf { medication.estimated },
        )
    }

    private fun dailyDoses(connection: SQLiteConnection, medicationId: Long, at: Long): Double {
        var total = 0.0
        connection.prepare(
            """
            SELECT dose, frequencyType, frequencyValue, daysOfWeek FROM schedules
            WHERE medicationId = ? AND isArchived = 0 AND deletedAt IS NULL
                AND (endDate IS NULL OR endDate >= ?)
            """.trimIndent(),
        ).use { row ->
            row.bindLong(1, medicationId)
            row.bindLong(2, at)
            while (row.step()) {
                val perDay = if (row.getText(1) == "DAYS_OF_WEEK") {
                    (row.textOrNull(3)?.split(",")?.size ?: 0) / 7.0
                } else {
                    1.0 / row.getLong(2).coerceAtLeast(1)
                }
                total += row.getDouble(0) * perDay
            }
        }
        return total
    }

    /** A dose that never deducted stock stays without effect when it is undone. */
    private fun coverHistory(connection: SQLiteConnection) {
        connection.execSQL(
            """
            UPDATE medication_history SET covered = COALESCE(actualDose, scheduledDose)
            WHERE status IN ('TAKEN', 'AUTO_TAKEN')
            """.trimIndent(),
        )
        connection.execSQL(
            """
            UPDATE medication_history SET exempt = 1
            WHERE status IN ('TAKEN', 'AUTO_TAKEN') AND id NOT IN (
                SELECT historyId FROM stock_adjustments WHERE historyId IS NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun replaceAdjustments(connection: SQLiteConnection, events: List<StockAdjustment>) {
        connection.execSQL("DROP TABLE stock_adjustments")
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `stock_adjustments` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `medicationId` INTEGER NOT NULL,
                `quantity` REAL NOT NULL, `timestamp` INTEGER NOT NULL, `adjustmentType` TEXT NOT NULL,
                `notes` TEXT, `statedContainers` REAL, `backdatedFrom` INTEGER,
                FOREIGN KEY(`medicationId`) REFERENCES `medications`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_stock_adjustments_medicationId` " +
                "ON `stock_adjustments` (`medicationId`)",
        )
        connection.prepare(
            """
            INSERT INTO stock_adjustments
                (medicationId, quantity, timestamp, adjustmentType, notes, statedContainers)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { insert ->
            for (event in events) {
                insert.reset()
                insert.bindLong(1, event.medicationId.toLong())
                insert.bindDouble(2, event.quantity)
                insert.bindLong(3, event.timestamp)
                insert.bindText(4, event.adjustmentType)
                event.notes?.let { insert.bindText(5, it) } ?: insert.bindNull(5)
                event.statedContainers?.let { insert.bindDouble(6, it) } ?: insert.bindNull(6)
                insert.step()
            }
        }
    }

    private fun SQLiteStatement.textOrNull(column: Int): String? = if (isNull(column)) null else getText(column)
}
