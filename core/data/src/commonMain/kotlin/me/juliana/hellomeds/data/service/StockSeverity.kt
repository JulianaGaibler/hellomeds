// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import me.juliana.hellomeds.data.database.entities.Medication

object StockSeverity {
    fun of(medication: Medication, currentStock: Double): String {
        val threshold = medication.lowStockThreshold ?: return "GOOD"

        return when {
            currentStock <= 0 -> "CRITICAL"
            currentStock <= threshold * 0.5 -> "CRITICAL"
            currentStock <= threshold -> "LOW"
            currentStock <= threshold * 1.5 -> "MEDIUM"
            else -> "GOOD"
        }
    }
}
