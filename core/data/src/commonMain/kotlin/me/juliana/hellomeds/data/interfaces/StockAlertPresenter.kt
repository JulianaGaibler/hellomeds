// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.interfaces

import me.juliana.hellomeds.data.database.entities.Medication

/** Platform notifications for stock. `show` returns false when nothing could be posted. */
interface StockAlertPresenter {
    /** True where alerts for later must be scheduled, because no background job will run. */
    val schedulesAhead: Boolean get() = false

    suspend fun showLowStock(medication: Medication, total: Double): Boolean

    fun dismissLowStock(medicationId: Int)

    /** Schedules the low stock notification at [atMillis], or cancels it when null. */
    suspend fun scheduleLowStock(medication: Medication, total: Double, atMillis: Long?) {}

    suspend fun showContainerEmpty(medication: Medication, unitsTaken: Double): Boolean

    fun dismissContainerEmpty(medicationId: Int)
}
