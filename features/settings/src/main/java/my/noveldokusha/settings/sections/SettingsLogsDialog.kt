package my.noveldokusha.settings.sections

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import my.noveldokusha.core.AppLogFiles
import my.noveldokusha.coreui.icons.filled.ContentCopy
import my.noveldokusha.coreui.icons.outlined.DeleteSweep
import my.noveldokusha.coreui.icons.outlined.Save
import my.noveldokusha.strings.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsLogsDialog(
    entries: List<AppLogFiles.LogEntryContent>,
    isLoading: Boolean,
    isCleaningLogs: Boolean,
    logsSize: String,
    onRefresh: () -> Unit,
    onCopy: (selectedIndex: Int) -> Unit,
    onExport: () -> Unit,
    onClearLogs: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableIntStateOf(-1) }
    val scrollState = rememberScrollState()

    // Reset selection cleanly if refresh changes the available file list
    LaunchedEffect(entries) {
        if (selectedTab >= entries.size) {
            selectedTab = -1
        }
    }

    LaunchedEffect(selectedTab) {
        scrollState.scrollTo(0)
    }

    val displayedText = remember(entries, selectedTab) {
        when {
            entries.isEmpty() -> ""
            selectedTab in entries.indices -> entries[selectedTab].content
            entries.size == 1 -> entries.first().content
            else -> entries.joinToString("\n\n") { entry ->
                "=== ${entry.label} ===\n${entry.content}"
            }
        }
    }

    val isTruncated = remember(entries, selectedTab) {
        if (selectedTab in entries.indices) {
            entries[selectedTab].isTruncated
        } else {
            entries.any { it.isTruncated }
        }
    }

    val displayedTotalBytes = remember(entries, selectedTab) {
        if (selectedTab in entries.indices) {
            entries[selectedTab].totalBytes
        } else {
            entries.sumOf { it.totalBytes }
        }
    }

    BasicAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.85f),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.view_logs),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.size) + " " + logsSize,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onRefresh, enabled = !isLoading && !isCleaningLogs) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.refresh),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onExport, enabled = entries.isNotEmpty() && !isLoading && !isCleaningLogs) {
                        Icon(
                            imageVector = Icons.Outlined.Save,
                            contentDescription = stringResource(R.string.export_logs),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = onClearLogs,
                        enabled = entries.isNotEmpty() && !isLoading && !isCleaningLogs,
                    ) {
                        if (isCleaningLogs) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.DeleteSweep,
                                contentDescription = stringResource(R.string.clear_logs),
                                tint = if (entries.isNotEmpty() && !isLoading) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                },
                            )
                        }
                    }
                }

                if (entries.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (entries.size > 1) {
                            FilterChip(
                                selected = selectedTab == -1,
                                onClick = { selectedTab = -1 },
                                label = { Text(stringResource(R.string.logs_viewer_all)) },
                            )
                        }
                        entries.forEachIndexed { idx, entry ->
                            val selected = entries.size == 1 || selectedTab == idx
                            val sizeLabel = remember(entry.totalBytes) {
                                Formatter.formatShortFileSize(context, entry.totalBytes)
                            }
                            FilterChip(
                                selected = selected,
                                onClick = { selectedTab = idx },
                                label = {
                                    Text(
                                        text = "${entry.label} ($sizeLabel)",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }

                if (isTruncated) {
                    val formattedSize = remember(displayedTotalBytes) {
                        Formatter.formatFileSize(context, displayedTotalBytes)
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.logs_truncated_notice, formattedSize),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }

                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    when {
                        isLoading -> {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        }

                        displayedText.isBlank() -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(R.string.logs_viewer_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        else -> {
                            SelectionContainer {
                                Text(
                                    text = displayedText,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(scrollState)
                                        .padding(10.dp),
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(onClick = onDismiss) {
                        Text(stringResource(R.string.close))
                    }
                    Button(
                        onClick = { onCopy(selectedTab) },
                        enabled = entries.isNotEmpty() && !isLoading,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.copy))
                    }
                }
            }
        }
    }
}
