// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.ui.components.medication

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.juliana.hellomeds.shared.Res
import me.juliana.hellomeds.shared.action_cancel
import me.juliana.hellomeds.shared.action_save
import me.juliana.hellomeds.shared.due_dose_keep
import me.juliana.hellomeds.shared.due_dose_message
import me.juliana.hellomeds.shared.due_dose_not_yet
import me.juliana.hellomeds.shared.due_dose_skipped
import me.juliana.hellomeds.shared.due_dose_taken
import me.juliana.hellomeds.shared.due_dose_title
import me.juliana.hellomeds.shared.due_dose_unlogged
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.juliana.hellomeds.data.service.DueDose
import me.juliana.hellomeds.data.service.DueDoseChoice
import me.juliana.hellomeds.ui.util.formatShortDate
import me.juliana.hellomeds.ui.util.formatTime
import me.juliana.hellomeds.ui.viewmodel.DueDoseGate
import me.juliana.hellomeds.ui.viewmodel.DueDoseQuestion
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import kotlin.time.Instant

/** Shows the pending question of the [DueDoseGate]. Place it once, above the navigation. */
@Composable
fun DueDoseDialogHost(gate: DueDoseGate = koinInject()) {
    val question by gate.question.collectAsStateWithLifecycle()
    question?.let { DueDoseDialog(it) }
}

private fun options(dose: DueDose, removes: Boolean): List<DueDoseChoice> = listOf(
    DueDoseChoice.TAKEN,
    DueDoseChoice.SKIPPED,
    when {
        removes -> DueDoseChoice.UNLOGGED
        dose.canMoveToNewTime -> DueDoseChoice.NOT_YET
        else -> DueDoseChoice.KEEP
    },
)

@Composable
private fun DueDoseDialog(question: DueDoseQuestion) {
    // The last option changes nothing about what happened, so it is preselected.
    val choices = remember(question) {
        mutableStateMapOf(
            *question.doses.map { (dose, _) -> dose.key to options(dose, question.removes).last() }.toTypedArray(),
        )
    }

    AlertDialog(
        onDismissRequest = { question.answer(null) },
        title = { Text(stringResource(Res.string.due_dose_title)) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(Res.string.due_dose_message))
                question.doses.forEach { (dose, medication) ->
                    val time = Instant.fromEpochMilliseconds(dose.event.scheduledTime)
                        .toLocalDateTime(TimeZone.currentSystemDefault())
                    Column {
                        Text(
                            text = medication?.let { it.displayName?.takeIf(String::isNotBlank) ?: it.name }.orEmpty(),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = "${formatShortDate(time.date)}, ${formatTime(time.time)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            options(dose, question.removes).forEach { choice ->
                                FilterChip(
                                    selected = choices[dose.key] == choice,
                                    onClick = { choices[dose.key] = choice },
                                    label = { Text(label(choice)) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { question.answer(choices.toMap()) }) {
                Text(stringResource(Res.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = { question.answer(null) }) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}

@Composable
private fun label(choice: DueDoseChoice): String = stringResource(
    when (choice) {
        DueDoseChoice.TAKEN -> Res.string.due_dose_taken
        DueDoseChoice.SKIPPED -> Res.string.due_dose_skipped
        DueDoseChoice.NOT_YET -> Res.string.due_dose_not_yet
        DueDoseChoice.UNLOGGED -> Res.string.due_dose_unlogged
        DueDoseChoice.KEEP -> Res.string.due_dose_keep
    },
)
