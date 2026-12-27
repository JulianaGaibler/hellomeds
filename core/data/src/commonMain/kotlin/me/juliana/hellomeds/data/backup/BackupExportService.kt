// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.backup

import kotlinx.coroutines.flow.first
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.backup.model.BackupData
import me.juliana.hellomeds.data.backup.model.BackupScheduleRevision
import me.juliana.hellomeds.data.backup.model.BackupHistory
import me.juliana.hellomeds.data.backup.model.BackupImportanceLabel
import me.juliana.hellomeds.data.backup.model.BackupMedication
import me.juliana.hellomeds.data.backup.model.BackupSchedule
import me.juliana.hellomeds.data.backup.model.BackupStockEvent
import me.juliana.hellomeds.data.backup.model.BackupStockSettings
import me.juliana.hellomeds.data.dao.ImportanceLabelDao
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.dao.StockAdjustmentDao
import me.juliana.hellomeds.data.database.entities.ImportanceLabel
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.database.entities.ScheduleRevision
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.service.StockReader
import me.juliana.hellomeds.data.util.TransactionRunner
import kotlin.time.Clock
import kotlin.time.Instant

class BackupExportService(
    private val transactionRunner: TransactionRunner,
    private val medicationDao: MedicationDao,
    private val importanceLabelDao: ImportanceLabelDao,
    private val scheduleDao: ScheduleDao,
    private val historyDao: MedicationHistoryDao,
    private val stockAdjustmentDao: StockAdjustmentDao,
    private val stockReader: StockReader,
) {

    suspend fun generateBackup(
        selectedMedicationIds: Set<Int>,
        includeSchedules: Boolean,
        includeStockSettings: Boolean,
        includeHistory: Boolean,
        appVersion: String = "unknown",
    ): BackupData {
        val (usedLabels, backupMedications) = transactionRunner.run {
            val allLabels = importanceLabelDao.getAll().first()
            val labelMap = allLabels.associateBy { it.id }

            val allMedications = medicationDao.getAll().first()
            val selectedMedications = allMedications.filter { it.id in selectedMedicationIds }

            // Collect only the labels used by selected medications
            val usedLabelIds = selectedMedications.map { it.importanceLabelId }.toSet()
            val usedLabels = allLabels.filter { it.id in usedLabelIds }

            val allSchedules = scheduleDao.getAllForProjection()
            val revisions = scheduleDao.getRevisions().groupBy { it.scheduleId }

            val backupMedications = selectedMedications.map { medication ->
                val labelName = labelMap[medication.importanceLabelId]?.name ?: "Silent"

                val (deleted, schedules) = if (includeSchedules) {
                    allSchedules
                        .filter { it.medicationId == medication.id }
                        .partition { it.deletedAt != null }
                        .let { (deleted, live) ->
                            deleted.map { it.toBackup(revisions) } to live.map { it.toBackup(revisions) }
                        }
                } else {
                    emptyList<BackupSchedule>() to emptyList()
                }

                val stock = if (includeStockSettings && medication.stockTrackingEnabled) {
                    val level = stockReader.level(medication)
                    medication.toBackupStock().copy(
                        currentStockQuantity = level.total,
                        levelInDoses = level.doses,
                        statedContainers = level.expected
                            .takeIf { medication.trackingPrecision == TrackingPrecision.ESTIMATED },
                    )
                } else {
                    null
                }

                val (unlogged, history) = if (includeHistory) {
                    historyDao.getByMedicationId(medication.id).first()
                        .partition { it.status == MedicationHistory.STATUS_UNLOGGED }
                        .let { (unlogged, logged) ->
                            unlogged.map { it.toBackup() } to logged.map { it.toBackup() }
                        }
                } else {
                    emptyList<BackupHistory>() to emptyList()
                }

                val stockEvents = if (stock != null) {
                    stockAdjustmentDao.getByMedicationIdSync(medication.id).map { it.toBackup() }
                } else {
                    emptyList()
                }

                medication.toBackup(
                    labelName = labelName,
                    schedules = schedules,
                    stock = stock,
                    history = history,
                ).copy(
                    unloggedHistory = unlogged,
                    deletedSchedules = deleted,
                    stockEvents = stockEvents,
                    lastUserCountAt = medication.lastUserCountAt
                        ?.takeIf { stock != null }
                        ?.let { Instant.fromEpochMilliseconds(it).toString() },
                )
            }

            usedLabels to backupMedications
        }

        return BackupData(
            version = CURRENT_VERSION,
            appVersion = appVersion,
            exportedAt = Clock.System.now().toString(),
            schema = SCHEMA_NAME,
            importanceLabels = usedLabels.map { it.toBackup() },
            medications = backupMedications,
        )
    }

    fun serialize(backup: BackupData): String {
        return backupJson.encodeToString(BackupData.serializer(), backup)
    }

    companion object {
        const val CURRENT_VERSION = 2
        const val SCHEMA_NAME = "hellomeds-backup.schema.json"
    }
}

