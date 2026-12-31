@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.data.local.ReleaseReminder
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionButton
import com.nuvio.tv.ui.screens.settings.SettingsDialogActionRow
import com.nuvio.tv.ui.theme.NuvioTheme

/** Says which releases the user asked to be reminded of are out. */
@Composable
fun ReleaseReminderDialog(reminders: List<ReleaseReminder>, onDismiss: () -> Unit) {
    val okFocus = remember { FocusRequester() }
    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.release_reminder_title),
        width = 460.dp,
    ) {
        Text(
            text = reminders.map { it.title }.distinct().joinToString("\n"),
            style = MaterialTheme.typography.bodyLarge,
            color = NuvioTheme.colors.TextPrimary,
            maxLines = 8,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        SettingsDialogActionRow {
            SettingsDialogActionButton(
                text = stringResource(R.string.release_reminder_ok),
                onClick = onDismiss,
                modifier = Modifier.focusRequester(okFocus),
                primary = true,
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { okFocus.requestFocus() } }
}
