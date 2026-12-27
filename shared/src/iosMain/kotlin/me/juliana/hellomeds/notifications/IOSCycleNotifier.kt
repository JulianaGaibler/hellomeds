// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.notifications

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.model.enums.LockScreenVisibility
import me.juliana.hellomeds.data.preferences.NotificationPreferences
import me.juliana.hellomeds.data.service.CycleTransition
import me.juliana.hellomeds.data.service.CycleTransitionPlanner
import me.juliana.hellomeds.data.service.CycleTransitionType
import me.juliana.hellomeds.data.util.AppLogger
import me.juliana.hellomeds.shared.Res
import me.juliana.hellomeds.shared.cycle_end_notification_text
import me.juliana.hellomeds.shared.cycle_end_notification_title
import me.juliana.hellomeds.shared.cycle_end_notification_title_discreet
import me.juliana.hellomeds.shared.cycle_start_notification_text
import me.juliana.hellomeds.shared.cycle_start_notification_title
import me.juliana.hellomeds.shared.cycle_start_notification_title_discreet
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSCalendarUnitMinute
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.UserNotifications.UNCalendarNotificationTrigger
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter
import kotlin.coroutines.resume

/** Pre-schedules the "cycle starts" and "break starts" notices of cyclic medications. */
class IOSCycleNotifier(
    private val medicationDao: MedicationDao,
    private val planner: CycleTransitionPlanner,
    private val notificationPrefs: NotificationPreferences,
) {

    /**
     * Replaces the pending cycle notices and returns how many were queued, so the caller
     * can deduct them from the notification budget. Delivered notices stay visible.
     */
    suspend fun reschedule(now: Long): Int {
        removePending()
        if (!notificationPrefs.notificationsEnabled.first()) return 0
        if (!notificationPrefs.cycleNotificationsEnabled.first()) return 0

        val discreet = notificationPrefs.lockScreenVisibility.first() != LockScreenVisibility.SHOW_WITH_NAMES
        val transitions = planner.transitionsBetween(now, now + EXTENDED_SCHEDULING_WINDOW_MS)
            .take(MAX_CYCLE_NOTIFICATIONS)
        for (transition in transitions) {
            schedule(transition, discreet)
        }
        return transitions.size
    }

    private suspend fun schedule(transition: CycleTransition, discreet: Boolean) {
        val medication = medicationDao.getByIdSync(transition.medicationId) ?: return
        val name = medication.displayName ?: medication.name
        val isStart = transition.type == CycleTransitionType.START

        val content = UNMutableNotificationContent()
        content.setTitle(
            when {
                isStart && discreet -> getString(Res.string.cycle_start_notification_title_discreet)
                isStart -> getString(Res.string.cycle_start_notification_title, name)
                discreet -> getString(Res.string.cycle_end_notification_title_discreet)
                else -> getString(Res.string.cycle_end_notification_title, name)
            },
        )
        content.setBody(
            getString(
                if (isStart) {
                    Res.string.cycle_start_notification_text
                } else {
                    Res.string.cycle_end_notification_text
                },
            ),
        )
        content.setSound(UNNotificationSound.defaultSound)
        content.setThreadIdentifier(CYCLE_THREAD_IDENTIFIER)
        content.setUserInfo(mapOf<Any?, Any?>("type" to NOTIFICATION_TYPE_CYCLE))

        val components = NSCalendar.currentCalendar.components(
            NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay or
                NSCalendarUnitHour or NSCalendarUnitMinute,
            fromDate = NSDate.dateWithTimeIntervalSince1970(transition.atMillis / 1000.0),
        )
        val request = UNNotificationRequest.requestWithIdentifier(
            identifier = "$CYCLE_NOTIFICATION_ID_PREFIX${medication.id}_${transition.type}_${transition.date}",
            content = content,
            trigger = UNCalendarNotificationTrigger.triggerWithDateMatchingComponents(components, repeats = false),
        )
        suspendCancellableCoroutine { cont ->
            UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request) { error ->
                if (error != null) {
                    AppLogger.e(TAG, "Failed to schedule cycle notice: ${error.localizedDescription}")
                }
                cont.resume(Unit)
            }
        }
    }

    private suspend fun removePending() {
        val center = UNUserNotificationCenter.currentNotificationCenter()
        suspendCancellableCoroutine { cont ->
            center.getPendingNotificationRequestsWithCompletionHandler { requests ->
                @Suppress("UNCHECKED_CAST")
                val ids = (requests as? List<UNNotificationRequest>)
                    ?.filter { it.identifier.startsWith(CYCLE_NOTIFICATION_ID_PREFIX) }
                    ?.map { it.identifier }
                    ?: emptyList()
                if (ids.isNotEmpty()) {
                    center.removePendingNotificationRequestsWithIdentifiers(ids)
                }
                cont.resume(Unit)
            }
        }
    }

    private companion object {
        const val TAG = "IOSCycleNotifier"
    }
}
