// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.backup

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import me.juliana.hellomeds.data.backup.model.BackupData
import me.juliana.hellomeds.data.backup.model.BackupHistory
import me.juliana.hellomeds.data.backup.model.BackupImportanceLabel
import me.juliana.hellomeds.data.backup.model.BackupMedication
import me.juliana.hellomeds.data.backup.model.BackupSchedule
import me.juliana.hellomeds.data.backup.model.BackupScheduleRevision
import me.juliana.hellomeds.data.backup.model.BackupStockAdjustment
import me.juliana.hellomeds.data.backup.model.ImportAnalysis
import me.juliana.hellomeds.data.backup.model.ImportDecision
import me.juliana.hellomeds.data.backup.model.ImportResult
import me.juliana.hellomeds.data.backup.model.ImportWarning
import me.juliana.hellomeds.data.backup.model.LabelImportInfo
import me.juliana.hellomeds.data.backup.model.MedicationImportInfo
import me.juliana.hellomeds.data.dao.ImportanceLabelDao
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.dao.StockAdjustmentDao
import me.juliana.hellomeds.data.database.DefaultLabelType
import me.juliana.hellomeds.data.database.entities.ImportanceLabel
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.database.entities.ScheduleRevision
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.interfaces.ScheduleReconciler
import me.juliana.hellomeds.data.service.ScheduleTimeZoneResolver
import me.juliana.hellomeds.data.service.deriveDoseDate
import me.juliana.hellomeds.data.service.withFloorAtLeast
import me.juliana.hellomeds.data.model.enums.BubbleFlowDirection
import me.juliana.hellomeds.data.model.enums.CycleType
import me.juliana.hellomeds.data.model.enums.FrequencyType
import me.juliana.hellomeds.data.model.enums.MedicationContainer
import me.juliana.hellomeds.data.model.enums.MedicationStrengthUnit
import me.juliana.hellomeds.data.model.enums.MedicationType
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import me.juliana.hellomeds.data.model.enums.TimeZoneMode
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.model.enums.UnloggedDoseAction
import me.juliana.hellomeds.data.util.TransactionRunner
import kotlin.time.Instant

