// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.notifications

import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.interfaces.StockAlertPresenter
import me.juliana.hellomeds.data.model.enums.LockScreenVisibility
import me.juliana.hellomeds.data.preferences.NotificationPreferences
import me.juliana.hellomeds.data.util.AppLogger
import me.juliana.hellomeds.shared.Res
import me.juliana.hellomeds.shared.depletion_notification_text
import me.juliana.hellomeds.shared.depletion_notification_title
import me.juliana.hellomeds.shared.depletion_notification_title_discreet
import me.juliana.hellomeds.shared.low_stock_notification_text
import me.juliana.hellomeds.shared.low_stock_notification_title
import me.juliana.hellomeds.shared.low_stock_notification_title_discreet
import me.juliana.hellomeds.ui.util.PermissionUtils
import org.jetbrains.compose.resources.getString
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNTimeIntervalNotificationTrigger
import platform.UserNotifications.UNUserNotificationCenter

/**
 * Stock notifications on iOS. No job runs in the background, so a low stock notification for a
 * predicted day is scheduled ahead.
 */
class IOSStockAlertPresenter(
    private val notificationPrefs: NotificationPreferences,
) : StockAlertPresenter {

    override val schedulesAhead: Boolean = true

    override suspend fun showLowStock(medication: Medication, total: Double): Boolean {
        if (!PermissionUtils.cachedNotificationsEnabled) return false
        postLowStock(medication, lowStockId(medication.id), delaySeconds = null)
        return true
    }

    override fun dismissLowStock(medicationId: Int) {
        cancel(listOf(lowStockId(medicationId), aheadId(medicationId)))
    }

    override suspend fun scheduleLowStock(medication: Medication, total: Double, atMillis: Long?) {
        val identifier = aheadId(medication.id)
        if (atMillis == null) {
            UNUserNotificationCenter.currentNotificationCenter()
                .removePendingNotificationRequestsWithIdentifiers(listOf(identifier))
            return
        }
        if (!PermissionUtils.cachedNotificationsEnabled) return
        val seconds = (atMillis - Clock.System.now().toEpochMilliseconds()) / 1000.0
        postLowStock(medication, identifier, delaySeconds = seconds.coerceAtLeast(1.0))
    }

    override suspend fun showContainerEmpty(medication: Medication, unitsTaken: Double): Boolean {
        if (!PermissionUtils.cachedNotificationsEnabled) return false
        postDepletionNotification(medication, containerId(medication.id), unitsTaken.roundToInt())
        return true
    }

    override fun dismissContainerEmpty(medicationId: Int) {
        cancel(listOf(containerId(medicationId)))
    }

    private fun lowStockId(medicationId: Int) = "$LOW_STOCK_NOTIFICATION_ID_PREFIX$medicationId"

    private fun aheadId(medicationId: Int) = "${lowStockId(medicationId)}_ahead"

    private fun containerId(medicationId: Int) = "$DEPLETION_NOTIFICATION_ID_PREFIX$medicationId"

    private suspend fun discreet() =
        notificationPrefs.lockScreenVisibility.first() != LockScreenVisibility.SHOW_WITH_NAMES

    private suspend fun postLowStock(medication: Medication, identifier: String, delaySeconds: Double?) {
        val discreet = discreet()
        val name = medication.displayName ?: medication.name
        val title = if (discreet) {
            getString(Res.string.low_stock_notification_title_discreet)
        } else {
            getString(Res.string.low_stock_notification_title, name)
        }
        val body = getString(Res.string.low_stock_notification_text)

        val content = UNMutableNotificationContent()
        content.setTitle(title)
        content.setBody(body)
        content.setThreadIdentifier(LOW_STOCK_THREAD_IDENTIFIER)
        // Encode medicationId as a String to avoid NSNumber/Long bridging ambiguity
        // when the delegate reads userInfo back (see IOSNotificationDelegate).
        content.setUserInfo(
            mapOf<Any?, Any?>(
                "type" to NOTIFICATION_TYPE_LOW_STOCK,
                "medicationId" to medication.id.toString(),
            ),
        )

        val request = UNNotificationRequest.requestWithIdentifier(
            identifier = identifier,
            content = content,
            trigger = delaySeconds?.let {
                UNTimeIntervalNotificationTrigger.triggerWithTimeInterval(it, repeats = false)
            },
        )

        val center = UNUserNotificationCenter.currentNotificationCenter()
        suspendCancellableCoroutine { cont ->
            center.addNotificationRequest(request) { error ->
                if (error != null) {
                    AppLogger.e(
                        TAG,
                        "Failed to post low stock notification: ${error.localizedDescription}",
                    )
                }
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    private suspend fun postDepletionNotification(
        medication: Medication,
        identifier: String,
        dosesSinceDepletion: Int,
    ) {
        val discreet = discreet()
        val name = medication.displayName ?: medication.name
        val title = if (discreet) {
            getString(Res.string.depletion_notification_title_discreet)
        } else {
            getString(Res.string.depletion_notification_title, name)
        }
        val body = getString(Res.string.depletion_notification_text, dosesSinceDepletion)

        val content = UNMutableNotificationContent()
        content.setTitle(title)
        content.setBody(body)
        content.setCategoryIdentifier(NOTIFICATION_CATEGORY_DEPLETION_REMINDER)
        content.setThreadIdentifier(DEPLETION_THREAD_IDENTIFIER)
        content.setUserInfo(
            mapOf<Any?, Any?>(
                "type" to NOTIFICATION_TYPE_DEPLETION_REMINDER,
                "medicationId" to medication.id.toString(),
            ),
        )

        val request = UNNotificationRequest.requestWithIdentifier(
            identifier = identifier,
            content = content,
            trigger = null,
        )

        val center = UNUserNotificationCenter.currentNotificationCenter()
        suspendCancellableCoroutine { cont ->
            center.addNotificationRequest(request) { error ->
                if (error != null) {
                    AppLogger.e(
                        TAG,
                        "Failed to post depletion notification: ${error.localizedDescription}",
                    )
                }
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    private fun cancel(identifiers: List<String>) {
        val center = UNUserNotificationCenter.currentNotificationCenter()
        center.removePendingNotificationRequestsWithIdentifiers(identifiers)
        center.removeDeliveredNotificationsWithIdentifiers(identifiers)
    }

    private companion object {
        const val TAG = "IOSStockAlerts"
    }
}
