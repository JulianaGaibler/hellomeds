// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database.entities

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import me.juliana.hellomeds.data.util.currentTimeMillis

/**
 * A stock number the user gave: a count (the level at that moment) or a refill (added to it).
 * Doses when the container capacity is known or tracking is exact, containers otherwise.
 */
@Entity(
    tableName = "stock_adjustments",
    foreignKeys = [
        ForeignKey(
            entity = Medication::class,
            parentColumns = ["id"],
            childColumns = ["medicationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("medicationId")],
)
data class StockAdjustment(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val medicationId: Int,
    val quantity: Double,
    val timestamp: Long = currentTimeMillis(),
    val adjustmentType: String,
    val notes: String? = null,
    /** Containers this count stands for. Null for refills and unit counts. */
    val statedContainers: Double? = null,
    /**
     * Set while a container opened before the first schedule existed still has to be drained
     * for the days since then.
     */
    val backdatedFrom: Long? = null,
)
