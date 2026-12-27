// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.dao.StockAdjustmentDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.StockAdjustment
import me.juliana.hellomeds.data.model.StockRationale
import me.juliana.hellomeds.data.model.StockStatus
import me.juliana.hellomeds.data.model.enums.BubbleFlowDirection
import me.juliana.hellomeds.data.model.enums.MedicationContainer
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.service.StockPrediction
import me.juliana.hellomeds.data.service.ContainerState
import me.juliana.hellomeds.data.service.StockAlerts
import me.juliana.hellomeds.data.service.StockMath
import me.juliana.hellomeds.data.service.StockPredictionEngine
import me.juliana.hellomeds.data.service.StockReader
import me.juliana.hellomeds.data.service.StockSeverity
import me.juliana.hellomeds.data.service.consumption
import me.juliana.hellomeds.data.util.AppLogger
import me.juliana.hellomeds.data.util.TransactionRunner
import kotlin.time.Clock
import kotlin.math.roundToInt

class StockTrackingRepository(
    private val medicationDao: MedicationDao,
    private val stockAdjustmentDao: StockAdjustmentDao,
    private val transactionRunner: TransactionRunner,
    private val scheduleDao: ScheduleDao,
    private val predictionEngine: StockPredictionEngine,
    private val historyDao: MedicationHistoryDao,
    private val reader: StockReader,
    private val alerts: StockAlerts,
    private val clock: Clock = Clock.System,
) {

    companion object {
        private const val TAG = "StockTrackingRepository"
    }

    fun getMedicationById(medicationId: Int): Flow<Medication?> = medicationDao.getById(medicationId)

    fun getTrackedMedications(): Flow<List<Medication>> = medicationDao.getStockTracked()

    fun hasAdjustments(medicationId: Int): Flow<Boolean> =
        stockAdjustmentDao.getByMedicationId(medicationId).map { it.isNotEmpty() }

    /** Doses for exact tracking, containers for container tracking. */
    fun getCurrentStock(medicationId: Int): Flow<Double?> = reader.observe(medicationId).map { it?.total }

    /** Adds [quantity] doses, or [quantity] containers for container tracking. */
    suspend fun recordRefill(medicationId: Int, quantity: Double, notes: String? = null) = write(medicationId) {
        val containers = it.trackingPrecision == TrackingPrecision.ESTIMATED
        val entered = when {
            quantity > 0 -> quantity
            containers -> 1.0
            else -> it.packagingQuantity ?: quantity
        }
        insert(
            it,
            quantity = if (containers) entered * (it.packagingQuantity ?: 1.0) else entered,
            type = StockAdjustmentType.REFILL,
            notes = notes,
        )
        medicationDao.updateDepletionAlertSent(medicationId, false)
        // A refill of nothing starts a new container.
        if (containers && reader.level(it).total <= entered) {
            medicationDao.update(it.copy(containerStartedAt = now()))
        }
    }

    /** The user counted [newQuantity] doses. */
    suspend fun recordCorrection(medicationId: Int, newQuantity: Double, notes: String? = null) =
        write(medicationId) { userCount(it, newQuantity, notes = notes) }

    /**
     * The open container is used up. If the estimate already dropped it, the count stays unless
     * [removeOne].
     */
    suspend fun recordContainerDepleted(medicationId: Int, removeOne: Boolean = false) = write(medicationId) {
        val level = reader.level(it)
        val capacity = it.packagingQuantity
        val (quantity, containers) = StockMath.finishContainer(
            ContainerState(level.doses ?: level.total, level.expected),
            capacity,
            removeOne,
        )
        userCount(it, quantity, containers, StockAdjustmentType.CONTAINER_DEPLETED)
        medicationDao.update(it.copy(containerStartedAt = now(), lastUserCountAt = now()))
    }

    /** True when finishing a container keeps the count, so "one fewer" is worth offering. */
    suspend fun containerAlreadyDropped(medicationId: Int): Boolean {
        val medication = medicationDao.getByIdSync(medicationId) ?: return false
        if (medication.packagingQuantity == null) return false
        val level = reader.level(medication)
        return level.total > 0 && level.total < level.expected
    }

    suspend fun enableStockTracking(
        medication: Medication,
        trackingPrecision: TrackingPrecision,
        initialQuantity: Double,
        lowStockThreshold: Double?,
        packagingQuantity: Double?,
        medicationContainer: MedicationContainer?,
        sealedContainerCount: Int = 0,
        depletionReminderEnabled: Boolean = false,
        containerStartedAt: Long? = null,
    ) {
        val openedAt = containerStartedAt ?: now()
        val updated = medication.copy(
            stockTrackingEnabled = true,
            trackingPrecision = trackingPrecision,
            lowStockThreshold = lowStockThreshold,
            packagingQuantity = packagingQuantity,
            medicationContainer = medicationContainer,
            depletionReminderEnabled = depletionReminderEnabled,
            containerStartedAt = openedAt,
            lowStockAlertSent = false,
            depletionAlertSent = false,
        )
        transactionRunner.run {
            medicationDao.update(updated)
            if (trackingPrecision == TrackingPrecision.EXACT) {
                val total = initialQuantity + sealedContainerCount * (packagingQuantity ?: 0.0)
                userCount(updated, total, type = StockAdjustmentType.INITIAL_STOCK)
            } else {
                // For containers, initialQuantity is the number of containers.
                val backdated = openedAt < now() - 60_000 && packagingQuantity != null
                userCount(
                    updated,
                    quantity = initialQuantity * (packagingQuantity ?: 1.0),
                    containers = initialQuantity,
                    type = StockAdjustmentType.INITIAL_STOCK,
                    backdatedFrom = openedAt.takeIf { backdated },
                )
                if (backdated) reader.settlePendingStart(updated)
            }
        }
        alerts.reconcile()
    }

    suspend fun calculateStockStatus(medication: Medication): StockStatus {
        val isEstimated = medication.trackingPrecision == TrackingPrecision.ESTIMATED
        val level = reader.level(medication)
        val totalQuantity = level.total
        val totalDoses = level.doses

        val schedules = scheduleDao.getByMedicationId(medication.id).first()
            .filter { !it.isEffectivelyArchived() }

        val prediction = if (totalDoses != null) {
            predictionEngine.predict(
                medication = medication,
                totalDoses = totalDoses,
                schedules = schedules,
                upcoming = reader.upcoming(medication),
            )
        } else {
            StockPrediction.EMPTY
        }

        val severity = StockSeverity.of(medication, totalQuantity)

        // Build structured rationale (formatted in UI layer for localization)
        val rationale = if (totalDoses != null && totalDoses > 0) {
            val dailyRate = StockPredictionEngine.dailyConsumption(schedules)
            if (dailyRate > 0) {
                StockRationale(
                    totalDoses = totalDoses.roundToInt(),
                    dosesPerContainer = if (isEstimated) medication.packagingQuantity?.toInt() else null,
                    dailyRate = dailyRate,
                    isEstimated = isEstimated,
                )
            } else {
                null
            }
        } else {
            null
        }

        return StockStatus(
            totalQuantity = totalQuantity,
            sealedContainerCount = level.sealed,
            currentContainerRemaining = level.openRemaining,
            daysRemaining = prediction.centerDaysRemaining,
            severity = severity,
            runOutDate = prediction.runOutDate,
            isEstimated = isEstimated,
            earlyRunOutDate = prediction.earlyRunOutDate,
            lateRunOutDate = prediction.lateRunOutDate,
            rationale = rationale,
        )
    }

    /**
     * Get stock adjustment by history record ID.
     */
    suspend fun deleteAllTrackingData(medicationId: Int) {
        transactionRunner.run {
            stockAdjustmentDao.deleteByMedicationId(medicationId)
            medicationDao.updateLastUserCountAt(medicationId, null)
        }
        alerts.reconcile()
    }

    suspend fun updateLowStockThreshold(medicationId: Int, threshold: Double?) {
        val medication = medicationDao.getByIdSync(medicationId) ?: return
        medicationDao.update(medication.copy(lowStockThreshold = threshold, lowStockAlertSent = false))
        alerts.reconcile()
    }

    suspend fun updateContainerType(medicationId: Int, container: MedicationContainer?) {
        val medication = medicationDao.getById(medicationId).first()
            ?: return
        // Container leaving the bubble set makes any stored manual layout meaningless.
        // BUBBLE_CONTAINERS lives in the UI module so we hardcode the set here to avoid the dep.
        val isBubble = container == MedicationContainer.BLISTER_PACK ||
            container == MedicationContainer.PACKAGE ||
            container == MedicationContainer.BOTTLE
        val updated = medication.copy(
            medicationContainer = container,
            bubbleManualLayout = if (isBubble) medication.bubbleManualLayout else null,
        )
        medicationDao.update(updated)
    }

    /** Changes the capacity, which re-counts the containers on hand. */
    suspend fun updatePackagingQuantity(medicationId: Int, newQuantity: Double?) = write(medicationId) {
        // Spacer positions are validated against a specific quantity.
        val layout = it.bubbleManualLayout.takeIf { _ -> newQuantity == it.packagingQuantity }
        val updated = it.copy(packagingQuantity = newQuantity, bubbleManualLayout = layout)
        if (it.trackingPrecision == TrackingPrecision.ESTIMATED && newQuantity != it.packagingQuantity) {
            val level = reader.level(it)
            val quantity = when {
                newQuantity == null -> level.total
                level.openRemaining == null -> level.total * newQuantity
                else -> level.sealed * newQuantity + minOf(level.openRemaining, newQuantity)
            }
            medicationDao.update(updated)
            syntheticCount(updated, quantity, level.expected)
        } else {
            medicationDao.update(updated)
        }
    }

    suspend fun updateBubbleLayout(medicationId: Int, manualLayout: String?, flow: BubbleFlowDirection) {
        medicationDao.updateBubbleLayout(medicationId, manualLayout, flow)
    }

    suspend fun updateDepletionReminderEnabled(medicationId: Int, enabled: Boolean) {
        val medication = medicationDao.getByIdSync(medicationId) ?: return
        medicationDao.update(medication.copy(depletionReminderEnabled = enabled))
        alerts.reconcile()
    }

    suspend fun setSealedContainerCount(medicationId: Int, desiredCount: Int) = write(medicationId) {
        val level = reader.level(it)
        if (it.trackingPrecision == TrackingPrecision.ESTIMATED) {
            val capacity = it.packagingQuantity
            val quantity = if (capacity == null) {
                desiredCount + 1.0
            } else {
                desiredCount * capacity + (level.openRemaining?.takeIf { open -> open > 0 } ?: capacity)
            }
            userCount(it, quantity, desiredCount + 1.0)
        } else {
            val capacity = it.packagingQuantity ?: return@write
            userCount(it, (level.openRemaining ?: 0.0) + desiredCount * capacity)
        }
    }

    /** The user set the capacity and what is left in the open container. */
    suspend fun adjustEstimatedStockLevel(
        medicationId: Int,
        newPackagingQuantity: Double,
        newDesiredRemaining: Double,
    ) = write(medicationId) {
        val sealed = reader.level(it).sealed
        val updated = it.copy(packagingQuantity = newPackagingQuantity)
        medicationDao.update(updated)
        userCount(updated, sealed * newPackagingQuantity + newDesiredRemaining, sealed + 1.0)
    }

    fun getDailyConsumptionFlow(medicationId: Int): Flow<Double> =
        scheduleDao.getByMedicationId(medicationId).map { schedules ->
            StockPredictionEngine.dailyConsumption(schedules.filter { !it.isEffectivelyArchived() })
        }

    private fun now() = clock.now().toEpochMilliseconds()

    private suspend fun write(medicationId: Int, block: suspend (Medication) -> Unit) {
        transactionRunner.run {
            val medication = medicationDao.getByIdSync(medicationId)
                ?: throw IllegalArgumentException("Medication not found: $medicationId")
            block(medication)
        }
        AppLogger.d(TAG, "Stock changed: medicationId=$medicationId")
        alerts.reconcile()
    }

    private suspend fun insert(
        medication: Medication,
        quantity: Double,
        type: StockAdjustmentType,
        notes: String? = null,
        containers: Double? = null,
        backdatedFrom: Long? = null,
    ) {
        // Any later entry replaces a container start that still waits for a schedule.
        stockAdjustmentDao.getByMedicationIdSync(medication.id)
            .filter { it.backdatedFrom != null }
            .forEach { stockAdjustmentDao.update(it.copy(backdatedFrom = null)) }
        stockAdjustmentDao.insert(
            StockAdjustment(
                medicationId = medication.id,
                quantity = quantity,
                timestamp = now(),
                adjustmentType = type.value,
                notes = notes,
                statedContainers = containers,
                backdatedFrom = backdatedFrom,
            ),
        )
    }

    /** A number the user typed. It includes everything logged so far. */
    private suspend fun userCount(
        medication: Medication,
        quantity: Double,
        containers: Double? = null,
        type: StockAdjustmentType = StockAdjustmentType.MANUAL_CORRECTION,
        notes: String? = null,
        backdatedFrom: Long? = null,
    ) {
        val estimated = medication.trackingPrecision == TrackingPrecision.ESTIMATED
        val stated = containers ?: StockMath.containers(quantity, medication.packagingQuantity).takeIf { estimated }
        insert(medication, quantity, type, notes, stated, backdatedFrom)
        cover(medication.id, resetExempt = true)
        medicationDao.updateLastUserCountAt(medication.id, now())
        medicationDao.updateDepletionAlertSent(medication.id, false)
    }

    /** A count the app derives when something else changes what the old numbers mean. */
    suspend fun syntheticCount(medication: Medication, quantity: Double, containers: Double?) {
        insert(medication, quantity, StockAdjustmentType.MANUAL_CORRECTION, containers = containers)
        cover(medication.id, resetExempt = false)
    }

    private suspend fun cover(medicationId: Int, resetExempt: Boolean) {
        for (record in historyDao.getByMedicationIdSync(medicationId)) {
            val covered = record.copy(covered = record.consumption, exempt = record.exempt && !resetExempt)
            if (covered != record) historyDao.update(covered)
        }
    }
}
