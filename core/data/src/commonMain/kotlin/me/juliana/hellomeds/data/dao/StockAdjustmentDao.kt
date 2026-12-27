// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.juliana.hellomeds.data.database.entities.StockAdjustment

@Dao
interface StockAdjustmentDao {

    @Insert
    suspend fun insert(adjustment: StockAdjustment): Long

    @Update
    suspend fun update(adjustment: StockAdjustment)

    /** In the order they were entered. */
    @Query("SELECT * FROM stock_adjustments WHERE medicationId = :medicationId ORDER BY id")
    fun getByMedicationId(medicationId: Int): Flow<List<StockAdjustment>>

    @Query("SELECT * FROM stock_adjustments WHERE medicationId = :medicationId ORDER BY id")
    suspend fun getByMedicationIdSync(medicationId: Int): List<StockAdjustment>

    @Query("DELETE FROM stock_adjustments WHERE medicationId = :medicationId")
    suspend fun deleteByMedicationId(medicationId: Int)

    @Query("DELETE FROM stock_adjustments WHERE medicationId = :medicationId AND timestamp < :cutoffTimestamp")
    suspend fun deleteBefore(medicationId: Int, cutoffTimestamp: Long)
}
