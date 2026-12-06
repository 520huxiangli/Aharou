package com.aharou.feature.agent.presentation.component

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import com.aharou.R

@Composable
internal fun ReleaseSourceLink(url: String) {
    val handler = LocalUriHandler.current
    TextButton(onClick = { handler.openUri(url) }) { Text(stringResource(R.string.guess_source_open)) }
}
