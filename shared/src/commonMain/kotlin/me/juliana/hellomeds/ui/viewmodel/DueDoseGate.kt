// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.ui.viewmodel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.service.DoseKey
import me.juliana.hellomeds.data.service.DueDose
import me.juliana.hellomeds.data.service.DueDoseChoice
import me.juliana.hellomeds.data.util.AppLogger

/** A change that waits for the user to say what happened to its due doses. */
class DueDoseQuestion(
    val doses: List<Pair<DueDose, Medication?>>,
    /** True when the schedule is archived or deleted, not edited. */
    val removes: Boolean,
    /** Null cancels the change. */
    val answer: (Map<DoseKey, DueDoseChoice>?) -> Unit,
)

/**
 * Asks about due, unlogged doses before a schedule changes. It outlives the screen that started
 * the change, which may close while the question is open.
 */
class DueDoseGate(
    private val medicationDao: MedicationDao,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
) {
    private val _question = MutableStateFlow<DueDoseQuestion?>(null)
    val question: StateFlow<DueDoseQuestion?> = _question.asStateFlow()

    private val oneAtATime = Mutex()

    /** Runs [apply] with the user's answers, right away when there is nothing to ask. */
    fun submit(
        removes: Boolean,
        dueDoses: suspend () -> List<DueDose>,
        onError: suspend () -> Unit,
        apply: suspend (Map<DoseKey, DueDoseChoice>) -> Unit,
    ) {
        scope.launch {
            try {
                oneAtATime.withLock {
                    val due = dueDoses()
                    val choices = if (due.isEmpty()) emptyMap() else ask(due, removes)
                    if (choices != null) apply(choices)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("DueDoseGate", "Schedule change failed: ${e.message}", e)
                onError()
            }
        }
    }

    private suspend fun ask(due: List<DueDose>, removes: Boolean): Map<DoseKey, DueDoseChoice>? {
        val answer = CompletableDeferred<Map<DoseKey, DueDoseChoice>?>()
        val doses = due.map { it to medicationDao.getByIdSync(it.event.medicationId) }
        _question.value = DueDoseQuestion(doses, removes) { answer.complete(it) }
        return try {
            answer.await()
        } finally {
            _question.value = null
        }
    }
}