class BackupImportService(
    private val transactionRunner: TransactionRunner,
    private val medicationDao: MedicationDao,
    private val importanceLabelDao: ImportanceLabelDao,
    private val scheduleDao: ScheduleDao,
    private val historyDao: MedicationHistoryDao,
    private val stockAdjustmentDao: StockAdjustmentDao,
    private val reconciler: ScheduleReconciler,
) {

    fun parseBackup(jsonString: String): Result<BackupData> {
        return try {
            val data = backupJson.decodeFromString(BackupData.serializer(), jsonString)
            Result.success(data)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun analyzeImport(backup: BackupData): ImportAnalysis {
        val warnings = mutableListOf<ImportWarning>()
        val errors = mutableListOf<String>()

        // Check version
        if (backup.version > BackupExportService.CURRENT_VERSION) {
            warnings.add(ImportWarning.NewerVersion)
        }

        // Analyze labels
        val existingLabels = importanceLabelDao.getAll().first()
        val labelInfos = backup.importanceLabels.map { backupLabel ->
            val exactMatch = existingLabels.find { it.matches(backupLabel) }
            LabelImportInfo(backupLabel = backupLabel, existingMatch = exactMatch)
        }

        // Analyze medications
        val existingMedications = medicationDao.getAll().first()
        val hasHistory = backup.medications.any { it.history.isNotEmpty() }
        val hasStockAdjustments = backup.medications.any { it.stockAdjustments.isNotEmpty() }

        val medicationInfos = backup.medications.mapIndexed { index, backupMed ->
            val medWarnings = mutableListOf<ImportWarning>()
            var hasErrors = false
            var errorMessage: String? = null

            // Check for missing required fields
            if (backupMed.name.isBlank()) {
                hasErrors = true
                errorMessage = "Medication has no name"
            }

            // Check for unknown enum values
            if (parseMedicationType(backupMed.type) == null) {
                medWarnings.add(ImportWarning.UnknownMedicationType(backupMed.type))
            }
            val strengthUnit = backupMed.strengthUnit
            if (strengthUnit != null && parseMedicationStrengthUnit(strengthUnit) == null) {
                medWarnings.add(ImportWarning.UnknownStrengthUnit(strengthUnit))
            }
            backupMed.schedules.forEachIndexed { schedIndex, schedule ->
                if (parseFrequencyType(schedule.frequencyType) == null) {
                    medWarnings.add(ImportWarning.UnknownFrequencyType(schedIndex + 1, schedule.frequencyType))
                }
                if (!schedule.hasValidTimeOfDay()) {
                    medWarnings.add(ImportWarning.InvalidScheduleTime(schedIndex + 1, schedule.timeOfDay))
                }
            }
            val stock = backupMed.stock
            if (stock != null) {
                val precision = stock.trackingPrecision
                if (precision != null && parseTrackingPrecision(precision) == null) {
                    medWarnings.add(ImportWarning.UnknownTrackingPrecision(precision))
                }
                val container = stock.medicationContainer
                if (container != null && parseMedicationContainer(container) == null) {
                    medWarnings.add(ImportWarning.UnknownContainerType(container))
                }
            }

            // Check label reference
            val labelInBackup = backup.importanceLabels.find { it.name == backupMed.importanceLabel }
            if (labelInBackup == null) {
                // Label not in backup — check if it exists in DB or warn
                val existingLabel = existingLabels.find { it.name == backupMed.importanceLabel }
                if (existingLabel == null) {
                    medWarnings.add(ImportWarning.LabelNotFound(backupMed.importanceLabel))
                }
            }

            // Duplicate detection: match on name AND displayName (case-insensitive)
            val duplicate = existingMedications.find { existing ->
                existing.name.equals(backupMed.name, ignoreCase = true) &&
                    existing.displayName.equals(backupMed.displayName, ignoreCase = true)
            }

            if (medWarnings.isNotEmpty()) {
                warnings.addAll(medWarnings)
            }

            MedicationImportInfo(
                index = index,
                backupMedication = backupMed,
                duplicateOf = duplicate,
                validationWarnings = medWarnings,
                hasErrors = hasErrors,
                errorMessage = errorMessage,
            )
        }

        return ImportAnalysis(
            medications = medicationInfos,
            labels = labelInfos,
            warnings = warnings,
            errors = errors,
            hasHistory = hasHistory,
            hasStockAdjustments = hasStockAdjustments,
        )
    }

    suspend fun executeImport(backup: BackupData, decisions: Map<Int, ImportDecision>): ImportResult =
        withContext(NonCancellable) {
            require(backup.version <= BackupExportService.CURRENT_VERSION) { "Backup is from a newer version" }
            // One transaction, so a failure or a closed screen never leaves a half imported medication.
            val result = transactionRunner.run { importAll(backup, decisions) }
            reconciler.reconcile()
            result
        }

    private suspend fun importAll(backup: BackupData, decisions: Map<Int, ImportDecision>): ImportResult {
        var medicationsImported = 0
        var medicationsReplaced = 0
        var medicationsSkipped = 0
        var schedulesImported = 0
        var schedulesSkipped = 0
        var labelsCreated = 0
        var historyImported = 0
        var stockAdjustmentsImported = 0

        val existingLabels = importanceLabelDao.getAll().first()
        val labelNameToId = mutableMapOf<String, Int>()
        existingLabels.forEach { labelNameToId[it.name] = it.id }

        for (backupLabel in backup.importanceLabels) {
            val exactMatch = existingLabels.find { it.matches(backupLabel) }

            if (exactMatch != null) {
                labelNameToId[backupLabel.name] = exactMatch.id
            } else {
                // Same name with different config — disambiguate to avoid clobbering existing label.
                val nameMatch = existingLabels.find { it.name == backupLabel.name }
                val labelName = if (nameMatch != null) {
                    backupLabel.name + IMPORTED_SUFFIX
                } else {
                    backupLabel.name
                }
                val newId = importanceLabelDao.insert(backupLabel.toEntity(labelName).copy(defaultType = null))
                labelNameToId[backupLabel.name] = newId.toInt()
                labelsCreated++
            }
        }

        val existingMedications = medicationDao.getAll().first()

        for ((index, backupMed) in backup.medications.withIndex()) {
            val decision = decisions[index] ?: ImportDecision.IMPORT_AS_NEW

            if (decision == ImportDecision.SKIP) {
                medicationsSkipped++
                continue
            }

            if (backupMed.name.isBlank()) {
                medicationsSkipped++
                continue
            }

            // Resolve label ID
            val labelId = labelNameToId[backupMed.importanceLabel]
                ?: existingLabels.find { it.defaultType == DefaultLabelType.SILENT.defaultType }?.id
                ?: existingLabels.firstOrNull()?.id
                ?: 1

            val medication = backupMed.toEntity(labelId)

            val medicationId: Int
            // Replaced schedules that keep their rows, so the local history stays linked to them.
            val reusableSchedules = mutableListOf<Schedule>()
            if (decision == ImportDecision.REPLACE) {
                val duplicate = existingMedications.find { existing ->
                    existing.name.equals(backupMed.name, ignoreCase = true) &&
                        existing.displayName.equals(backupMed.displayName, ignoreCase = true)
                }
                if (duplicate != null) {
                    // Update existing, preserving its ID
                    val replacement = if (backupMed.stock == null) {
                        medication.withStockSettingsOf(duplicate)
                    } else {
                        medication
                    }
                    medicationDao.update(replacement.copy(id = duplicate.id))
                    medicationId = duplicate.id
                    // Only categories the backup contains are replaced. A backup exported without
                    // history, schedules or stock leaves the local data alone.
                    if (backupMed.schedules.isNotEmpty()) {
                        val localSchedules = scheduleDao.getByMedicationId(duplicate.id).first()
                        if (backupMed.history.isEmpty()) {
                            reusableSchedules.addAll(localSchedules)
                        } else {
                            // The local history they belong to is replaced below.
                            localSchedules.forEach { scheduleDao.delete(it) }
                        }
                    }
                    if (backupMed.history.isNotEmpty()) {
                        // Deleting history cascades to the stock rows linked to it.
                        if (backupMed.stockAdjustments.isEmpty()) {
                            historyDao.getByMedicationId(duplicate.id).first()
                                .forEach { stockAdjustmentDao.detachFromHistory(it.id) }
                        }
                        historyDao.deleteByMedicationId(duplicate.id)
                    }
                    if (backupMed.stockAdjustments.isNotEmpty()) {
                        stockAdjustmentDao.deleteByMedicationId(duplicate.id)
                    }
                    medicationsReplaced++
                } else {
                    // Duplicate no longer exists — import as new
                    medicationId = medicationDao.insert(medication).toInt()
                    medicationsImported++
                }
            } else {
                // IMPORT_AS_NEW
                medicationId = medicationDao.insert(medication).toInt()
                medicationsImported++
            }

            // Import schedules and build oldId -> newId map
            val oldToNewScheduleId = mutableMapOf<Int, Int>()
            val importedSchedules = mutableMapOf<Int, BackupSchedule>()
            for (backupSchedule in backupMed.schedules + backupMed.deletedSchedules) {
                if (!backupSchedule.hasValidTimeOfDay()) {
                    schedulesSkipped++
                    continue
                }
                val deleted = backupSchedule in backupMed.deletedSchedules
                val entity = backupSchedule.toEntity(medicationId, backup.version, deleted)
                val unchanged = reusableSchedules.firstOrNull { it.hasSameDefinitionAs(entity) }
                val newScheduleId = if (unchanged != null) {
                    reusableSchedules.remove(unchanged)
                    unchanged.id
                } else {
                    scheduleDao.insert(entity).toInt().also { newId ->
                        backupSchedule.revisions.mapNotNull { it.toEntity(newId) }
                            .forEach { scheduleDao.insertRevision(it) }
                    }
                }
                oldToNewScheduleId[backupSchedule.id] = newScheduleId
                importedSchedules[backupSchedule.id] = backupSchedule
                if (!deleted) schedulesImported++
            }
            // A schedule with local history only disappears from the lists, so its doses stay.
            val recorded = historyDao.getByMedicationId(medicationId).first().mapNotNull { it.scheduleId }.toSet()
            for (schedule in reusableSchedules) {
                if (schedule.id in recorded) {
                    scheduleDao.update(schedule.copy(isArchived = true, deletedAt = now()))
                } else {
                    scheduleDao.delete(schedule)
                }
            }

            // The imported past may have gaps that the stock already accounts for, so none of it
            // is recorded automatically. This also covers local schedules that were kept.
            if (backupMed.schedules.isNotEmpty() || backupMed.history.isNotEmpty()) {
                for (schedule in scheduleDao.getAllForProjection().filter { it.medicationId == medicationId }) {
                    val zone = ScheduleTimeZoneResolver.resolve(medication, schedule)
                    val floor = Instant.fromEpochMilliseconds(now()).toLocalDateTime(zone)
                    scheduleDao.update(schedule.withFloorAtLeast(floor))
                }
            }

            // Import history, linking to schedules via the ID map and building history ID map
            val oldToNewHistoryId = mutableMapOf<Int, Int>()
            for (backupHistoryEntry in backupMed.history + backupMed.unloggedHistory) {
                val mappedScheduleId = backupHistoryEntry.scheduleId?.let { oldToNewScheduleId[it] }
                val schedule = backupHistoryEntry.scheduleId?.let { importedSchedules[it] }
                val entity = backupHistoryEntry.toEntity(medicationId, mappedScheduleId).let { entry ->
                    val time = entry.scheduledTime
                    if (entry.doseDate != null || mappedScheduleId == null || time == null) {
                        entry
                    } else {
                        entry.copy(doseDate = deriveDoseDate(time, schedule?.timeOfDay, schedule?.originTimeZone))
                    }
                }
                val inserted = historyDao.insert(entity).toInt()
                val newId = if (inserted != -1) {
                    historyImported++
                    inserted
                } else {
                    // The unique index rejected a duplicate dose, so linked stock rows attach to the existing one.
                    val scheduleId = entity.scheduleId ?: continue
                    val doseDate = entity.doseDate ?: continue
                    historyDao.findByDose(scheduleId, doseDate)?.id ?: continue
                }
                backupHistoryEntry.localId?.let { oldToNewHistoryId[it] = newId }
            }

            // Import stock adjustments, remapping historyId via the history ID map
            for (backupAdjustment in backupMed.stockAdjustments) {
                val remappedHistoryId = backupAdjustment.historyLocalId?.let { oldToNewHistoryId[it] }
                stockAdjustmentDao.insert(backupAdjustment.toEntity(medicationId, remappedHistoryId))
                stockAdjustmentsImported++
            }

            // Stock is the ledger sum. A backup without a ledger carries only the level, which
            // opens an empty ledger or corrects a kept one.
            val importedLevel = medication.currentStockQuantity
            if (backupMed.stockAdjustments.isNotEmpty()) {
                val actualStock = stockAdjustmentDao.getCurrentStock(medicationId) ?: 0.0
                medicationDao.updateCachedStockQuantity(medicationId, actualStock)
            } else if (backupMed.stock != null && medication.stockTrackingEnabled && importedLevel != null) {
                val hasLedger = stockAdjustmentDao.getByMedicationId(medicationId).first().isNotEmpty()
                val change = importedLevel - (stockAdjustmentDao.getCurrentStock(medicationId) ?: 0.0)
                if (!hasLedger || change != 0.0) {
                    stockAdjustmentDao.insert(
                        StockAdjustment(
                            medicationId = medicationId,
                            quantityChange = change,
                            adjustmentType = if (hasLedger) {
                                StockAdjustmentType.MANUAL_CORRECTION.value
                            } else {
                                StockAdjustmentType.INITIAL_STOCK.value
                            },
                            notes = "Imported stock level",
                        ),
                    )
                }
                medicationDao.updateCachedStockQuantity(medicationId, importedLevel)
            }
        }

        // Normalize displayOrder for all active medications to eliminate collisions
        val allActive = medicationDao.getActive().first()
        allActive.forEachIndexed { index, med ->
            if (med.displayOrder != index) {
                medicationDao.updateDisplayOrder(med.id, index)
            }
        }

        return ImportResult(
            medicationsImported = medicationsImported,
            medicationsReplaced = medicationsReplaced,
            medicationsSkipped = medicationsSkipped,
            schedulesImported = schedulesImported,
            schedulesSkipped = schedulesSkipped,
            labelsCreated = labelsCreated,
            historyImported = historyImported,
            stockAdjustmentsImported = stockAdjustmentsImported,
        )
    }
}

private const val IMPORTED_SUFFIX = " (imported)"

/** Also matches the "(imported)" copy an earlier import made, so a re-import reuses it. */
private fun ImportanceLabel.matches(backup: BackupImportanceLabel) =
    (name == backup.name || (defaultType == null && name == backup.name + IMPORTED_SUFFIX)) &&
        shouldRemind == backup.shouldRemind &&
        isCritical == backup.isCritical &&
        isAlarm == backup.isAlarm &&
        hasFollowUps == backup.hasFollowUps &&
        followUpCount == backup.followUpCount &&
        followUpIntervalMinutes == backup.followUpIntervalMinutes &&
        criticalAfterFollowUp == backup.criticalAfterFollowUp &&
        alarmAfterFollowUp == backup.alarmAfterFollowUp

private fun BackupImportanceLabel.toEntity(name: String = this.name) = ImportanceLabel(
    name = name,
    shouldRemind = shouldRemind,
    isCritical = isCritical,
    isAlarm = isAlarm,
    hasFollowUps = hasFollowUps,
    followUpCount = followUpCount,
    followUpIntervalMinutes = followUpIntervalMinutes,
    criticalAfterFollowUp = criticalAfterFollowUp,
    alarmAfterFollowUp = alarmAfterFollowUp,
    defaultType = defaultType,
)

private fun BackupMedication.toEntity(importanceLabelId: Int) = Medication(
    name = name,
    displayName = displayName,
    type = parseMedicationType(type) ?: MedicationType.TABLET,
    shape = shape,
    notes = notes,
    isArchived = isArchived,
    createdAt = parseIsoToMillis(createdAt) ?: kotlin.time.Clock.System.now().toEpochMilliseconds(),
    foregroundShape = foregroundShape,
    backgroundShape = backgroundShape,
    shapeColor = shapeColor,
    strengthValue = strengthValue,
    strengthUnit = strengthUnit?.let { parseMedicationStrengthUnit(it) },
    importanceLabelId = importanceLabelId,
    displayOrder = displayOrder,
    stockTrackingEnabled = stock?.trackingEnabled ?: false,
    trackingPrecision = stock?.trackingPrecision?.let { parseTrackingPrecision(it) },
    currentStockQuantity = stock?.currentStockQuantity,
    lowStockThreshold = stock?.lowStockThreshold,
    lowStockAlertSent = false,
    packagingQuantity = stock?.packagingQuantity,
    medicationContainer = stock?.medicationContainer?.let { parseMedicationContainer(it) },
    depletionReminderEnabled = stock?.depletionReminderEnabled ?: false,
    depletionAlertSent = false,
    containerStartedAt = stock?.containerStartedAt?.let { parseIsoToMillis(it) },
    cycleType = cycleType?.let { parseCycleType(it) } ?: CycleType.NONE,
    cycleDaysActive = cycleDaysActive,
    cycleDaysBreak = cycleDaysBreak,
    cycleHasPlacebos = cycleHasPlacebos ?: false,
    cycleStartDate = cycleStartDate?.let { parseLocalDate(it) },
    timeZoneMode = timeZoneMode?.let { parseTimeZoneMode(it) } ?: TimeZoneMode.LOCAL,
    anchorTimeZone = anchorTimeZone,
    bubbleManualLayout = bubbleManualLayout,
    bubbleFlowDirection = bubbleFlowDirection?.let { runCatching { BubbleFlowDirection.valueOf(it) }.getOrNull() }
        ?: BubbleFlowDirection.LTR_TOP_BOTTOM,
    unloggedDoseAction = unloggedDoseAction?.let { parseUnloggedDoseAction(it) } ?: UnloggedDoseAction.SKIP,
)

private fun Schedule.hasSameDefinitionAs(other: Schedule) = dose == other.dose &&
    startDate == other.startDate &&
    endDate == other.endDate &&
    timeOfDay == other.timeOfDay &&
    frequencyType == other.frequencyType &&
    frequencyValue == other.frequencyValue &&
    daysOfWeek == other.daysOfWeek &&
    isArchived == other.isArchived &&
    originTimeZone == other.originTimeZone

private fun BackupSchedule.hasValidTimeOfDay() = runCatching { LocalTime.parse(timeOfDay) }.isSuccess

private fun Medication.withStockSettingsOf(other: Medication) = copy(
    stockTrackingEnabled = other.stockTrackingEnabled,
    trackingPrecision = other.trackingPrecision,
    currentStockQuantity = other.currentStockQuantity,
    lowStockThreshold = other.lowStockThreshold,
    lowStockAlertSent = other.lowStockAlertSent,
    packagingQuantity = other.packagingQuantity,
    medicationContainer = other.medicationContainer,
    depletionReminderEnabled = other.depletionReminderEnabled,
    depletionAlertSent = other.depletionAlertSent,
    containerStartedAt = other.containerStartedAt,
)

private fun now(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

private fun BackupSchedule.toEntity(medicationId: Int, backupVersion: Int, deleted: Boolean) = Schedule(
    medicationId = medicationId,
    dose = dose,
    startDate = parseDateToMillis(startDate) ?: now(),
    endDate = endDate?.let { parseDateToMillis(it) },
    timeOfDay = timeOfDay,
    frequencyType = parseFrequencyType(frequencyType) ?: FrequencyType.INTERVAL,
    frequencyValue = frequencyValue,
    daysOfWeek = daysOfWeek,
    isArchived = isArchived || deleted,
    originTimeZone = originTimeZone,
    createdAt = parseIsoToMillis(createdAt) ?: now(),
    fromDate = fromDate?.let { parseLocalDate(it) },
    floor = floor?.let { parseLocalDateTime(it) },
    autoFrom = autoFrom?.let { parseLocalDateTime(it) },
    deletedAt = if (deleted) now() else null,
    // Dose dates of a backup from before they existed are derived, so they also match by time.
    legacyUntil = legacyUntil?.let { parseLocalDate(it) }
        ?: if (backupVersion < 2) {
            Instant.fromEpochMilliseconds(now()).toLocalDateTime(TimeZone.currentSystemDefault()).date
        } else {
            null
        },
)

private fun BackupScheduleRevision.toEntity(scheduleId: Int): ScheduleRevision? {
    if (runCatching { LocalTime.parse(timeOfDay) }.isFailure) return null
    return ScheduleRevision(
        scheduleId = scheduleId,
        fromDate = parseLocalDate(fromDate) ?: return null,
        untilDate = parseLocalDate(untilDate) ?: return null,
        dose = dose,
        startDate = parseDateToMillis(startDate) ?: return null,
        endDate = endDate?.let { parseDateToMillis(it) },
        timeOfDay = timeOfDay,
        frequencyType = parseFrequencyType(frequencyType) ?: return null,
        frequencyValue = frequencyValue,
        daysOfWeek = daysOfWeek,
        isArchived = isArchived,
        originTimeZone = originTimeZone,
        autoFrom = autoFrom?.let { parseLocalDateTime(it) },
        cycleType = cycleType?.let { parseCycleType(it) } ?: CycleType.NONE,
        cycleDaysActive = cycleDaysActive,
        cycleDaysBreak = cycleDaysBreak,
        cycleHasPlacebos = cycleHasPlacebos,
        cycleStartDate = cycleStartDate?.let { parseLocalDate(it) },
        timeZoneMode = timeZoneMode?.let { parseTimeZoneMode(it) } ?: TimeZoneMode.LOCAL,
        anchorTimeZone = anchorTimeZone,
    )
}

private fun BackupHistory.toEntity(medicationId: Int, scheduleId: Int? = null) = MedicationHistory(
    medicationId = medicationId,
    scheduleId = scheduleId,
    scheduledTime = scheduledTime?.let { parseIsoToMillis(it) },
    takenTime = takenTime?.let { parseIsoToMillis(it) },
    scheduledDose = scheduledDose,
    actualDose = actualDose,
    status = if (status in KNOWN_STATUSES) status else MedicationHistory.STATUS_TAKEN,
    notes = notes,
    createdAt = parseIsoToMillis(createdAt) ?: now(),
    doseDate = doseDate?.let { parseLocalDate(it) },
)

private val KNOWN_STATUSES = setOf(
    MedicationHistory.STATUS_TAKEN,
    MedicationHistory.STATUS_SKIPPED,
    MedicationHistory.STATUS_AUTO_SKIPPED,
    MedicationHistory.STATUS_AUTO_TAKEN,
    MedicationHistory.STATUS_UNLOGGED,
)

private fun parseLocalDateTime(value: String): LocalDateTime? = runCatching { LocalDateTime.parse(value) }.getOrNull()

private fun BackupStockAdjustment.toEntity(medicationId: Int, remappedHistoryId: Int? = null) = StockAdjustment(
    medicationId = medicationId,
    historyId = remappedHistoryId,
    quantityChange = quantityChange,
    timestamp = parseIsoToMillis(timestamp) ?: kotlin.time.Clock.System.now().toEpochMilliseconds(),
    adjustmentType = adjustmentType,
    notes = notes,
)

internal fun parseMedicationType(value: String): MedicationType? = try {
    MedicationType.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseMedicationStrengthUnit(value: String): MedicationStrengthUnit? = try {
    MedicationStrengthUnit.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseFrequencyType(value: String): FrequencyType? = try {
    FrequencyType.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseTrackingPrecision(value: String): TrackingPrecision? = try {
    TrackingPrecision.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseCycleType(value: String): CycleType? = try {
    CycleType.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseTimeZoneMode(value: String): TimeZoneMode? = try {
    TimeZoneMode.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseUnloggedDoseAction(value: String): UnloggedDoseAction? = try {
    UnloggedDoseAction.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseLocalDate(value: String): LocalDate? = try {
    LocalDate.parse(value)
} catch (_: Exception) {
    null
}

internal fun parseMedicationContainer(value: String): MedicationContainer? = try {
    MedicationContainer.valueOf(value)
} catch (_: Exception) {
    null
}

internal fun parseIsoToMillis(iso: String?): Long? {
    if (iso == null) return null
    return try {
        Instant.parse(iso).toEpochMilliseconds()
    } catch (_: Exception) {
        null
    }
}

internal fun parseDateToMillis(dateStr: String): Long? {
    return try {
        LocalDate.parse(dateStr)
            .atStartOfDayIn(TimeZone.currentSystemDefault())
            .toEpochMilliseconds()
    } catch (_: Exception) {
        null
    }
}
