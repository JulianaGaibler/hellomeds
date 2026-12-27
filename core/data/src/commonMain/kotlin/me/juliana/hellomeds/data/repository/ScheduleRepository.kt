// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.repository

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.interfaces.ScheduleReconciler
import me.juliana.hellomeds.data.interfaces.StockContainerAnchor
import me.juliana.hellomeds.data.service.DefinitionChange
import me.juliana.hellomeds.data.service.DoseKey
import me.juliana.hellomeds.data.service.DueDose
import me.juliana.hellomeds.data.service.DueDoseChoice
import me.juliana.hellomeds.data.service.ScheduleEditor
import kotlin.time.Clock

/**
 * Writes go through [ScheduleEditor] and run under [NonCancellable]: they may wait on the
 * resolver's lock during a long backfill, and a caller leaving the screen (viewModelScope
 * cancelled) must not drop the user's edit.
 */
class ScheduleRepository(
    private val scheduleDao: ScheduleDao,
    private val reconciler: ScheduleReconciler,
    private val stockAnchor: StockContainerAnchor,
    private val editor: ScheduleEditor,
    private val clock: Clock = Clock.System,
) {

    fun getAll(): Flow<List<Schedule>> = scheduleDao.getAll()

    fun getActive(): Flow<List<Schedule>> = scheduleDao.getActive()

    fun getById(id: Int): Flow<Schedule?> = scheduleDao.getById(id)

    fun getByMedicationId(medicationId: Int): Flow<List<Schedule>> = scheduleDao.getByMedicationId(medicationId)

    suspend fun insert(schedule: Schedule): Long = withContext(NonCancellable) {
        val snapshot = stockAnchor.snapshotBeforeRateChange(schedule.medicationId)
        val id = editor.create(schedule)
        stockAnchor.reanchorAfterRateChange(schedule.medicationId, snapshot)
        reconciler.reconcile()
        id
    }

    /** The due doses to ask about before saving [schedule] as an edit. */
    suspend fun dueDosesForUpdate(schedule: Schedule): List<DueDose> = editor.dueDoses(edit(schedule))

    /** The due doses to ask about before archiving or deleting [schedule]. */
    suspend fun dueDosesForRemoval(schedule: Schedule): List<DueDose> =
        editor.dueDoses(change(schedule) { it.copy(isArchived = true) })

    suspend fun update(schedule: Schedule, choices: Map<DoseKey, DueDoseChoice> = emptyMap()) =
        apply(edit(schedule), choices)

    suspend fun delete(schedule: Schedule, choices: Map<DoseKey, DueDoseChoice> = emptyMap()) {
        val deletedAt = clock.now().toEpochMilliseconds()
        apply(change(schedule) { it.copy(isArchived = true, deletedAt = deletedAt) }, choices)
    }

    suspend fun archive(scheduleId: Int, choices: Map<DoseKey, DueDoseChoice> = emptyMap()) {
        val schedule = scheduleDao.getById(scheduleId).first() ?: return
        apply(change(schedule) { it.copy(isArchived = true) }, choices)
    }

    suspend fun unarchive(scheduleId: Int) {
        val schedule = scheduleDao.getById(scheduleId).first() ?: return
        apply(change(schedule) { it.copy(isArchived = false) })
    }

    private fun edit(schedule: Schedule) = change(schedule) { schedule }

    private fun change(schedule: Schedule, transform: (Schedule) -> Schedule) =
        DefinitionChange(schedule.medicationId, listOf(schedule.id), transform)

    private suspend fun apply(change: DefinitionChange, choices: Map<DoseKey, DueDoseChoice> = emptyMap()) =
        withContext(NonCancellable) {
            val snapshot = stockAnchor.snapshotBeforeRateChange(change.medicationId)
            editor.apply(change, choices)
            stockAnchor.reanchorAfterRateChange(change.medicationId, snapshot)
            reconciler.reconcile()
        }
}
