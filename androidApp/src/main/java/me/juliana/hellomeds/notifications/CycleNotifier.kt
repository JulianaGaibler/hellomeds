// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.notifications

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.model.enums.LockScreenVisibility
import me.juliana.hellomeds.data.preferences.NotificationPreferences
import me.juliana.hellomeds.data.service.CycleTransitionPlanner
import me.juliana.hellomeds.data.util.AppLogger
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * Posts the "cycle starts" and "break starts" notices of cyclic medications.
 * [AlarmReconciler] calls it on every run and wakes up for the next transition.
 */
class CycleNotifier(
    private val context: Context,
    private val medicationDao: MedicationDao,
    private val planner: CycleTransitionPlanner,
    private val notificationBuilder: NotificationBuilder,
    private val notificationPrefs: NotificationPreferences,
) {
    private val mutex = Mutex()

    /** Posts notices that became due since the last run. Failures are logged, never thrown. */
    suspend fun postDue(now: Long) = mutex.withLock {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return@withLock
            }

            // The watermark also advances while disabled so that enabling does not replay notices
            if (isEnabled()) {
                val lastRun = notificationPrefs.lastCycleNoticeAt.first().coerceAtMost(now)
                val from = maxOf(lastRun, now - CATCH_UP_MS)
                val visibility = notificationPrefs.lockScreenVisibility.first()
                val discreet = visibility != LockScreenVisibility.SHOW_WITH_NAMES
                val notificationManager = context.getSystemService(NotificationManager::class.java)

                for (transition in planner.transitionsBetween(from, now)) {
                    val medication = medicationDao.getByIdSync(transition.medicationId) ?: continue
                    val notificationId = NotificationIdGenerator.generateCycleNotificationId(medication.id)
                    notificationManager.notify(
                        notificationId,
                        notificationBuilder.buildCycleNotification(
                            medication,
                            transition.type,
                            notificationId,
                            discreet,
                            visibility,
                        ),
                    )
                    AppLogger.i(TAG, "Cycle notice posted: medicationId=${medication.id}, type=${transition.type}")
                }
            }
            notificationPrefs.setLastCycleNoticeAt(now)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Cycle notice failed", e)
        }
    }

    /** Time of the next notice after [now], or null if there is none or notices are off. */
    suspend fun nextTransitionAfter(now: Long): Long? = try {
        if (isEnabled()) planner.transitionsBetween(now, now + LOOKAHEAD_MS).firstOrNull()?.atMillis else null
    } catch (e: Exception) {
        AppLogger.e(TAG, "Failed to find the next cycle transition", e)
        null
    }

    private suspend fun isEnabled(): Boolean = notificationPrefs.notificationsEnabled.first() &&
        notificationPrefs.cycleNotificationsEnabled.first()

    private companion object {
        const val TAG = "CycleNotifier"

        /** A notice missed by more than this is dropped. */
        val CATCH_UP_MS = 12.hours.inWholeMilliseconds

        /** Covers the longest configurable cycle (365 active and 365 break days). */
        val LOOKAHEAD_MS = 731.days.inWholeMilliseconds
    }
}
