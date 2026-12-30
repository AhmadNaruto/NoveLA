package my.noveldokusha.webview

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch
import my.noveldokusha.network.GeckoCookieJar
import my.noveldokusha.webview.challenge.ChallengePromptDialog
import okhttp3.Cookie
import org.mozilla.geckoview.GeckoView

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GeckoBrowserScreen(
    startUrl: String,
    onClose: () -> Unit,
    cookieJar: GeckoCookieJar? = null,
    isBypassMode: Boolean = false,
    onChallengeSolved: (List<Cookie>) -> Unit = {},
    onStateReady: ((GeckoBrowserState) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val runtime = remember(context) { GeckoRuntimeHolder.get(context) }
    val state = remember(runtime, startUrl) {
        GeckoBrowserState(
            runtime = runtime,
            startUrl = startUrl,
            cookieJar = cookieJar,
            onChallengeSolved = onChallengeSolved,
        )
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(state) {
        onStateReady?.invoke(state)
    }

    LaunchedEffect(runtime, cookieJar) {
        if (cookieJar != null) {
            GeckoCookieBridge.install(runtime, cookieJar)
        }
    }

    DisposableEffect(state) {
        state.open()
        onDispose {
            state.close()
        }
    }

    LaunchedEffect(state.error) {
        val message = state.error ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(
            message = message,
            withDismissAction = true,
        )
    }

    BackHandler {
        if (state.canGoBack) {
            state.goBack()
        } else {
            onClose()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Surface(tonalElevation = 3.dp) {
                Column {
                    TopAppBar(
                        title = {
                            Text(
                                text = if (isBypassMode) "Selesaikan verifikasi keamanan" else state.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleMedium,
                            )
                        },
                        navigationIcon = {
                            IconButton(onClick = onClose) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Close",
                                )
                            }
                        },
                        actions = {
                            IconButton(onClick = { state.reload() }) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Reload",
                                )
                            }
                            IconButton(
                                onClick = {
                                    state.clearCookiesForCurrentHost {
                                        scope.launch {
                                            snackbarHostState.showSnackbar("Cookies cleared")
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "Clear Cookie",
                                )
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface,
                            titleContentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                    )
                    if (state.loading) {
                        LinearProgressIndicator(
                            progress = { (state.progress / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            state.error?.let { errorMsg ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = errorMsg,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { state.reload() }) {
                            Text("Retry")
                        }
                    }
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                key(state.sessionKey) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            GeckoView(ctx).apply {
                                setSession(state.session)
                            }
                        },
                        update = { geckoView ->
                            if (geckoView.session !== state.session) {
                                geckoView.releaseSession()
                                geckoView.setSession(state.session)
                            }
                        },
                        onRelease = { geckoView ->
                            geckoView.releaseSession()
                        },
                    )
                }
            }
        }

        state.activePrompt?.let { prompt ->
            ChallengePromptDialog(prompt = prompt)
        }
    }
}
