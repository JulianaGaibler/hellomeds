// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import kotlin.math.max

/**
 * The stock ledger of earlier versions, where each row was a change and the level was their sum.
 * Used by the database migration and by old backups.
 */
object LegacyStock {

    data class Row(val change: Double, val time: Long, val type: String, val notes: String? = null)

    private const val DAY_MS = 86_400_000.0

    /**
     * The rows as events that carry the running level, times [scale]. Consumption rows only move
     * the level, because the log has them now.
     */
    fun events(medicationId: Int, rows: List<Row>, scale: Double): List<StockAdjustment> {
        var level = 0.0
        return rows.sortedBy { it.time }.mapNotNull { row ->
            level += row.change
            if (row.type == StockAdjustmentType.INTAKE.value) return@mapNotNull null
            val refill = row.type == StockAdjustmentType.REFILL.value
            StockAdjustment(
                medicationId = medicationId,
                quantity = (if (refill) row.change else level) * scale,
                timestamp = row.time,
                adjustmentType = row.type,
                notes = row.notes,
            )
        }
    }

    /**
     * The doses earlier versions showed for [containers] of [capacity], estimating the open one
     * from when it was started and the [dailyDoses] of the schedules.
     */
    fun containerDoses(containers: Double, capacity: Double, startedAt: Long?, dailyDoses: Double, at: Long): Double {
        if (containers <= 0) return 0.0
        val sealed = max(containers - 1, 0.0).toInt()
        val open = if (startedAt == null) {
            capacity
        } else {
            (capacity - (at - startedAt) / DAY_MS * dailyDoses).coerceIn(0.0, capacity)
        }
        return sealed * capacity + open
    }
}
