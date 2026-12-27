// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.datetime.LocalDate
import me.juliana.hellomeds.data.model.enums.BubbleFlowDirection
import me.juliana.hellomeds.data.model.enums.CycleType
import me.juliana.hellomeds.data.model.enums.MedicationContainer
import me.juliana.hellomeds.data.model.enums.MedicationStrengthUnit
import me.juliana.hellomeds.data.model.enums.MedicationType
import me.juliana.hellomeds.data.model.enums.TimeZoneMode
import me.juliana.hellomeds.data.model.enums.UnloggedDoseAction
import me.juliana.hellomeds.data.model.enums.TrackingPrecision
import me.juliana.hellomeds.data.util.currentTimeMillis

@Entity(
    tableName = "medications",
    foreignKeys = [
        ForeignKey(
            entity = ImportanceLabel::class,
            parentColumns = ["id"],
            childColumns = ["importanceLabelId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("importanceLabelId")],
)
data class Medication(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val name: String,
    val type: MedicationType,
    val shape: String,
    val importanceLabelId: Int,
    val strengthValue: Double? = null,
    val strengthUnit: MedicationStrengthUnit? = null,
    val displayName: String? = null,
    val notes: String? = null,
    val isArchived: Boolean = false,
    val createdAt: Long = currentTimeMillis(),
    // Shape appearance properties
    val foregroundShape: String, // MedicationForegroundShape enum stored as string
    val backgroundShape: String, // MedicationBackgroundShape enum stored as string
    val shapeColor: String? = null, // Medication color (MedicationColor enum stored as string, nullable for default)
    // Stock tracking fields
    val stockTrackingEnabled: Boolean = false,
    val trackingPrecision: TrackingPrecision? = null, // EXACT or ESTIMATED
    val lowStockThreshold: Double? = null, // Doses for EXACT, containers for ESTIMATED
    val lowStockAlertSent: Boolean = false,
    val packagingQuantity: Double? = null, // Doses per container for both modes
    val medicationContainer: MedicationContainer? = null, // e.g., BOTTLE, BOX, TUBE
    val depletionReminderEnabled: Boolean = false, // ESTIMATED only: reminder when container should be depleted
    val depletionAlertSent: Boolean = false, // ESTIMATED only: one-shot flag for depletion reminder notification
    val containerStartedAt: Long? = null, // ESTIMATED only: when the current open container was opened (millis)
    /** When the user last counted their stock. Doses the app records for earlier times are exempt. */
    val lastUserCountAt: Long? = null,
    /** iOS only: when a low stock notification is scheduled, or was last due. */
    val lowStockCrossingAt: Long? = null,
    // Cycle / blister pack fields
    val cycleType: CycleType = CycleType.NONE,
    val cycleDaysActive: Int? = null, // Active pill days (e.g., 21); must be > 0 when CYCLIC
    val cycleDaysBreak: Int? = null, // Break/off days (e.g., 7); must be >= 0 when CYCLIC
    val cycleHasPlacebos: Boolean = false, // Whether break days have placebo pills
    val cycleStartDate: LocalDate? = null, // Anchor for cycle math (stored as TEXT via TypeConverter)
    // Timezone handling
    val timeZoneMode: TimeZoneMode = TimeZoneMode.LOCAL, // How schedule times behave across timezone changes
    val anchorTimeZone: String? = null, // IANA timezone ID for FIXED mode (e.g., "America/New_York")
    // Custom sorting
    val displayOrder: Int = 0, // Custom display order for user-defined sorting
    // Bubble preview layout (only meaningful for bubble-rendered containers: BLISTER_PACK, PACKAGE, BOTTLE).
    // null ⇒ auto. Non-null format: "{cols},{spacerIdx1},{spacerIdx2},..." — cols + zero-or-more spacer indices.
    // Decoded via BubbleLayoutCodec; renderer falls back to auto on any invariant violation.
    val bubbleManualLayout: String? = null,
    // SQL default lets the v4→v5 migration backfill existing rows without an explicit per-row UPDATE.
    @ColumnInfo(defaultValue = "LTR_TOP_BOTTOM")
    val bubbleFlowDirection: BubbleFlowDirection = BubbleFlowDirection.LTR_TOP_BOTTOM,
    @ColumnInfo(defaultValue = "SKIP")
    val unloggedDoseAction: UnloggedDoseAction = UnloggedDoseAction.SKIP,
) {
    /**
     * True when changing from [old] to this re-projects past events of every schedule:
     * timezone settings move them to other instants, cycle settings mask other days.
     */
    fun projectionDiffersFrom(old: Medication): Boolean = timeZoneMode != old.timeZoneMode ||
        anchorTimeZone != old.anchorTimeZone ||
        cycleType != old.cycleType ||
        cycleDaysActive != old.cycleDaysActive ||
        cycleDaysBreak != old.cycleDaysBreak ||
        cycleHasPlacebos != old.cycleHasPlacebos ||
        cycleStartDate != old.cycleStartDate
}
