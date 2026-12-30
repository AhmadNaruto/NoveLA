package my.noveldokusha.webview.challenge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Composable host that renders [HiddenGeckoViewHost] (hidden by default) together with
 * human-in-the-loop [InterventionUi] when [ChallengeSessionSnapshot.isViewVisible] is `true`.
 */
@Composable
fun HeadlessChallengeHostContent(
    sessionManager: SessionManager,
    snapshot: ChallengeSessionSnapshot,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onManualTrigger: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize()) {
        // Single GeckoView remains attached across IDLE/LOADING/INTERVENTION/VERIFYING/SUCCESS.
        HiddenGeckoViewHost(
            sessionManager = sessionManager,
            isVisible = snapshot.isViewVisible,
            keepLayoutWhileHidden = true,
            modifier = Modifier.fillMaxSize(),
        )

        if (snapshot.isViewVisible) {
            InterventionUiChrome(
                snapshot = snapshot,
                onCancel = onCancel,
                onRetry = onRetry,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            HeadlessBackgroundStatusOverlay(
                snapshot = snapshot,
                onManualTrigger = onManualTrigger,
                onCancel = onCancel,
                onRetry = onRetry,
                modifier = Modifier.fillMaxSize(),
            )
        }

        snapshot.activePrompt?.let { prompt ->
            ChallengePromptDialog(prompt = prompt)
        }
    }
}

