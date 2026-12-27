// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.repository

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.interfaces.ScheduleReconciler
import me.juliana.hellomeds.data.model.enums.BubbleFlowDirection
import me.juliana.hellomeds.data.service.DefinitionChange
import me.juliana.hellomeds.data.service.DoseKey
import me.juliana.hellomeds.data.service.DueDose
import me.juliana.hellomeds.data.service.DueDoseChoice
import me.juliana.hellomeds.data.service.ScheduleEditor
import me.juliana.hellomeds.data.service.StockAlerts
import me.juliana.hellomeds.data.util.TransactionRunner

class MedicationRepository(
    private val medicationDao: MedicationDao,
    private val scheduleDao: ScheduleDao,
    private val transactionRunner: TransactionRunner,
    private val reconciler: ScheduleReconciler,
    private val editor: ScheduleEditor,
    private val alerts: StockAlerts,
) {

    fun getAll(): Flow<List<Medication>> = medicationDao.getAll()

    fun getActive(): Flow<List<Medication>> = medicationDao.getActive()

    fun getArchived(): Flow<List<Medication>> = medicationDao.getArchived()

    fun getById(id: Int): Flow<Medication?> = medicationDao.getById(id)

    suspend fun insert(medication: Medication): Long {
        val nextOrder = medicationDao.getMaxActiveDisplayOrder() + 1
        return medicationDao.insert(medication.copy(displayOrder = nextOrder))
    }

    suspend fun update(medication: Medication) = edit(medication.id, { medication })

    /**
     * Applies [change] to the stored row. The edit screen can stay open while doses are logged
     * and stock changes, so saving a snapshot would write those fields back with old values.
     */
    suspend fun edit(
        medicationId: Int,
        change: (Medication) -> Medication,
        choices: Map<DoseKey, DueDoseChoice> = emptyMap(),
    ) = withContext(NonCancellable) {
        editor.apply(DefinitionChange(medicationId, medication = change), choices)
        // Refresh alarms to pick up any changes (importance label, name, etc.)
        reconciler.reconcile()
    }

    /** The due doses to ask about before applying [change]. */
    suspend fun dueDosesForEdit(medicationId: Int, change: (Medication) -> Medication): List<DueDose> =
        editor.dueDoses(DefinitionChange(medicationId, medication = change))

    /** The due doses to ask about before archiving or deleting the medication. */
    suspend fun dueDosesForRemoval(medicationId: Int): List<DueDose> =
        editor.dueDoses(DefinitionChange(medicationId, schedule = { it.copy(isArchived = true) }))

    suspend fun delete(medication: Medication) {
        medicationDao.delete(medication)
        alerts.dismiss(medication.id)
        compactDisplayOrder()
        // Cascades to schedules via FK, so reconcile to cancel stale alarms.
        reconciler.reconcile()
    }

    /** Archives a medication and its schedules. Past days keep their doses. */
    suspend fun archive(medicationId: Int, choices: Map<DoseKey, DueDoseChoice> = emptyMap()) =
        withContext(NonCancellable) {
            editor.apply(
                DefinitionChange(
                    medicationId,
                    schedule = { it.copy(isArchived = true) },
                    medication = { it.copy(isArchived = true) },
                ),
                choices,
            )
            compactDisplayOrder()
            reconciler.reconcile()
        }

    /** Unarchives a medication and its schedules. The archived days stay empty. */
    suspend fun unarchive(medicationId: Int) = withContext(NonCancellable) {
        editor.apply(
            DefinitionChange(
                medicationId,
                schedule = { it.copy(isArchived = false) },
                medication = { it.copy(isArchived = false) },
            ),
        )
        reconciler.reconcile()
    }

    /**
     * Gets medication with all its schedules
     */
    suspend fun getMedicationWithSchedules(medicationId: Int): MedicationWithSchedules? {
        val medication = medicationDao.getById(medicationId).first() ?: return null
        val schedules = scheduleDao.getByMedicationId(medicationId).first()
        return MedicationWithSchedules(medication, schedules)
    }

    /**
     * Compacts displayOrder values to be sequential after archive/delete operations.
     */
    private suspend fun compactDisplayOrder() {
        val active = medicationDao.getActive().first()
        active.forEachIndexed { index, medication ->
            if (medication.displayOrder != index) {
                medicationDao.updateDisplayOrder(medication.id, index)
            }
        }
    }

    suspend fun reorderMedications(medications: List<Medication>) {
        transactionRunner.run {
            // Update displayOrder for each medication based on its position in the list
            medications.forEachIndexed { index, medication ->
                medicationDao.updateDisplayOrder(medication.id, index)
            }
        }
    }

    suspend fun updateBubbleLayout(medicationId: Int, manualLayout: String?, flow: BubbleFlowDirection) {
        medicationDao.updateBubbleLayout(medicationId, manualLayout, flow)
    }
}
