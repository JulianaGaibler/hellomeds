// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.LocalDate
import me.juliana.hellomeds.data.database.entities.MedicationHistory

@Dao
interface MedicationHistoryDao {
    /**
     * Insert a history row. Returns the new rowId, or -1 if the row was ignored due to
     * the unique (medicationId, scheduleId, scheduledTime) index. Callers that already
     * checked `findByCompositeKey` inside a transaction will never observe -1; the
     * IGNORE means a dose logged concurrently always wins over paths that insert without a
     * prior lookup, such as `UnloggedDoseResolver`.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(history: MedicationHistory): Long

    @Update
    suspend fun update(history: MedicationHistory)

    @Query("SELECT * FROM medication_history WHERE id = :id")
    fun getById(id: Int): Flow<MedicationHistory?>

    @Query("SELECT * FROM medication_history WHERE id = :id")
    suspend fun getByIdSync(id: Int): MedicationHistory?

    @Query(
        "SELECT * FROM medication_history WHERE medicationId = :medicationId ORDER BY COALESCE(scheduledTime, takenTime) DESC",
    )
    fun getByMedicationId(medicationId: Int): Flow<List<MedicationHistory>>

    @Query("SELECT * FROM medication_history WHERE scheduleId = :scheduleId ORDER BY scheduledTime DESC")
    fun getByScheduleId(scheduleId: Int): Flow<List<MedicationHistory>>

    /**
     * Get history records in a time range (for tracking screen + completion status).
     * Matches on scheduledTime for scheduled doses, or takenTime for as-needed doses.
     */
    @Query(
        """
    SELECT * FROM medication_history
    WHERE (scheduledTime >= :startTime AND scheduledTime < :endTime)
       OR (scheduledTime IS NULL AND takenTime >= :startTime AND takenTime < :endTime)
    ORDER BY COALESCE(scheduledTime, takenTime) ASC
    """,
    )
    fun getInTimeRange(startTime: Long, endTime: Long): Flow<List<MedicationHistory>>

    /**
     * Suspend version for one-shot queries (e.g. ScheduleProjector).
     */
    @Query(
        """
    SELECT * FROM medication_history
    WHERE (scheduledTime >= :startTime AND scheduledTime < :endTime)
       OR (scheduledTime IS NULL AND takenTime >= :startTime AND takenTime < :endTime)
    ORDER BY COALESCE(scheduledTime, takenTime) ASC
    """,
    )
    suspend fun getInTimeRangeSuspend(startTime: Long, endTime: Long): List<MedicationHistory>

    /**
     * Get all history for reactive flows (e.g. completion status calculator).
     */
    @Query("SELECT * FROM medication_history WHERE scheduleId = :scheduleId AND doseDate = :doseDate LIMIT 1")
    suspend fun findByDose(scheduleId: Int, doseDate: LocalDate): MedicationHistory?

    @Query("SELECT MAX(doseDate) FROM medication_history WHERE scheduleId = :scheduleId")
    suspend fun latestDoseDate(scheduleId: Int): LocalDate?

    /** Records a projection needs: scheduled ones by dose date, all of them also by time. */
    @Query(
        """
    SELECT * FROM medication_history
    WHERE (doseDate >= :fromDate AND doseDate <= :toDate)
       OR (scheduledTime >= :startTime AND scheduledTime < :endTime)
       OR (scheduledTime IS NULL AND takenTime >= :startTime AND takenTime < :endTime)
    """,
    )
    suspend fun getForProjection(
        fromDate: LocalDate,
        toDate: LocalDate,
        startTime: Long,
        endTime: Long,
    ): List<MedicationHistory>

    @Query("SELECT * FROM medication_history ORDER BY COALESCE(scheduledTime, takenTime) DESC")
    fun getAll(): Flow<List<MedicationHistory>>

    /**
     * Update status, dose, and taken time on an existing record (for upsert-style dedup).
     */
    /** Mark a record skipped, clearing the dose and time it was taken at. */
    /**
     * Delete a history record (for undo/revert operations).
     */
    @Query("DELETE FROM medication_history WHERE id = :id")
    suspend fun deleteById(id: Int)

    /**
     * Count TAKEN and AUTO_TAKEN history records for a medication since a given timestamp.
     * Used for depletion reminder calculation.
     */
    @Query(
        """
    SELECT COALESCE(SUM(COALESCE(actualDose, scheduledDose)), 0) FROM medication_history
    WHERE medicationId = :medicationId
      AND status IN ('TAKEN', 'AUTO_TAKEN')
      AND COALESCE(takenTime, scheduledTime) >= :sinceTimestamp
  """,
    )
    suspend fun unitsTakenSince(medicationId: Int, sinceTimestamp: Long): Double

    /**
     * Delete all history records for a medication (used by backup REPLACE import).
     */
    @Query("DELETE FROM medication_history WHERE medicationId = :medicationId")
    suspend fun deleteByMedicationId(medicationId: Int)

    /**
     */
    @Query(
        """
    DELETE FROM medication_history
    WHERE medicationId = :medicationId
      AND COALESCE(scheduledTime, takenTime, createdAt) < :cutoffTimestamp
  """,
    )
    suspend fun deleteForMedicationOlderThan(medicationId: Int, cutoffTimestamp: Long): Int

    /** Called by periodic cleanup to keep the database size bounded. */
    @Query(
        """
    DELETE FROM medication_history
    WHERE COALESCE(scheduledTime, takenTime, createdAt) < :cutoffTimestamp
  """,
    )
    suspend fun deleteOlderThan(cutoffTimestamp: Long): Int

    @Query("SELECT * FROM medication_history WHERE medicationId = :medicationId")
    suspend fun getByMedicationIdSync(medicationId: Int): List<MedicationHistory>
}