/**
 * Top intervention chrome overlaid only around the revealed [GeckoView] when
 * [ChallengeState.USER_INTERVENTION_REQUIRED] is active.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InterventionUiChrome(
    snapshot: ChallengeSessionSnapshot,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = remember(snapshot.currentUrl, snapshot.targetUrl) {
        ChallengeHeuristics.extractHost(snapshot.currentUrl.ifBlank { snapshot.targetUrl })
    }

    Scaffold(
        modifier = modifier,
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            Surface(tonalElevation = 4.dp, color = MaterialTheme.colorScheme.surface) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TopAppBar(
                        title = {
                            Column {
                                Text(
                                    text = "Selesaikan verifikasi keamanan",
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (host.isNotBlank()) {
                                    Text(
                                        text = host,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        navigationIcon = {
                            IconButton(onClick = onCancel) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Cancel",
                                )
                            }
                        },
                        actions = {
                            TextButton(onClick = onRetry) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                )
                                Text(text = "Retry", modifier = Modifier.padding(start = 4.dp))
                            }
                            TextButton(onClick = onCancel) {
                                Text("Cancel")
                            }
                        },
                    )
                    if (snapshot.isLoading) {
                        LinearProgressIndicator(
                            progress = { (snapshot.progress / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    snapshot.failureReason?.let { hint ->
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = hint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        // Leave inner area transparent so the underlying interactive GeckoView receives all touches.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        )
    }
}

@Composable
private fun HeadlessBackgroundStatusOverlay(
    snapshot: ChallengeSessionSnapshot,
    onManualTrigger: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (snapshot.state) {
                ChallengeState.IDLE,
                ChallengeState.LOADING,
                ChallengeState.CHALLENGE_CHECK,
                ChallengeState.VERIFYING -> {
                    CircularProgressIndicator()
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = when (snapshot.state) {
                            ChallengeState.VERIFYING -> "Memverifikasi sesi keamanan..."
                            ChallengeState.CHALLENGE_CHECK -> "Memeriksa status halaman..."
                            else -> "Memuat halaman di latar belakang..."
                        },
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = ChallengeHeuristics.extractHost(snapshot.targetUrl),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = onCancel) {
                            Text("Cancel")
                        }
                        TextButton(onClick = onManualTrigger) {
                            Text("Tampilkan Browser")
                        }
                    }
                }

                ChallengeState.SUCCESS -> {
                    Text(
                        text = "Verifikasi selesai",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Sesi kembali ke mode tersembunyi dan alur dapat dilanjutkan.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                ChallengeState.FAILED -> {
                    Text(
                        text = snapshot.failureReason ?: "Verifikasi gagal.",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = onCancel) {
                            Text("Cancel")
                        }
                        Button(onClick = onRetry) {
                            Text("Retry")
                        }
                    }
                }

                ChallengeState.CANCELLED -> {
                    Text(
                        text = "Verifikasi dibatalkan.",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }

                ChallengeState.USER_INTERVENTION_REQUIRED -> Unit
            }
        }
    }
}

@Composable
fun ChallengePromptDialog(prompt: ChallengePromptRequest) {
    when (prompt) {
        is ChallengePromptRequest.Alert -> {
            AlertDialog(
                onDismissRequest = { prompt.dismiss() },
                title = { Text(prompt.title) },
                text = { Text(prompt.message) },
                confirmButton = {
                    TextButton(onClick = { prompt.dismiss() }) {
                        Text("OK")
                    }
                },
            )
        }

        is ChallengePromptRequest.Confirm -> {
            AlertDialog(
                onDismissRequest = { prompt.dismiss() },
                title = { Text(prompt.title) },
                text = { Text(prompt.message) },
                confirmButton = {
                    TextButton(onClick = { prompt.confirm(true) }) {
                        Text(prompt.positiveLabel)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { prompt.confirm(false) }) {
                        Text(prompt.negativeLabel)
                    }
                },
            )
        }

        is ChallengePromptRequest.TextInput -> {
            var input by remember(prompt.id) { mutableStateOf(prompt.defaultValue) }
            AlertDialog(
                onDismissRequest = { prompt.dismiss() },
                title = { Text(prompt.title) },
                text = {
                    Column {
                        if (prompt.message.isNotBlank()) {
                            Text(prompt.message)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { prompt.confirm(input) }) {
                        Text("OK")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { prompt.dismiss() }) {
                        Text("Batal")
                    }
                },
            )
        }

        is ChallengePromptRequest.Auth -> {
            var username by remember(prompt.id) { mutableStateOf(prompt.initialUsername) }
            var password by remember(prompt.id) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { prompt.dismiss() },
                title = { Text(prompt.title) },
                text = {
                    Column {
                        if (prompt.message.isNotBlank()) {
                            Text(prompt.message)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        if (!prompt.onlyPassword) {
                            OutlinedTextField(
                                value = username,
                                onValueChange = { username = it },
                                label = { Text("Username") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { prompt.confirm(username, password) }) {
                        Text("Masuk")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { prompt.dismiss() }) {
                        Text("Batal")
                    }
                },
            )
        }

        is ChallengePromptRequest.Choice -> {
            val selectedIds = remember(prompt.id) {
                mutableStateListOf<String>().apply {
                    addAll(prompt.options.filter { it.selected }.map { it.id })
                }
            }
            AlertDialog(
                onDismissRequest = { prompt.dismiss() },
                title = { Text(prompt.title) },
                text = {
                    LazyColumn {
                        items(prompt.options, key = { it.id }) { option ->
                            val checked = option.id in selectedIds
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (prompt.multiple) {
                                    Checkbox(
                                        checked = checked,
                                        enabled = !option.disabled,
                                        onCheckedChange = { isChecked ->
                                            if (isChecked) {
                                                if (!checked) selectedIds.add(option.id)
                                            } else {
                                                selectedIds.remove(option.id)
                                            }
                                        },
                                    )
                                } else {
                                    RadioButton(
                                        selected = checked,
                                        enabled = !option.disabled,
                                        onClick = {
                                            selectedIds.clear()
                                            selectedIds.add(option.id)
                                        },
                                    )
                                }
                                Text(
                                    text = option.label,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { prompt.confirm(selectedIds.toList()) }) {
                        Text("Pilih")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { prompt.dismiss() }) {
                        Text("Batal")
                    }
                },
            )
        }
    }
}
