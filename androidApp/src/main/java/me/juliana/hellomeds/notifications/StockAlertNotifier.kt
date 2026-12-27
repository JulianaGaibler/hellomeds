// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.first
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.interfaces.StockAlertPresenter
import me.juliana.hellomeds.data.model.enums.LockScreenVisibility
import me.juliana.hellomeds.data.preferences.NotificationPreferences
import kotlin.math.roundToInt

/** Stock notifications on Android. */
class StockAlertNotifier(
    private val context: Context,
    private val notificationBuilder: NotificationBuilder,
    private val notificationPrefs: NotificationPreferences,
) : StockAlertPresenter {

    private val manager get() = context.getSystemService(NotificationManager::class.java)

    override suspend fun showLowStock(medication: Medication, total: Double): Boolean {
        val id = NotificationIdGenerator.generateLowStockNotificationId(medication.id)
        return post(id, NotificationChannels.STOCK_ALERTS_CHANNEL_ID) { discreet, visibility ->
            notificationBuilder.buildLowStockNotification(medication, id, discreet, visibility)
        }
    }

    override fun dismissLowStock(medicationId: Int) {
        manager.cancel(NotificationIdGenerator.generateLowStockNotificationId(medicationId))
    }

    override suspend fun showContainerEmpty(medication: Medication, unitsTaken: Double): Boolean {
        val id = NotificationIdGenerator.generateDepletionNotificationId(medication.id)
        return post(id, NotificationChannels.DEPLETION_REMINDERS_CHANNEL_ID) { discreet, visibility ->
            notificationBuilder.buildDepletionReminderNotification(
                medication,
                unitsTaken.roundToInt(),
                id,
                discreet,
                visibility,
            )
        }
    }

    override fun dismissContainerEmpty(medicationId: Int) {
        manager.cancel(NotificationIdGenerator.generateDepletionNotificationId(medicationId))
    }

    private suspend fun post(
        id: Int,
        channelId: String,
        build: (discreet: Boolean, visibility: LockScreenVisibility) -> Notification,
    ): Boolean {
        val permitted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val blocked = manager.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE
        if (!permitted || blocked || !manager.areNotificationsEnabled()) return false

        val visibility = notificationPrefs.lockScreenVisibility.first()
        val discreet = visibility != LockScreenVisibility.SHOW_WITH_NAMES
        manager.notify(id, build(discreet, visibility))
        return true
    }
}
