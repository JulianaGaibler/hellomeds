// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.database.entities.ScheduleRevision
import me.juliana.hellomeds.data.util.startOfDayMillis

@Dao
interface ScheduleDao {
    @Insert
    suspend fun insert(schedule: Schedule): Long

    @Update
    suspend fun update(schedule: Schedule)

    @Delete
    suspend fun delete(schedule: Schedule)

    @Query("SELECT * FROM schedules WHERE deletedAt IS NULL")
    fun getAll(): Flow<List<Schedule>>

    /** Every schedule, including archived and deleted ones, whose past doses still show. */
    @Query("SELECT * FROM schedules")
    suspend fun getAllForProjection(): List<Schedule>

    @Query("SELECT * FROM schedules")
    fun observeAllForProjection(): Flow<List<Schedule>>

    @Insert
    suspend fun insertRevision(revision: ScheduleRevision): Long

    @Query("SELECT * FROM schedule_revisions")
    suspend fun getRevisions(): List<ScheduleRevision>

    @Query("SELECT * FROM schedule_revisions")
    fun observeRevisions(): Flow<List<ScheduleRevision>>

    @Query("SELECT * FROM schedules WHERE id = :id")
    fun getById(id: Int): Flow<Schedule?>

    @Query("SELECT * FROM schedules WHERE medicationId = :medicationId AND deletedAt IS NULL")
    fun getByMedicationId(medicationId: Int): Flow<List<Schedule>>

    /**
     * Schedules that can still produce events today or later. `endDate` is stored as local
     * midnight of the inclusive last day, so it is compared against the start of today.
     * Comparing against now would drop the schedule for its whole final day.
     */
    @Query("SELECT * FROM schedules WHERE isArchived = 0 AND (endDate IS NULL OR endDate >= :startOfToday)")
    fun getActive(startOfToday: Long = startOfDayMillis()): Flow<List<Schedule>>

    /**
     * All schedules not manually archived, including ended ones, whose past doses still
     * need projecting.
     */
    @Query("SELECT * FROM schedules WHERE isArchived = 0")
    suspend fun getNonArchived(): List<Schedule>

    @Query("SELECT * FROM schedules WHERE isArchived = 0")
    fun observeNonArchived(): Flow<List<Schedule>>
}
