// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.backup

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import me.juliana.hellomeds.data.backup.model.ImportDecision
import me.juliana.hellomeds.data.backup.model.BackupData
import me.juliana.hellomeds.data.createMedication
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.service.TrackingHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackupRoundTripTest {

    private val mar1 = LocalDate(2026, 3, 1)
    private val mar2 = LocalDate(2026, 3, 2)

    private suspend fun TrackingHarness.export(withStock: Boolean): BackupData = BackupExportService(
        transactions,
        medications,
        database.importanceLabelDao(),
        schedules,
        history,
        stockEvents,
        reader,
    ).generateBackup(
        selectedMedicationIds = medications.getAllSuspend().map { it.id }.toSet(),
        includeSchedules = true,
        includeStockSettings = withStock,
        includeHistory = true,
    )

    private suspend fun TrackingHarness.import(backup: BackupData, decision: ImportDecision) = BackupImportService(
        transactions,
        medications,
        database.importanceLabelDao(),
        schedules,
        history,
        stockEvents,
        CountingReconciler(),
        reader,
        stock,
    ).executeImport(backup, mapOf(0 to decision))

    private suspend fun TrackingHarness.total() = reader.level(medications.getAllSuspend().single()).total

    @Test
    fun restoringKeepsStock_andPartialBackupsLeaveTheLocalLevel() = runTest {
        val source = TrackingHarness()
        source.travel(mar1, "00:00")
        val med = source.medication(createMedication())
        source.daily(med, mar1)
        source.stock.enableStockTracking(
            source.medications.getByIdSync(med)!!,
            TrackingPrecision.EXACT,
            30.0,
            null,
            null,
            null,
        )
        source.travel(mar2, "12:00")
        source.log.markAsTaken(source.day(mar1).single(), 2.0)
        source.log.markAsTaken(source.day(mar2).single(), 1.0)
        source.log.deleteHistoryRecord(source.day(mar2).single())

        val full = source.export(withStock = true)
        // What released apps read: no undone dose as history, and no events as changes.
        assertEquals(listOf("TAKEN"), full.medications.single().history.map { it.status })
        assertEquals(1, full.medications.single().unloggedHistory.size)
        assertTrue(full.medications.single().stockAdjustments.isEmpty())
        assertEquals(28.0, full.medications.single().stock?.currentStockQuantity)

        val target = TrackingHarness()
        target.travel(mar2, "13:00")
        target.import(full, ImportDecision.IMPORT_AS_NEW)
        assertEquals(28.0, target.total())

        target.stock.recordCorrection(target.medications.getAllSuspend().single().id, 10.0)
        target.import(source.export(withStock = false), ImportDecision.REPLACE)
        assertEquals(10.0, target.total())
    }

    @Test
    fun deletedSchedulesStayDeleted_andPartialBackupsOnlyReplaceTheirPart() = runTest {
        val source = TrackingHarness()
        source.travel(mar1, "00:00")
        val med = source.medication(createMedication())
        val schedule = source.daily(med, mar1)
        source.stock.enableStockTracking(
            source.medications.getByIdSync(med)!!,
            TrackingPrecision.EXACT,
            30.0,
            null,
            null,
            null,
        )
        source.travel(mar2, "12:00")
        source.log.markAsTaken(source.day(mar1).single(), 1.0)
        source.edit(schedule) { it.copy(isArchived = true, deletedAt = source.nowMs) }

        val full = source.export(withStock = true)
        // Released apps would revive it if it were listed with the others.
        assertTrue(full.medications.single().schedules.isEmpty())
        assertEquals(1, full.medications.single().deletedSchedules.size)
        assertEquals(1, full.medications.single().history.size)

        val target = TrackingHarness()
        target.travel(mar2, "13:00")
        target.import(full, ImportDecision.IMPORT_AS_NEW)
        assertEquals(29.0, target.total())
        assertTrue(target.day(mar2).isEmpty())

        // Schedules only: the level stays. Stock only: the backup's level wins.
        val id = target.medications.getAllSuspend().single().id
        target.stock.recordCorrection(id, 10.0)
        val parts = full.medications.single()
        target.import(
            full.copy(medications = listOf(parts.copy(history = emptyList(), stock = null, stockEvents = emptyList()))),
            ImportDecision.REPLACE,
        )
        assertEquals(10.0, target.total())
        target.import(
            full.copy(medications = listOf(parts.copy(history = emptyList(), deletedSchedules = emptyList()))),
            ImportDecision.REPLACE,
        )
        assertEquals(29.0, target.total())
    }
}
