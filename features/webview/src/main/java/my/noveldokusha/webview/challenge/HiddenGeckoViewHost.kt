package my.noveldokusha.webview.challenge

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.mozilla.geckoview.GeckoView

/**
 * Single-host container that keeps one [GeckoView] attached to [SessionManager]'s active
 * [org.mozilla.geckoview.GeckoSession] while defaulting to a hidden state (`View.GONE`).
 *
 * Why single-host reveal instead of moving a `GeckoSession` across two `GeckoView` instances:
 * - Calling `releaseSession()` on a hidden host and `setSession()` on a second Activity/Dialog
 *   can drop in-flight input/compositor state or recreate viewport metrics mid-Turnstile.
 * - Toggling [View.GONE] <-> [View.VISIBLE] on the single attached [GeckoView] keeps the exact
 *   same session, storage, cookies, and fingerprint intact.
 *
 * Trade-off note on [keepLayoutWhileHidden]:
 * - `false` (default): sets `View.GONE` when hidden (zero draw overhead).
 * - `true`: sets `View.INVISIBLE` when hidden so Gecko keeps full viewport dimensions and active
 *   `requestAnimationFrame` for pages/widgets that stall when collapsed to `0x0`.
 */
@Composable
fun HiddenGeckoViewHost(
    sessionManager: SessionManager,
    isVisible: Boolean,
    modifier: Modifier = Modifier,
    keepLayoutWhileHidden: Boolean = false,
) {
    val targetVisibility = when {
        isVisible -> View.VISIBLE
        keepLayoutWhileHidden -> View.INVISIBLE
        else -> View.GONE
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                GeckoView(context).apply {
                    visibility = targetVisibility
                    isFocusable = isVisible
                    isFocusableInTouchMode = isVisible
                    sessionManager.attachToView(this)
                }
            },
            update = { geckoView ->
                if (geckoView.visibility != targetVisibility) {
                    geckoView.visibility = targetVisibility
                }
                geckoView.isFocusable = isVisible
                geckoView.isFocusableInTouchMode = isVisible
                sessionManager.attachToView(geckoView)
            },
            onRelease = { geckoView ->
                sessionManager.detachFromView(geckoView)
            },
        )
    }

    DisposableEffect(sessionManager) {
        onDispose {
            // View release is handled by AndroidView.onRelease; session lifecycle itself is
            // controlled by the host Activity (`isFinishing` check) so rotation keeps it alive.
        }
    }
}
