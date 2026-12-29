package com.aharou.feature.agent.presentation.component

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.dialogTextFieldColors
import com.aharou.feature.agent.domain.suggestion.feedUrls
import com.aharou.feature.agent.domain.suggestion.CarePreferences
import com.aharou.feature.agent.domain.suggestion.CareOption
import com.aharou.feature.settings.presentation.component.SettingsDivider
import com.aharou.feature.agent.presentation.AboutYouViewModel

@Composable
internal fun RecommendationSources(state: AboutYouViewModel.UiState, initial: CarePreferences,
    onSave: (String, Boolean, CarePreferences) -> Unit, close: () -> Unit) {
    var care by remember(initial) { mutableStateOf(initial) }
    var start by remember(initial) { mutableStateOf(initial.quietStart.toString()) }
    var end by remember(initial) { mutableStateOf(initial.quietEnd.toString()) }
    val next = care.copy(city = care.city.trim(), birthday = care.birthday.trim(),
        quietStart = start.toIntOrNull() ?: -1, quietEnd = end.toIntOrNull() ?: -1)
    val context = LocalContext.current
    var text by remember { mutableStateOf(state.subscriptions.joinToString("\n")) }
    var calendar by remember { mutableStateOf(state.calendarEnabled) }
    var granted by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        granted = allowed
        calendar = allowed
    }
    val valid = remember(text) { runCatching { feedUrls(text) }.isSuccess }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.skills_market_detail_source)) },
        text = {
            Column(Modifier.imePadding().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                Text(stringResource(R.string.todo_dashboard_title) + " · " + stringResource(R.string.scheduled_task_service_title))
                Text("GitHub · " + stringResource(if (state.githubConnected == true) R.string.common_enabled else R.string.guess_github_hint))
                AppTextField(value = text, onValueChange = { text = it }, label = "RSS / Atom · HTTPS",
                    singleLine = false, minLines = 2, maxLines = 6, isError = !valid, colors = dialogTextFieldColors())
                if (!valid) Text(stringResource(R.string.common_error) + " · HTTPS", color = MaterialTheme.colorScheme.error)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.permissions_calendar_desc), Modifier.weight(1f))
                    AppSwitch(checked = calendar && granted, onCheckedChange = {
                        if (it && !granted) request.launch(Manifest.permission.READ_CALENDAR) else calendar = it
                    })
                }
                if (!granted) Text(stringResource(R.string.settings_permission_denied), style = MaterialTheme.typography.bodySmall)
                SettingsDivider()
                Text(stringResource(R.string.care_hint), style = MaterialTheme.typography.bodySmall)
                CareOption.entries.forEach { option ->
                    if (option == CareOption.ENABLED || care.allows(CareOption.ENABLED)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(option.label), Modifier.weight(1f))
                            AppSwitch(checked = care.allows(option), onCheckedChange = { care = care.toggle(option, it) })
                        }
                        if (option == CareOption.WEATHER && care.allows(option)) {
                            AppTextField(care.city, { care = care.copy(city = it) }, label = stringResource(R.string.care_city), colors = dialogTextFieldColors())
                        }
                        if (option == CareOption.AGENDA && care.allows(option)) {
                            Text(stringResource(R.string.care_calendar_note), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (care.allows(CareOption.ENABLED)) {
                    AppTextField(care.birthday, { care = care.copy(birthday = it) }, label = stringResource(R.string.care_birthday), colors = dialogTextFieldColors())
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        AppTextField(start, { start = it }, Modifier.weight(1f), label = stringResource(R.string.care_quiet_start), colors = dialogTextFieldColors())
                        AppTextField(end, { end = it }, Modifier.weight(1f), label = stringResource(R.string.care_quiet_end), colors = dialogTextFieldColors())
                    }
                    Text(stringResource(R.string.care_quiet_hint), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.care_feedback), style = MaterialTheme.typography.bodySmall)
                }
                if (!next.valid()) Text(stringResource(R.string.care_invalid), color = MaterialTheme.colorScheme.error)
                if (care.muted.isNotEmpty()) Text(stringResource(R.string.care_muted))
                care.muted.sorted().forEach { topic ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(topic, Modifier.weight(1f))
                        TextButton(onClick = { care = care.copy(muted = care.muted - topic) }) { Text(stringResource(R.string.memory_archive_restore)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = valid && next.valid(), onClick = { onSave(text, calendar && granted, next); close() }) { Text(stringResource(R.string.common_save)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.common_cancel)) } },
    )
}
