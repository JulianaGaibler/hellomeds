// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.support

import kotlinx.coroutines.flow.first
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.service.StockReader

suspend fun getStockDiagnostic(medicationDao: MedicationDao, reader: StockReader): StockDiagnostic {
    val tracked = medicationDao.getStockTracked().first()
    val levels = tracked.map { it to reader.level(it).total }
    val lowStock = levels.filter { (medication, total) ->
        medication.lowStockThreshold?.let { total <= it } == true
    }
    return StockDiagnostic(
        trackedMedicationCount = tracked.size,
        lowStockMedications = lowStock.map { (medication, total) ->
            StockMedicationDiagnostic(
                medicationId = medication.id,
                currentQuantity = total,
                lowStockThreshold = medication.lowStockThreshold,
                trackingPrecision = medication.trackingPrecision?.name ?: "UNKNOWN",
            )
        },
    )
}