private fun ImportanceLabel.toBackup() = BackupImportanceLabel(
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

private fun Medication.toBackup(
    labelName: String,
    schedules: List<BackupSchedule>,
    stock: BackupStockSettings?,
    history: List<BackupHistory>,
) = BackupMedication(
    name = name,
    displayName = displayName,
    type = type.name,
    shape = shape,
    notes = notes,
    isArchived = isArchived,
    createdAt = millisToIso(createdAt),
    foregroundShape = foregroundShape,
    backgroundShape = backgroundShape,
    shapeColor = shapeColor,
    strengthValue = strengthValue,
    strengthUnit = strengthUnit?.name,
    importanceLabel = labelName,
    displayOrder = displayOrder,
    cycleType = cycleType.name,
    cycleDaysActive = cycleDaysActive,
    cycleDaysBreak = cycleDaysBreak,
    cycleHasPlacebos = cycleHasPlacebos,
    cycleStartDate = cycleStartDate?.toString(),
    timeZoneMode = timeZoneMode.name,
    anchorTimeZone = anchorTimeZone,
    bubbleManualLayout = bubbleManualLayout,
    bubbleFlowDirection = bubbleFlowDirection.name,
    unloggedDoseAction = unloggedDoseAction.name,
    stock = stock,
    schedules = schedules,
    history = history,
)

private fun Medication.toBackupStock() = BackupStockSettings(
    trackingEnabled = stockTrackingEnabled,
    trackingPrecision = trackingPrecision?.name,
    lowStockThreshold = lowStockThreshold,
    packagingQuantity = packagingQuantity,
    medicationContainer = medicationContainer?.name,
    depletionReminderEnabled = depletionReminderEnabled,
    containerStartedAt = containerStartedAt?.let { millisToIso(it) },
)

private fun Schedule.toBackup(revisions: Map<Int, List<ScheduleRevision>>) = BackupSchedule(
    id = id,
    dose = dose,
    startDate = millisToDate(startDate),
    endDate = endDate?.let { millisToDate(it) },
    timeOfDay = timeOfDay,
    frequencyType = frequencyType.name,
    frequencyValue = frequencyValue,
    daysOfWeek = daysOfWeek,
    isArchived = isArchived,
    originTimeZone = originTimeZone,
    createdAt = millisToIso(createdAt),
    fromDate = fromDate?.toString(),
    floor = floor?.toString(),
    autoFrom = autoFrom?.toString(),
    legacyUntil = legacyUntil?.toString(),
    revisions = revisions[id].orEmpty().map { it.toBackup() },
)

private fun ScheduleRevision.toBackup() = BackupScheduleRevision(
    fromDate = fromDate.toString(),
    untilDate = untilDate.toString(),
    dose = dose,
    startDate = millisToDate(startDate),
    endDate = endDate?.let { millisToDate(it) },
    timeOfDay = timeOfDay,
    frequencyType = frequencyType.name,
    frequencyValue = frequencyValue,
    daysOfWeek = daysOfWeek,
    isArchived = isArchived,
    originTimeZone = originTimeZone,
    autoFrom = autoFrom?.toString(),
    cycleType = cycleType.name,
    cycleDaysActive = cycleDaysActive,
    cycleDaysBreak = cycleDaysBreak,
    cycleHasPlacebos = cycleHasPlacebos,
    cycleStartDate = cycleStartDate?.toString(),
    timeZoneMode = timeZoneMode.name,
    anchorTimeZone = anchorTimeZone,
)

private fun MedicationHistory.toBackup() = BackupHistory(
    scheduleId = scheduleId,
    scheduledTime = scheduledTime?.let { millisToIso(it) },
    takenTime = takenTime?.let { millisToIso(it) },
    scheduledDose = scheduledDose,
    actualDose = actualDose,
    status = status,
    notes = notes,
    covered = covered,
    exempt = exempt,
    createdAt = millisToIso(createdAt),
    localId = id,
    doseDate = doseDate?.toString(),
)

private fun StockAdjustment.toBackup() = BackupStockEvent(
    quantity = quantity,
    timestamp = Instant.fromEpochMilliseconds(timestamp).toString(),
    type = adjustmentType,
    notes = notes,
    statedContainers = statedContainers,
)

private fun millisToIso(millis: Long): String = Instant.fromEpochMilliseconds(millis).toString()

private fun millisToDate(millis: Long): String = Instant.fromEpochMilliseconds(millis)
    .toLocalDateTime(TimeZone.currentSystemDefault()).date
    .toString()
