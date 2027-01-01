package my.noveldokusha.settings.sections

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import my.noveldokusha.coreui.icons.outlined.BugReport
import my.noveldokusha.coreui.icons.outlined.DeleteSweep
import my.noveldokusha.coreui.icons.outlined.Save
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import my.noveldokusha.coreui.components.SlimListItem
import my.noveldokusha.coreui.theme.colorAccent
import my.noveldokusha.coreui.theme.textPadding
import my.noveldokusha.strings.R

@Composable
internal fun SettingsSupport(
    logsSize: String,
    isCleaningLogs: Boolean,
    onViewLogs: () -> Unit = {},
    onExportLogs: () -> Unit,
    onRequestCleanLogs: () -> Unit,
) {
    Column {
        Text(
            text = stringResource(R.string.support),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.textPadding(),
            color = colorAccent()
        )
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.view_logs))
            },
            supportingContent = {
                Text(text = stringResource(R.string.view_logs_description))
            },
            leadingContent = {
                Icon(Icons.Outlined.BugReport, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            modifier = Modifier.clickable { onViewLogs() }
        )
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.export_logs))
            },
            supportingContent = {
                Text(text = stringResource(R.string.export_logs_description))
            },
            leadingContent = {
                Icon(Icons.Outlined.Save, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            modifier = Modifier.clickable { onExportLogs() }
        )
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.clear_logs))
            },
            supportingContent = {
                Text(text = stringResource(id = R.string.size) + " " + logsSize)
            },
            leadingContent = {
                if (isCleaningLogs) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(Icons.Outlined.DeleteSweep, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            modifier = Modifier.clickable(enabled = !isCleaningLogs) { onRequestCleanLogs() }
        )
    }
}
