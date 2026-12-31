package my.noveldokusha.settings.sections

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import my.noveldokusha.core.appPreferences.DohMode
import my.noveldokusha.coreui.components.SlimListItem
import my.noveldokusha.coreui.icons.outlined.Http
import my.noveldokusha.coreui.icons.outlined.Security
import my.noveldokusha.coreui.theme.colorAccent
import my.noveldokusha.coreui.theme.textPadding
import my.noveldokusha.network.interceptors.UAPresets
import my.noveldokusha.strings.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsNetwork(
    context: Context,
    scraperUserAgent: MutableState<String>,
    cloudflareBypassEnabled: MutableState<Boolean>,
    cloudflareChallengeTimeoutSeconds: MutableState<Int>,
    ipv4Only: MutableState<Boolean>,
    dohMode: MutableState<DohMode>,
    massAddDelayMs: State<Long>,
    onMassAddDelayChange: (Long) -> Unit,
    downloadDelayMs: State<Long>,
    onDownloadDelayChange: (Long) -> Unit,
    onClearNetworkCache: () -> Unit = {},
) {
    Column {
        Text(
            text = stringResource(id = R.string.network),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.textPadding(),
            color = colorAccent()
        )

        // User-Agent setting
        var showUserAgentDialog by remember { mutableStateOf(false) }
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.scraper_user_agent))
            },
            supportingContent = {
                Text(
                    text = if (scraperUserAgent.value.isBlank()) {
                        stringResource(R.string.default_user_agent)
                    } else {
                        scraperUserAgent.value.take(50) + if (scraperUserAgent.value.length > 50) "..." else ""
                    }
                )
            },
            leadingContent = {
                Icon(Icons.Outlined.Http, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            onClick = { showUserAgentDialog = true }
        )

        if (showUserAgentDialog) {
            var tempUserAgent by remember { mutableStateOf(scraperUserAgent.value) }
            val hasInvalidChars = tempUserAgent.isNotBlank() && tempUserAgent.any { it.code > 127 }
            Dialog(onDismissRequest = { showUserAgentDialog = false }) {
                Card {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.scraper_user_agent),
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.padding(bottom = 16.dp),
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        val presetEntries = remember { UAPresets.allPresets().entries.toList() }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = tempUserAgent.isBlank(),
                                onClick = { tempUserAgent = "" },
                                label = { Text(text = stringResource(R.string.default_user_agent)) }
                            )
                            presetEntries.forEach { (name, ua) ->
                                FilterChip(
                                    selected = tempUserAgent == ua,
                                    onClick = { tempUserAgent = ua },
                                    label = { Text(text = name) }
                                )
                            }
                        }

                        OutlinedTextField(
                            value = tempUserAgent,
                            onValueChange = { tempUserAgent = it },
                            label = { Text(stringResource(R.string.user_agent), color = MaterialTheme.colorScheme.onSurface) },
                            modifier = Modifier.fillMaxWidth(),
                            isError = hasInvalidChars,
                            supportingText = {
                                if (hasInvalidChars) {
                                    Text(
                                        text = stringResource(R.string.user_agent_invalid_chars),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else {
                                    Text(stringResource(R.string.leave_empty_for_default))
                                }
                            },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = if (hasInvalidChars) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                unfocusedBorderColor = if (hasInvalidChars) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                cursorColor = MaterialTheme.colorScheme.onSurface
                            )
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 16.dp),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = { showUserAgentDialog = false },
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                )
                            ) {
                                Text(stringResource(android.R.string.cancel))
                            }
                            TextButton(
                                onClick = {
                                    scraperUserAgent.value = tempUserAgent.trim()
                                    showUserAgentDialog = false
                                },
                                enabled = !hasInvalidChars,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                )
                            ) {
                                Text(stringResource(android.R.string.ok))
                            }
                        }
                    }
                }
            }
        }

        // Cloudflare bypass toggle (takes effect immediately)
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.cloudflare_bypass))
            },
            supportingContent = {
                Text(text = stringResource(R.string.cloudflare_bypass_description))
            },
            leadingContent = {
                Icon(Icons.Outlined.Security, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            trailingContent = {
                Switch(
                    checked = cloudflareBypassEnabled.value,
                    onCheckedChange = { cloudflareBypassEnabled.value = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = colorAccent(),
                        checkedTrackColor = colorAccent().copy(alpha = 0.4f),
                    )
                )
            }
        )

        // Cloudflare manual challenge timeout setting
        var showTimeoutDialog by remember { mutableStateOf(false) }
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.cloudflare_challenge_timeout))
            },
            supportingContent = {
                Column {
                    Text(text = stringResource(R.string.cloudflare_challenge_timeout_description))
                    Text(
                        text = stringResource(R.string.seconds_format, cloudflareChallengeTimeoutSeconds.value),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            leadingContent = {
                Icon(Icons.Outlined.Security, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            onClick = { showTimeoutDialog = true }
        )

        if (showTimeoutDialog) {
            val options = remember { listOf(30, 45, 60, 90, 120) }
            Dialog(onDismissRequest = { showTimeoutDialog = false }) {
                Card {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.cloudflare_challenge_timeout),
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.padding(bottom = 12.dp),
                        )
                        options.forEach { seconds ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        cloudflareChallengeTimeoutSeconds.value = seconds
                                        showTimeoutDialog = false
                                    }
                                    .padding(vertical = 6.dp)
                            ) {
                                RadioButton(
                                    selected = cloudflareChallengeTimeoutSeconds.value == seconds,
                                    onClick = {
                                        cloudflareChallengeTimeoutSeconds.value = seconds
                                        showTimeoutDialog = false
                                    }
                                )
                                Text(
                                    text = stringResource(R.string.seconds_format, seconds),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // IPv4 only toggle (for ISPs without working IPv6)
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.ipv4_only))
            },
            supportingContent = {
                Text(text = stringResource(R.string.ipv4_only_description))
            },
            leadingContent = {
                Icon(Icons.Outlined.Http, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            trailingContent = {
                Switch(
                    checked = ipv4Only.value,
                    onCheckedChange = { ipv4Only.value = it },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = colorAccent(),
                        checkedTrackColor = colorAccent().copy(alpha = 0.4f),
                    )
                )
            }
        )

        // DNS-over-HTTPS (DoH) mode selector
        var showDohDialog by remember { mutableStateOf(false) }
        val dohLabelRes = when (dohMode.value) {
            DohMode.SYSTEM_FIRST -> R.string.doh_mode_system_first
            DohMode.DOH_FIRST -> R.string.doh_mode_doh_first
            DohMode.DISABLED -> R.string.doh_mode_disabled
        }
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.doh_mode))
            },
            supportingContent = {
                Text(text = stringResource(dohLabelRes))
            },
            leadingContent = {
                Icon(Icons.Outlined.Http, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            onClick = { showDohDialog = true }
        )

        if (showDohDialog) {
            val modes = remember {
                listOf(
                    DohMode.SYSTEM_FIRST to R.string.doh_mode_system_first,
                    DohMode.DOH_FIRST to R.string.doh_mode_doh_first,
                    DohMode.DISABLED to R.string.doh_mode_disabled,
                )
            }
            Dialog(onDismissRequest = { showDohDialog = false }) {
                Card {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.doh_mode),
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.padding(bottom = 12.dp),
                        )
                        modes.forEach { (mode, labelRes) ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        dohMode.value = mode
                                        showDohDialog = false
                                    }
                                    .padding(vertical = 6.dp)
                            ) {
                                RadioButton(
                                    selected = dohMode.value == mode,
                                    onClick = {
                                        dohMode.value = mode
                                        showDohDialog = false
                                    }
                                )
                                Text(
                                    text = stringResource(labelRes),
                                    modifier = Modifier.padding(start = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Download delay setting
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.download_delay))
            },
            supportingContent = {
                Column {
                    Text(text = stringResource(R.string.download_delay_description))
                    Text(
                        text = "${downloadDelayMs.value / 1000}.${(downloadDelayMs.value % 1000) / 100} s",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            leadingContent = {
                Icon(Icons.Outlined.Http, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            modifier = Modifier.clickable {
                val newDelay = when (downloadDelayMs.value) {
                    0L -> 500L
                    500L -> 1000L
                    1000L -> 2000L
                    2000L -> 3000L
                    3000L -> 5000L
                    5000L -> 10000L
                    else -> 0L
                }
                onDownloadDelayChange(newDelay)
            }
        )

        // Add delay setting
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.add_delay))
            },
            supportingContent = {
                Column {
                    Text(text = stringResource(R.string.add_delay_description, massAddDelayMs.value / 1000))
                }
            },
            leadingContent = {
                Icon(Icons.Outlined.Http, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            modifier = Modifier.clickable {
                val newDelay = when (massAddDelayMs.value) {
                    0L -> 1000L
                    1000L -> 2000L
                    2000L -> 3000L
                    3000L -> 5000L
                    else -> 0L
                }
                onMassAddDelayChange(newDelay)
            }
        )

        // Clear network cache & cookies
        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.clear_network_cache))
            },
            supportingContent = {
                Text(text = stringResource(R.string.clear_network_cache_description))
            },
            leadingContent = {
                Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            onClick = onClearNetworkCache
        )

        // Battery optimization setting
        val powerManager = remember { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }
        val isIgnoringBatteryOptimizations = remember { mutableStateOf(false) }
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    isIgnoringBatteryOptimizations.value =
                        powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        SlimListItem(
            headlineContent = {
                Text(text = stringResource(R.string.battery_optimization))
            },
            supportingContent = {
                Column {
                    Text(
                        text = stringResource(
                            if (isIgnoringBatteryOptimizations.value) R.string.battery_optimization_disabled
                            else R.string.battery_optimization_enabled
                        )
                    )
                    Text(
                        text = stringResource(R.string.battery_optimization_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            leadingContent = {
                Icon(Icons.Outlined.Security, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            onClick = {
                if (isIgnoringBatteryOptimizations.value) {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    context.startActivity(intent)
                } else {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    context.startActivity(intent)
                }
            }
        )
    }
}
